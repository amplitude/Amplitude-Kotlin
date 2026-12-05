@file:OptIn(RestrictedAmplitudeFeature::class)

package com.amplitude.core.remoteconfig

import com.amplitude.common.Logger
import com.amplitude.core.Constants.SDK_LIBRARY
import com.amplitude.core.Constants.SDK_VERSION
import com.amplitude.core.RestrictedAmplitudeFeature
import com.amplitude.core.ServerZone
import com.amplitude.core.Storage
import com.amplitude.core.remoteconfig.RemoteConfigClient.Key
import com.amplitude.core.remoteconfig.RemoteConfigClient.Source.CACHE
import com.amplitude.core.remoteconfig.RemoteConfigClient.Source.REMOTE
import com.amplitude.core.utilities.Time
import com.amplitude.core.utilities.http.HttpClient
import com.amplitude.core.utilities.runCatchingCancellable
import com.amplitude.core.utilities.toJSONObject
import com.amplitude.core.utilities.toMapObj
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.pow
import kotlin.random.Random

/**
 * Type alias for remote configuration map data.
 * Represents config key-value pairs where keys are strings and values can be any type.
 * Explicit JSON null entries in the delivered map use [JSONObject.NULL], so callers can
 * distinguish them from absent keys. Nested maps and lists may contain Kotlin null values.
 */
public typealias ConfigMap = Map<String, Any>

/**
 * Interface for remote configuration client.
 */
@RestrictedAmplitudeFeature
public interface RemoteConfigClient {
    @RestrictedAmplitudeFeature
    public enum class Source {
        CACHE,
        REMOTE,
    }

    /**
     * Controls how a subscriber's *initial* callback is delivered. After that initial
     * callback every subscriber — regardless of mode — receives each subsequent
     * successful fetch as an update, so callers always see the latest available config.
     */
    @RestrictedAmplitudeFeature
    public sealed class DeliveryMode {
        /** Deliver cache immediately (if present), refresh it when stale, and receive every subsequent successful fetch. */
        public data object All : DeliveryMode()

        /**
         * Reuse fresh cached config immediately; otherwise block the initial delivery
         * on the remote up to [timeoutMs], then fall back to cache, else a failure signal.
         * Subsequent successful fetches are delivered as
         * updates, the same as [All].
         */
        public class WaitForRemote(public val timeoutMs: Long) : DeliveryMode() {
            override fun equals(other: Any?): Boolean = other is WaitForRemote && other.timeoutMs == timeoutMs

            override fun hashCode(): Int = timeoutMs.hashCode()

            override fun toString(): String = "WaitForRemote(timeoutMs=$timeoutMs)"
        }
    }

    /**
     * Dot-path key for subscribing to a section of the remote config blob.
     * Segments are split by "." and used to walk nested maps. For example,
     * "sessionReplay.sr_android_privacy_config" resolves the nested map at
     * configs.sessionReplay.sr_android_privacy_config.
     */
    @RestrictedAmplitudeFeature
    public sealed class Key(public val value: String) {
        public data object AnalyticsSdk : Key("analyticsSDK.androidSDK")

        public data object Diagnostics : Key("diagnostics.androidSDK")

        public data object SessionReplayPrivacyConfig : Key("sessionReplay.sr_android_privacy_config")

        public data object SessionReplaySamplingConfig : Key("sessionReplay.sr_android_sampling_config")

        public class Custom(value: String) : Key(value) {
            override fun equals(other: Any?): Boolean = other is Custom && other.value == value

            override fun hashCode(): Int = value.hashCode()

            override fun toString(): String = "Custom(value=$value)"
        }
    }

    /**
     * Subscribe to remote configuration updates for a specific configuration key.
     * The callback will be invoked whenever the specific configuration is updated.
     */
    public fun subscribe(
        key: Key,
        deliveryMode: DeliveryMode = DeliveryMode.All,
        callback: RemoteConfigCallback,
    )

    public fun updateConfigs()

