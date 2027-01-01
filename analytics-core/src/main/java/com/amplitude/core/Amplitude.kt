package com.amplitude.core

import com.amplitude.common.Logger
import com.amplitude.core.diagnostics.DiagnosticsClient
import com.amplitude.core.diagnostics.DiagnosticsClientImpl
import com.amplitude.core.diagnostics.DiagnosticsContextProvider
import com.amplitude.core.events.BaseEvent
import com.amplitude.core.events.EventOptions
import com.amplitude.core.events.GroupIdentifyEvent
import com.amplitude.core.events.Identify
import com.amplitude.core.events.IdentifyEvent
import com.amplitude.core.events.Revenue
import com.amplitude.core.events.RevenueEvent
import com.amplitude.core.platform.EventPlugin
import com.amplitude.core.platform.Plugin
import com.amplitude.core.platform.PluginHost
import com.amplitude.core.platform.Signal
import com.amplitude.core.platform.Timeline
import com.amplitude.core.platform.UniversalPlugin
import com.amplitude.core.platform.plugins.AmplitudeDestination
import com.amplitude.core.platform.plugins.ContextPlugin
import com.amplitude.core.platform.plugins.GetAmpliExtrasPlugin
import com.amplitude.core.remoteconfig.AppVisibilityProvider
import com.amplitude.core.remoteconfig.RemoteConfigClient
import com.amplitude.core.remoteconfig.RemoteConfigClientImpl
import com.amplitude.core.remoteconfig.StorageBackedRemoteConfigStorage
import com.amplitude.core.utilities.AnalyticsEventReceiver
import com.amplitude.core.utilities.Diagnostics
import com.amplitude.core.utilities.deepCopy
import com.amplitude.core.utilities.http.HttpClient
import com.amplitude.eventbridge.EventBridgeContainer
import com.amplitude.eventbridge.EventChannel
import com.amplitude.id.IdentityConfiguration
import com.amplitude.id.IdentityContainer
import com.amplitude.id.IdentityStorage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * <h1>Amplitude</h1>
 * This is the SDK instance class that contains all of the SDK functionality.<br><br>
 * Many of the SDK functions return the SDK instance back, allowing you to chain multiple methods calls together.
 */
@OptIn(ExperimentalCoroutinesApi::class)
public open class Amplitude(
    public val configuration: Configuration,
    public val store: State,
    public val amplitudeScope: CoroutineScope = CoroutineScope(SupervisorJob()),
    public val amplitudeDispatcher: CoroutineDispatcher = Dispatchers.IO,
    public val networkIODispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    public val storageIODispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
) : PluginHost {
    public open val identity: AnalyticsIdentity
        get() = identityCoordinator.snapshot()

    /**
     * Session id is Android-only. Core returns -1 by default; the Android
     * subclass overrides this with the real value.
     */
    public open val sessionId: Long
        get() = -1L
    public val timeline: Timeline
    public val storage: Storage by lazy {
        configuration.storageProvider.getStorage(this)
    }
    public lateinit var identifyInterceptStorage: Storage
        private set
    public lateinit var identityStorage: IdentityStorage
        private set
    public val logger: Logger by lazy {
        configuration.loggerProvider.getLogger(this)
    }
    public lateinit var idContainer: IdentityContainer
        private set
    public val isBuilt: Deferred<Boolean>
    public val diagnostics: Diagnostics = Diagnostics(configuration.enableDiagnostics)
    internal val identityCoordinator = IdentityCoordinator(store)

    @RestrictedAmplitudeFeature
    public val diagnosticsClient: DiagnosticsClient by lazy {
        if (!configuration.enableDiagnostics) return@lazy DisabledDiagnosticsClient
        DiagnosticsClientImpl(
            apiKey = configuration.apiKey,
            serverZone = configuration.serverZone,
            instanceName = configuration.instanceName,
            storageDirectory = lazy(::diagnosticsStorageDirectory),
            logger = logger,
            coroutineScope = amplitudeScope,
            networkIODispatcher = networkIODispatcher,
            storageIODispatcher = storageIODispatcher,
            remoteConfigClient = remoteConfigClient,
            httpClient = HttpClient(configuration, logger),
            contextProvider = diagnosticsContextProvider(),
            enabled = true,
        )
    }

    @RestrictedAmplitudeFeature
    public val remoteConfigClient: RemoteConfigClient by lazy {
        RemoteConfigClientImpl(
            apiKey = configuration.apiKey,
            serverZone = configuration.serverZone,
            coroutineScope = amplitudeScope,
            networkIODispatcher = networkIODispatcher,
            storageIODispatcher = storageIODispatcher,
            remoteConfigStorage = StorageBackedRemoteConfigStorage { storage },
            httpClient = HttpClient(configuration, logger),
            logger = logger,
            appVisibilityProvider = AppVisibilityProvider { isAppInForeground },
        )
    }

    public val amplitudeContext: AmplitudeContext by lazy { buildAmplitudeContext() }

    @OptIn(RestrictedAmplitudeFeature::class)
    private fun buildAmplitudeContext(): AmplitudeContext =
        AmplitudeContext(
            apiKey = configuration.apiKey,
            instanceName = configuration.instanceName,
            serverZone = configuration.serverZone,
            logger = logger,
            remoteConfigClientProvider = { remoteConfigClient },
            diagnosticsClientProvider = { diagnosticsClient },
        )

    // Signal broadcasting - single shared flow for all plugins
    private val _signalFlow =
        MutableSharedFlow<Signal>(
            replay = 0,
            // Generous buffer to handle signal bursts without dropping events
            extraBufferCapacity = 1_000,
            onBufferOverflow = DROP_OLDEST,
        )
    public val signalFlow: SharedFlow<Signal> = _signalFlow.asSharedFlow()

    /**
     * Emit a signal to the shared signal flow.
     * This method is called by SignalProvider plugins to emit signals.
     */
    internal fun emitSignal(signal: Signal) {
        _signalFlow.tryEmit(signal)
    }

    /**
     * Whether events should be suppressed. Set this at runtime to opt the user in or out.
     * Reads through to [Configuration.optOut]. Set via this property (not
     * `configuration.optOut` directly) — only this setter notifies plugins via
     * [Plugin.onOptOutChanged].
     */
    public open var optOut: Boolean
        get() = configuration.optOut
        set(value) {
            configuration.optOut = value
            notifyPlugins { it.onOptOutChanged(value) }
        }

    internal val analyticsClient: AnalyticsClient by lazy { AmplitudeAnalyticsClient(this) }

    init {
        require(configuration.isValid()) { "invalid configuration" }
        timeline = this.createTimeline()
        isBuilt = this.build()
        isBuilt.start()
    }

    /**
     * Public Constructor.
     */
    public constructor(configuration: Configuration) : this(configuration, State())

    public open fun createTimeline(): Timeline {
        return Timeline().also { it.amplitude = this }
    }

    protected open fun createIdentityConfiguration(): IdentityConfiguration {
        return IdentityConfiguration(
            instanceName = configuration.instanceName,
            apiKey = configuration.apiKey,
            identityStorageProvider = configuration.identityStorageProvider,
            logger = logger,
            storageDirectory = File("/tmp/amplitude-identity/${configuration.instanceName}"),
            fileName = "amplitude-identity-${configuration.instanceName}",
        )
    }

    protected fun createIdentityContainer(identityConfiguration: IdentityConfiguration) {
        idContainer = IdentityContainer.getInstance(identityConfiguration)
        identityCoordinator.bootstrap(idContainer.identityManager)
    }

    protected open fun build(): Deferred<Boolean> {
        val amplitude = this

        val built =
            amplitudeScope.async(amplitudeDispatcher, CoroutineStart.LAZY) {
                identifyInterceptStorage =
                    configuration.identifyInterceptStorageProvider.getStorage(
                        amplitude,
                        "amplitude-identify-intercept",
                    )
                val identityConfiguration = createIdentityConfiguration()
                identityStorage = configuration.identityStorageProvider.getIdentityStorage(identityConfiguration)

                amplitude.buildInternal(identityConfiguration)
                true
            }
        return built
    }

    protected open suspend fun buildInternal(identityConfiguration: IdentityConfiguration) {
        createIdentityContainer(identityConfiguration)
        EventBridgeContainer.getInstance(
            configuration.instanceName,
        ).eventBridge.setEventReceiver(EventChannel.EVENT, AnalyticsEventReceiver(this))
        add(ContextPlugin())
        add(GetAmpliExtrasPlugin())
        add(AmplitudeDestination())
    }

    /** Returns the current host visibility, or null if unknown. Must be safe to read off the main thread. */
    @RestrictedAmplitudeFeature
    public open val isAppInForeground: Boolean? = null

    protected open fun diagnosticsContextProvider(): DiagnosticsContextProvider? {
        return null
    }

    protected open fun diagnosticsStorageDirectory(): File {
        return File("/tmp/amplitude-diagnostics/${configuration.instanceName}")
    }

    @Deprecated("Please use 'track' instead.", ReplaceWith("track"))
    public fun logEvent(event: BaseEvent): Amplitude {
        return track(event)
    }

    /**
     * Track an event.
     *
     * @param event the event
     * @param callback the optional event callback
     * @param options optional event options
     * @return the Amplitude instance
     */
    @JvmOverloads
    public fun track(
        event: BaseEvent,
        options: EventOptions? = null,
        callback: EventCallBack? = null,
    ): Amplitude {
        options?.let {
            event.mergeEventOptions(it)
        }
        callback?.let {
            event.callback = it
        }
        process(event)
        return this
    }

    /**
     * Log event with the specified event type, event properties, and optional event options.
     *
     * @param eventType the event type
     * @param eventProperties the event properties
     * @param options optional event options
     * @return the Amplitude instance
     */
    @JvmOverloads
    public fun track(
        eventType: String,
        eventProperties: Map<String, Any?>? = null,
        options: EventOptions? = null,
    ): Amplitude {
        val event = BaseEvent()
        event.eventType = eventType
        event.eventProperties = eventProperties?.toMutableMap()
        options ?. let {
            event.mergeEventOptions(it)
        }
        process(event)
        return this
    }

    /**
     * Identify lets you set the user properties.
     * You can modify user properties by calling this api. User and device ids in [options]
     * are applied with the properties as one identity change.
     *
     * @param userProperties user properties
     * @param options optional event options
     * @return the Amplitude instance
     */
    @JvmOverloads
    public fun identify(
        userProperties: Map<String, Any?>?,
        options: EventOptions? = null,
    ): Amplitude {
        return identify(convertPropertiesToIdentify(userProperties), options)
    }

    /**
     * Identify lets you to send an Identify object containing user property operations to Amplitude server.
     * You can modify user properties by calling this api. User and device ids in [options]
     * are applied with the properties as one identity change, delivered in one `onIdentityChanged`.
     *
     * @param identify identify object
     * @param options optional event options
     * @return the Amplitude instance
     */
    @JvmOverloads
    public fun identify(
        identify: Identify,
        options: EventOptions? = null,
    ): Amplitude {
        val event = IdentifyEvent()
        event.userProperties = identify.properties

        options?.let { event.mergeEventOptions(it) }
        // Option ids and the Identify properties form one identity change, so plugins are
        // never notified of the new ids with the previous properties.
        process(event, options?.userId, options?.deviceId)
        return this
    }

    /**
     * Set the user id (can be null). Plugins are notified only when the value changes.
     *
     * @param userId custom user id
     * @return the Amplitude instance
     */
    public fun setUserId(userId: String?): Amplitude {
        if (!identityCoordinator.setUserId(userId)) return this
        val plugins = pluginsSnapshot()
        plugins.filterIsInstance<Plugin>().forEach { safelyNotify(it) { p -> p.onUserIdChanged(store.userId) } }
        notifyIdentityChanged(plugins)
        return this
    }

    /**
     * Get the user id.
     *
     * @return User id.
     */
    public fun getUserId(): String? {
        return store.userId
    }

    /**
     * Sets a custom device id. <b>Note: only do this if you know what you are doing!</b>
     * Plugins are notified only when the value changes.
     *
     * @param deviceId custom device id
     * @return the Amplitude instance
     */
    public fun setDeviceId(deviceId: String): Amplitude {
        if (!identityCoordinator.setDeviceId(deviceId)) return this
        val plugins = pluginsSnapshot()
        plugins.filterIsInstance<Plugin>().forEach { safelyNotify(it) { p -> p.onDeviceIdChanged(store.deviceId) } }
        notifyIdentityChanged(plugins)
        return this
    }

    /**
     * Get the device id.
     *
     * @return Device id.
     */
    public fun getDeviceId(): String? {
        return store.deviceId
    }

    /**
     * Replaces user id, device id, and local user properties as one synchronous change.
     * The snapshot is copied; properties are kept in memory only. Passing null clears an id.
     * Plugins are notified of any change, including property-only changes. An unchanged
     * identity is a no-op.
     *
     * When properties change to a nonempty map, sends an Identify `$set` for that map using
     * this identity. Removing properties locally does not unset them on the server; use
     * [identify] with [Identify.unset] or [Identify.clearAll] for server-side removal.
     * Local state changes while opted out, but no Identify event is sent.
     *
     * @return this Amplitude instance.
     */
    public fun setIdentity(identity: AnalyticsIdentity): Amplitude {
        val change = identityCoordinator.setIdentity(identity) ?: return this
        val snapshot = change.current
        val plugins = pluginsSnapshot()

        // Queue the upload before plugin callbacks can reenter and replace this identity.
        if (change.propertiesChanged && snapshot.userProperties.isNotEmpty()) {
            val event =
                IdentifyEvent().apply {
                    userId = snapshot.userId
                    deviceId = snapshot.deviceId
                    userProperties = mutableMapOf("\$set" to snapshot.userProperties)
                }
            if (prepare(event)) queuePrepared(event)
        }

        notifyIdsChanged(change, plugins)
        notifyIdentityChanged(plugins)
        return this
    }

    /**
     * Replaces the complete identity. Omitted [userProperties] clears the local property map.
     * See [setIdentity] for notification and server-update behavior.
     *
     * Example:
     * ```
     * amplitude.isBuilt.await()
     * val deviceId = requireNotNull(amplitude.getDeviceId())
     * amplitude.setIdentity("user-123", deviceId, mapOf("plan" to "paid"))
     * ```
     * Wait for initialization before reading a persisted device id; a null device id clears it.
     *
     * @return this Amplitude instance.
     */
    @JvmOverloads
    public fun setIdentity(
        userId: String?,
        deviceId: String?,
        userProperties: Map<String, Any?> = emptyMap(),
    ): Amplitude = setIdentity(IdentitySnapshot(userId, deviceId, userProperties))

    /**
     * Reset identity:
     *  - reset userId to "null"
     *  - reset deviceId to random UUID
     *  - clear local user properties
     *
     * Notifies the changed user id, the new device id, one complete identity, then reset.
     * A null user id does not produce an additional user-id callback.
     * @return the Amplitude instance
     */
    public open fun reset(): Amplitude {
        doResetWithDeviceId(ContextPlugin.generateRandomDeviceId())
        return this
    }

    /**
     * Reset identity atomically before notifying plugins. The user-id callback fires only
     * when the user id was set; the device-id and reset callbacks always fire.
     */
    protected fun doResetWithDeviceId(newDeviceId: String) {
        val change = identityCoordinator.reset(newDeviceId)
        val plugins = pluginsSnapshot()
        if (change.userIdChanged) {
            plugins.filterIsInstance<Plugin>().forEach { safelyNotify(it) { p -> p.onUserIdChanged(store.userId) } }
        }
        plugins.filterIsInstance<Plugin>().forEach { safelyNotify(it) { p -> p.onDeviceIdChanged(store.deviceId) } }
        notifyIdentityChanged(plugins)
        plugins.forEach { safelyNotify(it) { p -> p.onReset() } }
    }

    /**
     * Fan an arbitrary state-change callback out to every plugin (timeline + observe store).
     * For platform SDKs (e.g. Android session-id changes); each invocation is isolated.
     */
    protected fun notifyAllPlugins(block: (UniversalPlugin) -> Unit) {
        notifyPlugins(block)
    }

    /**
     * Identify a group. You can modify group properties by calling this api.
     *
     * @param groupType the group type
     * @param groupName the group name
     * @param groupProperties the group properties
     * @param options optional event options
     * @return the Amplitude instance
     */
    @JvmOverloads
    public fun groupIdentify(
        groupType: String,
        groupName: String,
        groupProperties: Map<String, Any?>?,
        options: EventOptions? = null,
    ): Amplitude {
        return groupIdentify(groupType, groupName, convertPropertiesToIdentify(groupProperties), options)
    }

    /**
     * Identify a group. You can modify group properties by calling this api.
     *
     * @param groupType the group type
     * @param groupName the group name
     * @param identify identify object
     * @param options optional event options
     * @return the Amplitude instance
     */
    @JvmOverloads
    public fun groupIdentify(
        groupType: String,
        groupName: String,
        identify: Identify,
        options: EventOptions? = null,
    ): Amplitude {
        val event = GroupIdentifyEvent()
        val group = mutableMapOf<String, Any?>()
        group.put(groupType, groupName)
        event.groups = group
        event.groupProperties = identify.properties
        options ?. let {
            event.mergeEventOptions(it)
        }
        process(event)
        return this
    }

    /**
     * Set the user's group.
     *
     * @param groupType the group type
     * @param groupName the group name
     * @param options optional event options
     * @return the Amplitude instance
     */
    @JvmOverloads
    public fun setGroup(
        groupType: String,
        groupName: String,
        options: EventOptions? = null,
    ): Amplitude {
        val identify = Identify().set(groupType, groupName)
        val event =
            IdentifyEvent().apply {
                groups = mutableMapOf(groupType to groupName)
                userProperties = identify.properties
            }
        track(event, options)
        return this
    }

    /**
     * Sets the user's groups.
     *
     * @param groupType the group type
     * @param groupName the group name
     * @param options optional event options
     * @return the Amplitude instance
     */
    @JvmOverloads
    public fun setGroup(
        groupType: String,
        groupName: Array<String>,
        options: EventOptions? = null,
    ): Amplitude {
        val identify = Identify().set(groupType, groupName)
        val event =
            IdentifyEvent().apply {
                groups = mutableMapOf(groupType to groupName)
                userProperties = identify.properties
            }
        track(event, options)
        return this
    }

    @Deprecated("Please use 'revenue' instead.", ReplaceWith("revenue"))
    public fun logRevenue(revenue: Revenue): Amplitude {
        revenue(revenue)
        return this
    }

    /**
     * Create a Revenue object to hold your revenue data and properties,
     * and log it as a revenue event using this method.
     *
     * @param revenue revenue object
     * @param options optional event options
     * @return the Amplitude instance
     */
    @JvmOverloads
    public fun revenue(
        revenue: Revenue,
        options: EventOptions? = null,
    ): Amplitude {
        if (!revenue.isValid()) {
            logger.warn("Invalid revenue object, missing required fields")
            return this
        }
        val event = revenue.toRevenueEvent()
        options ?. let {
            event.mergeEventOptions(it)
        }
        revenue(event)
        return this
    }

    /**
     * Log a Revenue Event.
     *
     * @param event the revenue event
     * @return the Amplitude instance
     */
    public fun revenue(event: RevenueEvent): Amplitude {
        process(event)
        return this
    }

    /**
     * Queues [event] after applying its local identity effects: [optionUserId] and
     * [optionDeviceId] from Identify options, and Identify property operations. Option ids
     * apply even when the event is dropped, such as while opted out. Changed ids reach legacy
     * plugins before the event is queued, as in earlier releases; the complete identity is
     * delivered once, after it is queued.
     */
    private fun process(
        event: BaseEvent,
        optionUserId: String? = null,
        optionDeviceId: String? = null,
    ) {
        val accepted = prepare(event)
        val operations =
            event.userProperties.takeIf {
                accepted && event.eventType == Constants.IDENTIFY_EVENT
            }
        val change =
            if (optionUserId != null || optionDeviceId != null || operations != null) {
                identityCoordinator.identify(optionUserId, optionDeviceId, operations)
            } else {
                null
            }

        // Legacy connector plugins mirror ids before the event's properties reach them.
        change?.let { notifyIdsChanged(it, pluginsSnapshot()) }
        try {
            if (accepted) queuePrepared(event)
        } finally {
            // Queue the event before the complete-identity callback can reenter identify().
            if (change != null) notifyIdentityChanged()
        }
    }

    private fun queuePrepared(event: BaseEvent) {
        logger.debug("Logged event with type: ${event.eventType}")
        timeline.process(event)
    }

    /** Validates [event] and detaches its maps from the caller; returns false to drop it. */
    private fun prepare(event: BaseEvent): Boolean {
        if (optOut) {
            logger.info("Skip event for opt out config.")
            return false
        }

        if (event.eventType.isBlank()) {
            logger.warn("Event has an empty event type, dropping it.")
            return false
        }

        if (event.timestamp == null) {
            event.timestamp = System.currentTimeMillis()
        }

        // Deep-copy mutable maps to sever all references (including nested maps)
        // from the caller. Prevents ConcurrentModificationException when the pipeline
        // processes the event on a background thread while the caller mutates the original.
        event.eventProperties = event.eventProperties?.deepCopy()
        event.userProperties = event.userProperties?.deepCopy()
        event.groups = event.groups?.deepCopy()
        event.groupProperties = event.groupProperties?.deepCopy()
        return true
    }

    /**
     * Add a plugin.
     *
     * @param plugin the plugin
     * @return the Amplitude instance
     */
    public fun add(plugin: Plugin): Amplitude {
        timeline.add(plugin)
        return this
    }

    /**
     * Add a [UniversalPlugin]. If the plugin is also a [Plugin], it is added directly.
     * Otherwise it is hosted in the enrichment stage.
     */
    public fun add(plugin: UniversalPlugin): Amplitude {
        timeline.add(plugin)
        return this
    }

    /**
     * Find the first registered plugin assignable to [T] in the timeline mediators.
     */
    public inline fun <reified T : Plugin> findPlugin(): T? = timeline.findPlugin<T>()

    override fun plugin(name: String): UniversalPlugin? = timeline.plugin(name)

    override fun <T : UniversalPlugin> plugins(clazz: Class<T>): List<T> {
        val matches = mutableListOf<T>()
        pluginsSnapshot().forEach { plugin ->
            if (clazz.isInstance(plugin)) {
                @Suppress("UNCHECKED_CAST")
                matches.add(plugin as T)
            }
        }
        return matches
    }

    public fun remove(plugin: Plugin): Amplitude {
        timeline.remove(plugin)
        return this
    }

    /**
     * Remove a [UniversalPlugin], including a bare plugin hosted in the enrichment stage.
     */
    public fun remove(plugin: UniversalPlugin): Amplitude {
        timeline.remove(plugin)
        return this
    }

    public fun flush() {
        amplitudeScope.launch(amplitudeDispatcher) {
            isBuilt.await()

            timeline.applyClosure {
                (it as? EventPlugin)?.flush()
            }
        }
    }

    /**
     * The single plugin fan-out path. Snapshots timeline + store once and isolates every
     * invocation, so a plugin that throws an exception can't break the loop or the other
     * plugins. Errors (e.g. OutOfMemoryError) are not caught and propagate to the caller.
     * Never call while holding the identity lock (notify happens after it's released).
     */
    private fun notifyPlugins(block: (UniversalPlugin) -> Unit) {
        pluginsSnapshot().forEach { safelyNotify(it, block) }
    }

    private fun pluginsSnapshot(): List<UniversalPlugin> = timeline.pluginsSnapshot()

    /** Notifies legacy plugins of each changed individual id. */
    private fun notifyIdsChanged(
        change: IdentityChange,
        plugins: List<UniversalPlugin>,
    ) {
        if (change.userIdChanged) {
            plugins.filterIsInstance<Plugin>().forEach { safelyNotify(it) { p -> p.onUserIdChanged(store.userId) } }
        }
        if (change.deviceIdChanged) {
            plugins.filterIsInstance<Plugin>().forEach { safelyNotify(it) { p -> p.onDeviceIdChanged(store.deviceId) } }
        }
    }

    /**
     * Delivers the current identity to each plugin, read per plugin so a reentrant change
     * never leaves a later plugin with an obsolete identity.
     */
    private fun notifyIdentityChanged(plugins: List<UniversalPlugin> = pluginsSnapshot()) {
        plugins.forEach { plugin ->
            safelyNotify(plugin) { p ->
                p.onIdentityChanged(identity.let { IdentitySnapshot(it.userId, it.deviceId, it.userProperties) })
            }
        }
    }

    private fun <T : Any> safelyNotify(
        plugin: T,
        block: (T) -> Unit,
    ) {
        try {
            block(plugin)
        } catch (e: Exception) {
            logger.warn("Plugin '${plugin.identifier()}' threw during state callback: $e")
        }
    }

    private fun Any.identifier(): String =
        try {
            (this as? UniversalPlugin)?.name ?: this::class.java.name
        } catch (_: Exception) {
            this::class.java.name
        }

    private fun convertPropertiesToIdentify(userProperties: Map<String, Any?>?): Identify {
        val identify = Identify()
        userProperties?.forEach { property ->
            property.value?.let { identify.set(property.key, it) }
        }
        return identify
    }
}