    @RestrictedAmplitudeFeature
    public fun interface RemoteConfigCallback {
        /**
         * @param config resolved config slice; null when the key is absent from a
         *   successful fetch, or when the fetch failed.
         * @param source whether [config] came from cache or remote.
         * @param timestamp time of the successful fetch that produced [config];
         *   null signals a failed fetch. This is the discriminator between an
         *   absent-but-valid key (non-null timestamp, null config) and an error
         *   (null timestamp, null config).
         */
        public fun onUpdate(
            config: ConfigMap?,
            source: Source,
            timestamp: Long?,
        )
    }
}

/**
 * Implementation of remote configuration client that manages fetching and caching
 * of configuration from remote sources with subscription support.
 */
internal class RemoteConfigClientImpl(
    private val apiKey: String,
    private val serverZone: ServerZone,
    private val coroutineScope: CoroutineScope,
    private val networkIODispatcher: CoroutineDispatcher,
    private val storageIODispatcher: CoroutineDispatcher,
    private val remoteConfigStorage: RemoteConfigStorage,
    private val httpClient: HttpClient,
    private val logger: Logger,
    private val maxRetryDelayMillis: Long = DEFAULT_MAX_RETRY_DELAY_MS,
    private val time: Time = Time(),
    private val appVisibilityProvider: AppVisibilityProvider? = null,
) : RemoteConfigClient {
    /** Wraps the analytics event [storage], keeping the existing on-disk keys. */
    constructor(
        apiKey: String,
        serverZone: ServerZone,
        coroutineScope: CoroutineScope,
        networkIODispatcher: CoroutineDispatcher,
        storageIODispatcher: CoroutineDispatcher,
        storage: Storage,
        httpClient: HttpClient,
        logger: Logger,
        appVisibilityProvider: AppVisibilityProvider? = null,
    ) : this(
        apiKey,
        serverZone,
        coroutineScope,
        networkIODispatcher,
        storageIODispatcher,
        StorageBackedRemoteConfigStorage(storage),
        httpClient,
        logger,
        appVisibilityProvider = appVisibilityProvider,
    )

    /**
     * Data class for storing config data with timestamp
     */
    private data class ConfigData(
        val config: ConfigMap?,
        val timestamp: Long,
    )

    companion object {
        private const val US_REMOTE_CONFIG_URL = "https://sr-client-cfg.amplitude.com"
        private const val EU_REMOTE_CONFIG_URL = "https://sr-client-cfg.eu.amplitude.com"
        private const val CONFIG_GROUP = "android"
        private const val FOREGROUND_FETCH_INTERVAL_MS: Long = 15 * 60 * 1_000L
        private const val BACKGROUND_FETCH_INTERVAL_MS: Long = 12 * 60 * 60 * 1_000L
        private const val DEFAULT_MAX_RETRY_DELAY_MS: Long = 8_000L
        private const val HTTP_TOO_MANY_REQUESTS = 429

        /** Retries after the first attempt, mirroring the iOS client. */
        internal const val MAX_RETRIES = 3
    }

    /**
     * Weak-reference wrapper around a subscriber callback to avoid leaks.
     *
     * Deliveries for a subscriber are serialized by [deliveryLock]. Remote deliveries
     * are de-duplicated by [lastFetchId] so the same fetch is never delivered twice —
     * e.g. a subscribe's own self-delivery and a concurrent broadcast carry the same id,
     * so only the first one fires. [deliverFirst] handles the single initial fallback
     * (cache or failure) when no remote is available yet; later successful fetches still
     * flow through [deliverRemote] for every subscriber.
     */
    private inner class WeakCallback(
        callback: RemoteConfigClient.RemoteConfigCallback,
    ) {
        private val weakRef = WeakReference(callback)
        private val deliveryLock = Any()
        private val delivered = AtomicBoolean(false)
        private val lastFetchId = AtomicLong(Long.MIN_VALUE)

        fun isAlive(): Boolean = weakRef.get() != null

        fun hasDelivered(): Boolean = delivered.get()

        /**
         * Immediate cache delivery (used by [RemoteConfigClient.DeliveryMode.All]).
         * Skipped if a remote has already been delivered — a concurrent refresh can
         * race the cache read, and a stale cache must never land after a fresh remote.
         */
        fun deliverCache(
            config: ConfigMap?,
            timestamp: Long,
        ) {
            val callback = weakRef.get() ?: return
            synchronized(deliveryLock) {
                if (lastFetchId.get() != Long.MIN_VALUE) return
                delivered.set(true)
                invoke(callback, config, CACHE, timestamp)
            }
        }

        /**
         * Remote delivery, de-duplicated by [fetchId]: a fetch already delivered to
         * this subscriber (same or older id) is skipped. Used for the initial remote
         * and ongoing [RemoteConfigClient.DeliveryMode.All] refreshes.
         */
        fun deliverRemote(
            config: ConfigMap?,
            timestamp: Long,
            fetchId: Long,
        ) {
            val callback = weakRef.get() ?: return
            synchronized(deliveryLock) {
                if (fetchId <= lastFetchId.get()) return
                lastFetchId.set(fetchId)
                delivered.set(true)
                invoke(callback, config, REMOTE, timestamp)
            }
        }

        /**
         * Single initial *fallback* delivery (cache fallback or failure signal) used
         * when no remote has arrived yet. The first caller to claim the slot delivers;
         * a competing fallback is a no-op. This does NOT block later [deliverRemote]
         * calls — a subsequent successful fetch still updates the subscriber. Returns
         * whether it fired.
         */
        fun deliverFirst(
            config: ConfigMap?,
            source: RemoteConfigClient.Source,
            timestamp: Long?,
        ): Boolean {
            val callback = weakRef.get() ?: return false
            synchronized(deliveryLock) {
                if (!delivered.compareAndSet(false, true)) return false
                invoke(callback, config, source, timestamp)
                return true
            }
        }

        private fun invoke(
            callback: RemoteConfigClient.RemoteConfigCallback,
            config: ConfigMap?,
            source: RemoteConfigClient.Source,
            timestamp: Long?,
        ) {
            try {
                callback.onUpdate(config, source, timestamp)
            } catch (e: Exception) {
                logger.error("Exception in subscriber callback: ${e.message}")
            }
        }
    }

    /** Result of a remote fetch: a successful blob (with fetch time and id), or a failure. */
    private sealed interface FetchOutcome {
        data class Success(val blob: ConfigMap, val timestamp: Long, val fetchId: Long) : FetchOutcome

        data object Failure : FetchOutcome
    }

    // Subscribers for specific config keys using weak references to prevent memory leaks
    private val subscriberLock = Any()
    private val keySpecificSubscribers = mutableMapOf<String, MutableList<WeakCallback>>()

    // Shared in-flight remote fetch so concurrent subscribers share a single network call.
    private val fetchLock = Any()
    private var inFlightFetch: Deferred<FetchOutcome>? = null
    private var lastSuccess: FetchOutcome.Success? = null

    // Monotonic id per fetch; subscribers use it to de-dup remote deliveries.
    private val fetchSeq = AtomicLong(0L)

    // Cache read starts at construction; a successful fetch supersedes it in memory.
    private val preloadedCache: Deferred<CachedRemoteConfig?> =
        coroutineScope.async(storageIODispatcher) { readCache() }

    @Volatile
    private var fetchedCache: CachedRemoteConfig? = null

    override fun subscribe(
        key: Key,
        deliveryMode: RemoteConfigClient.DeliveryMode,
        callback: RemoteConfigClient.RemoteConfigCallback,
    ) {
        when (deliveryMode) {
            is RemoteConfigClient.DeliveryMode.All -> subscribeAll(key, callback)
            is RemoteConfigClient.DeliveryMode.WaitForRemote ->
                subscribeWaitForRemote(key, deliveryMode.timeoutMs, callback)
        }
    }

    /**
     * Deliver cached config immediately if present. Fetch remotely when the cache
     * is stale or absent. A failure (null config, null timestamp) is delivered only
     * when nothing else was — no cache and the fetch failed — guaranteeing exactly one initial
     * callback. Mirrors iOS `.all`.
     */
    private fun subscribeAll(
        key: Key,
        callback: RemoteConfigClient.RemoteConfigCallback,
    ) {
        val weakCallback = WeakCallback(callback)
        registerSubscriber(key, weakCallback)

        coroutineScope.launch {
            // A cached blob counts even when the key is absent within it: iOS delivers
            // (null, CACHE, lastFetch) in that case, distinct from a true cache miss.
            val cached = getStoredConfigData(key.value)
            if (cached != null) {
                weakCallback.deliverCache(cached.config, cached.timestamp)
            }

            // Deliver to this subscriber from its own awaited outcome — never relying on
            // a broadcast snapshot. deliverRemote de-dups by fetchId, so a concurrent
            // refresh broadcast of the same fetch won't double-deliver.
            when (val handle = obtainSubscribeFetch(cached)) {
                is FetchHandle.Cached ->
                    weakCallback.deliverFirst(handle.data.config, CACHE, handle.data.timestamp)
                is FetchHandle.Reuse ->
                    weakCallback.deliverRemote(
                        resolveDotPath(handle.success.blob, key.value),
                        handle.success.timestamp,
                        handle.success.fetchId,
                    )
                is FetchHandle.Pending ->
                    when (val outcome = handle.deferred.await()) {
                        is FetchOutcome.Success ->
                            weakCallback.deliverRemote(
                                resolveDotPath(outcome.blob, key.value),
                                outcome.timestamp,
                                outcome.fetchId,
                            )
                        // Failure delivers only if nothing (cache) was delivered first.
                        FetchOutcome.Failure -> weakCallback.deliverFirst(null, REMOTE, null)
                    }
            }
        }
    }

    /**
     * Reuse fresh cached config immediately; otherwise wait for the remote fetch up to [timeoutMs].
     * On success deliver remote; on failure or timeout fall back to cache, or a failure signal
     * (null config, null timestamp) when no cache exists. Exactly one *initial* callback
     * is delivered; subsequent successful fetches are delivered as updates (via the
     * broadcast in [startFetchLocked]), the same as [RemoteConfigClient.DeliveryMode.All].
     */
    private fun subscribeWaitForRemote(
        key: Key,
        timeoutMs: Long,
        callback: RemoteConfigClient.RemoteConfigCallback,
    ) {
        val weakCallback = WeakCallback(callback)
        registerSubscriber(key, weakCallback)

        coroutineScope.launch {
            val stored = getStoredConfigData(key.value)
            when (val handle = obtainSubscribeFetch(stored)) {
                is FetchHandle.Cached ->
                    weakCallback.deliverFirst(handle.data.config, CACHE, handle.data.timestamp)
                is FetchHandle.Reuse ->
                    // deliverRemote (not a fallback): sets lastFetchId so the fetch's own
                    // broadcast de-dups, and leaves the subscriber open to later updates.
                    weakCallback.deliverRemote(
                        resolveDotPath(handle.success.blob, key.value),
                        handle.success.timestamp,
                        handle.success.fetchId,
                    )
                is FetchHandle.Pending -> {
                    // Wait up to the timeout for the remote; on success deliver it
                    // (REMOTE), not a cache fallback.
                    val outcome = withTimeoutOrNull(timeoutMs) { handle.deferred.await() }
                    if (outcome is FetchOutcome.Success) {
                        weakCallback.deliverRemote(
                            resolveDotPath(outcome.blob, key.value),
                            outcome.timestamp,
                            outcome.fetchId,
                        )
                    }
                }
            }
            // Timed out or the fetch failed: fall back to cache, or a failure signal
            // when there is none. The hasDelivered() check only skips the storage read
            // in the common case — deliverFirst's CAS is the actual delivery gate, so a
            // concurrent broadcast that already delivered makes these calls no-ops.
            if (!weakCallback.hasDelivered()) {
                val cached = getStoredConfigData(key.value)
                if (cached != null) {
                    // A cached blob is a valid answer even when the key is absent within
                    // it: deliver (null, CACHE, lastFetch), mirroring iOS. Only a true
                    // cache miss yields the (null, REMOTE, null) failure signal.
                    weakCallback.deliverFirst(cached.config, CACHE, cached.timestamp)
                } else {
                    weakCallback.deliverFirst(null, REMOTE, null)
                }
            }
        }
    }

    private fun registerSubscriber(
        key: Key,
        weakCallback: WeakCallback,
    ) {
        val subscriberCount =
            synchronized(subscriberLock) {
                cleanupDeadReferencesLocked()
                val subscriberList =
                    keySpecificSubscribers.getOrPut(key.value) {
                        mutableListOf()
                    }
                subscriberList.add(weakCallback)
                subscriberList.size
            }

        logger.debug("Added subscriber for key: ${key.value}. Total subscribers: $subscriberCount")
    }

    /**
     * Trigger a remote refresh. Rate-limited; the fetch itself delivers the new config
     * to all current subscribers on success (see [startFetchLocked]). Failures are never
     * delivered from a refresh — subscribers keep their last valid config.
     */
    override fun updateConfigs() {
        coroutineScope.launch(networkIODispatcher) {
            val persistedTimestamp =
                runCatchingCancellable {
                    withContext(storageIODispatcher) { remoteConfigStorage.read()?.timestamp }
                }.getOrElse { error ->
                    logger.error("Failed to read rate-limit timestamp: ${error.message}")
                    null
                }
            if (startOrJoinFetch(persistedTimestamp) == null) {
                logger.debug("RemoteConfig update skipped due to rate limit")
            }
        }
    }

    /**
     * Delivers a freshly fetched config to every current subscriber as an update,
     * de-duplicated per subscriber by [fetchId]. Both [DeliveryMode.All] and
     * [DeliveryMode.WaitForRemote] receive updates — the mode only governs the initial
     * delivery, after which all subscribers see the latest available config.
     */
    private fun broadcastUpdate(
        blob: ConfigMap,
        timestamp: Long,
        fetchId: Long,
    ) {
        val subscriberSnapshot =
            synchronized(subscriberLock) {
                keySpecificSubscribers.map { (dotPath, subs) -> dotPath to subs.toList() }
            }
        for ((dotPath, subscribers) in subscriberSnapshot) {
            val config = resolveDotPath(blob, dotPath)
            subscribers.forEach { weakCallback ->
                weakCallback.deliverRemote(config, timestamp, fetchId)
            }
        }
    }

    /** A subscription reuses a fresh saved config or in-memory success, or joins a live fetch. */
    private sealed interface FetchHandle {
        data class Cached(val data: ConfigData) : FetchHandle

        data class Reuse(val success: FetchOutcome.Success) : FetchHandle

        data class Pending(val deferred: Deferred<FetchOutcome>) : FetchHandle
    }

    /**
     * Obtains config for an initial subscribe: joins an in-flight fetch, reuses a
     * recent successful result or fresh saved config, or starts a new fetch.
     * A fresh saved config honors the cooldown across client and process restarts.
     */
    private fun obtainSubscribeFetch(cached: ConfigData?): FetchHandle {
        synchronized(fetchLock) {
            inFlightFetch?.let { if (it.isActive) return FetchHandle.Pending(it) }
            lastSuccess?.let { if (isFresh(it.timestamp)) return FetchHandle.Reuse(it) }
            cached?.let { if (isFresh(it.timestamp)) return FetchHandle.Cached(it) }
            return FetchHandle.Pending(startFetchLocked())
        }
    }

    /** Joins a fetch or starts a refresh unless a successful fetch is still fresh. */
    private fun startOrJoinFetch(persistedTimestamp: Long?): Deferred<FetchOutcome>? {
        synchronized(fetchLock) {
            inFlightFetch?.let { if (it.isActive) return it }
            val lastTs = maxOrNull(lastSuccess?.timestamp, persistedTimestamp) ?: 0L
            if (isFresh(lastTs)) return null
            return startFetchLocked()
        }
    }

    private fun startFetchLocked(): Deferred<FetchOutcome> {
        val fetchId = fetchSeq.incrementAndGet()
        val deferred =
            coroutineScope.async(networkIODispatcher) {
                val outcome = performFetch(fetchId)
                if (outcome is FetchOutcome.Success) {
                    synchronized(fetchLock) { lastSuccess = outcome }
                    // Every successful fetch delivers the latest config to all current
                    // subscribers (de-duplicated by fetchId), so a subscribe-triggered
                    // fetch refreshes existing subscribers too, not just its initiator.
                    // Launched separately so a slow subscriber callback can't delay
                    // awaiters of this deferred.
                    coroutineScope.launch {
                        broadcastUpdate(outcome.blob, outcome.timestamp, outcome.fetchId)
                    }
                }
                outcome
            }
        inFlightFetch = deferred
        return deferred
    }

    /** Result of a single fetch attempt. */
    private sealed interface AttemptResult {
        data class Success(val blob: ConfigMap) : AttemptResult

        /** Worth another attempt (429, 5xx, other statuses, unparseable 200). */
        object Retryable : AttemptResult

        /** Not retried: 4xx other than 429, or a transport failure (as on iOS). */
        object Fatal : AttemptResult
    }

    /**
     * Fetches with iOS-parity retries: up to [MAX_RETRIES] retries with jittered
     * exponential backoff. Transport errors are not retried (as on iOS).
     */
    private suspend fun fetchWithRetry(): ConfigMap? {
        var retriesLeft = MAX_RETRIES
        while (true) {
            when (val result = fetchRemoteConfig()) {
                is AttemptResult.Success -> return result.blob
                AttemptResult.Fatal -> return null
                AttemptResult.Retryable -> {
                    if (retriesLeft == 0) return null
                    // maxDelay / 2^retriesLeft, jittered: ~1s, 2s, 4s at most for 3 retries.
                    val delayMs =
                        (maxRetryDelayMillis / 2.0.pow(retriesLeft) * Random.nextDouble(0.4, 1.0)).toLong()
                    logger.debug("Retrying remote config fetch in ${delayMs}ms ($retriesLeft left)")
                    delay(delayMs)
                    retriesLeft--
                }
            }
        }
    }

    private suspend fun performFetch(fetchId: Long): FetchOutcome {
        val blob =
            runCatchingCancellable {
                fetchWithRetry()
            }.getOrElse { e ->
                logger.error("Error fetching remote configs: ${e.message}")
                return FetchOutcome.Failure
            } ?: return FetchOutcome.Failure
        val timestamp = time.nowMillis()
        val cached = CachedRemoteConfig(blob.mapValues { it.value.withJsonNulls() }.toJSONObject().toString(), timestamp)
        fetchedCache = cached
        // Persisting the blob is best-effort: a storage write failure must not discard
        // a valid in-memory remote config (mirrors iOS `try? storage.setConfig`).
        runCatchingCancellable {
            withContext(storageIODispatcher) {
                remoteConfigStorage.write(cached)
                logger.debug("Successfully stored remote configs to storage")
            }
        }.onFailure { e ->
            logger.error("Failed to persist remote configs (delivering anyway): ${e.message}")
        }
        return FetchOutcome.Success(blob, timestamp, fetchId)
    }

    private fun isFresh(timestamp: Long, interval: Long = fetchIntervalMillis()): Boolean {
        return timestamp > 0L && abs(time.nowMillis() - timestamp) < interval
    }

    private fun fetchIntervalMillis(): Long =
        when (appVisibilityProvider?.isAppInForeground()) {
            false -> BACKGROUND_FETCH_INTERVAL_MS
            else -> FOREGROUND_FETCH_INTERVAL_MS
        }

    /**
     * Retrieve stored configuration data for a specific dot-path key.
     * Walks the stored nested blob using dot-path segments.
     *
     * Uses the in-memory cache: the latest successful fetch, else the preload started
     * at construction.
     */
    private suspend fun getStoredConfigData(dotPath: String): ConfigData? {
        return runCatchingCancellable {
            val cached = fetchedCache ?: preloadedCache.await()
            val blob = cached?.let { parseConfigBlob(it.configJson) } ?: return@runCatchingCancellable null

            val resolved = resolveDotPath(blob, dotPath)
            val timestamp = cached.timestamp

            logger.debug("Retrieved stored config for $dotPath with ${resolved?.size ?: 0} properties")
            ConfigData(resolved, timestamp)
        }.getOrElse { e ->
            logger.error("Failed to retrieve stored config data for $dotPath: ${e.message}")
            null
        }
    }

    /** Blocking storage read; never throws. Runs on [storageIODispatcher]. */
    private fun readCache(): CachedRemoteConfig? =
        try {
            remoteConfigStorage.read()
        } catch (e: Exception) {
            logger.error("Failed to parse all stored configs: ${e.message}")
            null
        }

    /**
     * Parses a stored config blob. Returns the nested map
     * structure or null if storage is empty/corrupt. Stale old pre-flattened
     * format blobs are ignored (treated as a cache miss) so the in-flight
     * remote fetch refills storage with the correct nested format. The stale
     * blob is left untouched here — clearing it from the read path could race
     * with the fetch's write and erase a freshly stored blob; a successful
     * fetch overwrites it, and until then it is simply never delivered.
     */
    private fun parseConfigBlob(configJson: String?): ConfigMap? {
        return try {
            if (configJson.isNullOrBlank()) {
                logger.debug("No stored config found in storage")
                return null
            }

            val allConfigs = JSONObject(configJson).toMapObj().filterNotNullValues()

            // An empty (but parseable) blob is a valid cached answer — a successful fetch
            // that returned no config. It must remain distinguishable from a true cache
            // miss (null), so subscribers get (null, CACHE, ts) rather than a failure.

            // Detect old pre-flattened format: keys contain dots (e.g. "sessionReplay.sr_android_privacy_config").
            // New format has top-level keys without dots (e.g. "sessionReplay", "diagnostics").
            val isOldFormat = allConfigs.keys.any { "." in it }
            if (isOldFormat) {
                logger.debug("Detected old pre-flattened cache format; ignoring stale blob")
                return null
            }

            logger.debug("Successfully loaded stored config blob with ${allConfigs.size} top-level keys")
            allConfigs
        } catch (e: Exception) {
            logger.error("Failed to parse all stored configs: ${e.message}")
            null
        }
    }

    /**
     * Walk a dot-path into a nested config blob and return the leaf as a [ConfigMap].
     * Returns null if any segment is missing or non-map. Explicit JSON null entries
     * in the resolved leaf use [JSONObject.NULL] to preserve their presence while
     * honoring the non-null [ConfigMap] contract.
     */
    @Suppress("UNCHECKED_CAST")
    private fun resolveDotPath(
        blob: ConfigMap,
        dotPath: String,
    ): ConfigMap? {
        val segments = dotPath.split(".")
        var current: Any? = blob
        for (segment in segments) {
            val map = current as? Map<String, Any?> ?: return null
            current = map[segment] ?: return null
        }
        return (current as? Map<String, Any?>)?.mapValues { it.value ?: JSONObject.NULL }
    }

    private fun fetchRemoteConfig(): AttemptResult {
        // Periodic cleanup of dead references during network operations
        cleanupDeadReferences()

        val url = buildRemoteConfigUrl()
        val request =
            HttpClient.Request(
                url = url,
                method = HttpClient.Request.Method.GET,
                headers = buildRequestHeaders(),
            )

        val response = httpClient.request(request)

        return when {
            // HttpClient reports connection and read failures as synthetic statuses.
            response.isTransportError -> {
                logger.warn("Failed to reach remote config server: ${response.statusMessage}")
                AttemptResult.Fatal
            }
            response.isSuccessful ->
                parseConfigsFromResponse(response.body)
                    ?.let { AttemptResult.Success(it) } ?: AttemptResult.Retryable
            response.isClientError -> {
                logger.error(
                    "Client error on fetch remote config: ${response.statusCode}: ${response.statusMessage}",
                )
                if (response.statusCode == HTTP_TOO_MANY_REQUESTS) AttemptResult.Retryable else AttemptResult.Fatal
            }
            else -> {
                logger.warn(
                    "Failed to fetch remote config: ${response.statusCode}: ${response.statusMessage}",
                )
                AttemptResult.Retryable
            }
        }
    }

    /**
     * Clean up dead weak references to prevent memory accumulation.
     */
    private fun cleanupDeadReferences() {
        synchronized(subscriberLock) {
            cleanupDeadReferencesLocked()
        }
    }

    private fun cleanupDeadReferencesLocked() {
        var totalCleaned = 0
        val iterator = keySpecificSubscribers.iterator()

        while (iterator.hasNext()) {
            val (_, subscriberList) = iterator.next()
            val initialSize = subscriberList.size
            subscriberList.removeAll { !it.isAlive() }
            totalCleaned += initialSize - subscriberList.size

            if (subscriberList.isEmpty()) {
                iterator.remove()
            }
        }

        if (totalCleaned > 0) {
            logger.debug("Cleaned up $totalCleaned dead references")
        }
    }

    private fun buildRemoteConfigUrl(): String {
        val baseUrl =
            when (serverZone) {
                ServerZone.EU -> EU_REMOTE_CONFIG_URL
                else -> US_REMOTE_CONFIG_URL
            }
        val encodedApiKey = URLEncoder.encode(apiKey, Charsets.UTF_8.name()).replace("+", "%20")
        return "$baseUrl/config/$encodedApiKey?config_group=$CONFIG_GROUP"
    }

    private fun buildRequestHeaders(apiVersion: Int = 2): Map<String, String> {
        return mapOf(
            "X-Client-Platform" to "Android",
            "X-Client-Version" to "$apiVersion",
            "X-Client-Library" to "${SDK_LIBRARY}/${SDK_VERSION}",
        )
    }

    /**
     * Parses the API response and returns the full nested config blob (the
     * contents of the "configs" key). The blob is stored as-is — no flattening.
     */
    private fun parseConfigsFromResponse(responseBody: String?): ConfigMap? {
        return responseBody?.let { body ->
            try {
                val responseJson = JSONObject(body)

                val configsRoot = responseJson.optJSONObject("configs")
                if (configsRoot == null) {
                    logger.warn("No 'configs' key found in response")
                    return null
                }

                if (configsRoot.length() == 0) {
                    logger.debug("Server returned empty configs — project may have no blades enabled")
                    return emptyMap()
                }

                val blob = configsRoot.toMapObj().filterNotNullValues()
                if (blob.isEmpty()) {
                    logger.warn("No valid configs found in response")
                    return null
                }

                logger.debug("Successfully parsed config blob with ${blob.size} top-level keys")
                blob
            } catch (e: Exception) {
                logger.error("Failed to parse configs from response: ${e.message}")
                null
            }
        } ?: run {
            logger.warn("Response body is null, returning null config map")
            null
        }
    }

    // JSONObject.put(key, null) removes the key. Preserve explicit nulls when writing the cache.
    private fun Any?.withJsonNulls(): Any =
        when (this) {
            null -> JSONObject.NULL
            is Map<*, *> -> mapValues { it.value.withJsonNulls() }
            is Collection<*> -> map { it.withJsonNulls() }
            else -> this
        }

    /**
     * Extension function to filter out null values from a Map<String, Any?>
     * and return a ConfigMap
     */
    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.filterNotNullValues(): ConfigMap {
        return this.filterValues { it != null } as ConfigMap
    }
}