private class AmplitudeAnalyticsClient(
    private val amplitude: Amplitude,
) : AnalyticsClient {
    override val identity: AnalyticsIdentity
        get() = amplitude.identity

    override val sessionId: Long
        get() = amplitude.sessionId

    override val optOut: Boolean
        get() = amplitude.optOut

    override fun track(
        eventType: String,
        eventProperties: Map<String, Any?>?,
    ) {
        amplitude.track(eventType, eventProperties, null)
    }
}

/**
 * DSL for creating an Amplitude instance with a [ConfigurationBuilder] block.
 *
 * Usage:
 * ```
 * Amplitude("api-key") {
 *     flushQueueSize = 10
 *     serverZone = ServerZone.EU
 * }
 * ```
 *
 * NOTE: this method should only be used for JVM application.
 */
public fun Amplitude(
    apiKey: String,
    configs: ConfigurationBuilder.() -> Unit,
): Amplitude {
    return Amplitude(ConfigurationBuilder(apiKey).apply(configs).build())
}

@OptIn(RestrictedAmplitudeFeature::class)
private object DisabledDiagnosticsClient : DiagnosticsClient {
    override fun setTag(name: String, value: String) {}

    override fun setTags(tags: Map<String, String>) {}

    override fun increment(name: String, size: Long) {}

    override fun recordHistogram(name: String, value: Double) {}

    override fun recordEvent(name: String, properties: Map<String, Any>?) {}

    override fun flush() {}

    override fun close() {}
}