/**
 * Safely extracts a String value from the config map with a default fallback.
 * These functions provide type-safe access with defaults and never crash.
 */
@RestrictedAmplitudeFeature
public fun ConfigMap.getString(
    key: String,
    default: String = "",
): String {
    return (this[key] as? String) ?: default
}

/**
 * Safely extracts a Boolean value from the config map with a default fallback.
 */
@RestrictedAmplitudeFeature
public fun ConfigMap.getBoolean(
    key: String,
    default: Boolean = false,
): Boolean {
    return (this[key] as? Boolean) ?: default
}

/**
 * Safely extracts a Double value from the config map with a default fallback.
 */
@RestrictedAmplitudeFeature
public fun ConfigMap.getDouble(
    key: String,
    default: Double = 0.0,
): Double {
    return when (val value = this[key]) {
        is Double -> value
        is Number -> value.toDouble()
        is String -> value.toDoubleOrNull() ?: default
        else -> default
    }
}

/**
 * Safely extracts an Int value from the config map with a default fallback.
 */
@RestrictedAmplitudeFeature
public fun ConfigMap.getInt(
    key: String,
    default: Int = 0,
): Int {
    return when (val value = this[key]) {
        is Int -> value
        is Number -> value.toInt()
        is String -> value.toIntOrNull() ?: default
        else -> default
    }
}

/**
 * Safely extracts a List<String> value from the config map with a default fallback.
 */
@RestrictedAmplitudeFeature
public fun ConfigMap.getStringList(
    key: String,
    default: List<String> = emptyList(),
): List<String> {
    return (this[key] as? List<*>)?.mapNotNull { it as? String } ?: default
}

private fun maxOrNull(vararg values: Long?): Long? {
    return values.filterNotNull().maxOfOrNull { it }
}
