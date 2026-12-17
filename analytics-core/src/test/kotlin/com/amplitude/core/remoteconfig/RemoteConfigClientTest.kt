@file:OptIn(RestrictedAmplitudeFeature::class)

package com.amplitude.core.remoteconfig

import com.amplitude.common.Logger
import com.amplitude.common.jvm.ConsoleLogger
import com.amplitude.core.Configuration
import com.amplitude.core.RestrictedAmplitudeFeature
import com.amplitude.core.ServerZone
import com.amplitude.core.Storage
import com.amplitude.core.events.BaseEvent
import com.amplitude.core.platform.EventPipeline
import com.amplitude.core.remoteconfig.RemoteConfigClient.Key
import com.amplitude.core.remoteconfig.RemoteConfigClient.Key.AnalyticsSdk
import com.amplitude.core.remoteconfig.RemoteConfigClient.Key.Diagnostics
import com.amplitude.core.remoteconfig.RemoteConfigClient.Key.SessionReplayPrivacyConfig
import com.amplitude.core.remoteconfig.RemoteConfigClient.Key.SessionReplaySamplingConfig
import com.amplitude.core.remoteconfig.RemoteConfigClient.Source
import com.amplitude.core.utilities.InMemoryStorage
import com.amplitude.core.utilities.Time
import com.amplitude.core.utilities.http.HttpClient
import com.amplitude.core.utilities.http.ResponseHandler
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.net.URL
import java.util.concurrent.TimeUnit

class RemoteConfigClientTest {
    @TempDir
    lateinit var temporaryDirectory: File

    private val storage = InMemoryStorage()
    private val logger = spyk(ConsoleLogger())
    private val silentLogger =
        mockk<com.amplitude.common.Logger>(relaxed = true)
    private val testDispatcher = StandardTestDispatcher()
    private val testScope = TestScope(testDispatcher)
    private var now = System.currentTimeMillis()
    private val time = mockk<Time> { every { nowMillis() } answers { now } }

    // The client holds subscribers weakly, and deliveries are fully async. Retain test
    // callbacks so a natural GC (heap pressure across the suite) can't collect an inline
    // lambda before its delivery fires — production callers always keep a strong ref.
    private val retainedCallbacks = mutableListOf<RemoteConfigClient.RemoteConfigCallback>()

    private fun RemoteConfigClient.subscribeAndRetain(
        key: RemoteConfigClient.Key,
        deliveryMode: RemoteConfigClient.DeliveryMode = RemoteConfigClient.DeliveryMode.All,
        callback: RemoteConfigClient.RemoteConfigCallback,
    ) {
        retainedCallbacks.add(callback)
        subscribe(key, deliveryMode, callback)
    }

    private fun createClient(
        serverZone: ServerZone = ServerZone.US,
        apiKey: String = "test-key",
        // Use emptyApiConfig to control whether to return empty config or default config
        emptyApiConfig: Boolean = true,
        // Custom response for testing edge cases
        customResponse: HttpClient.Response? = null,
        // Use logger that can be verified vs silent logger for clean output
        useVerifiableLogger: Boolean = false,
    ): RemoteConfigClientImpl {
        // Create a mock HttpClient that returns configurable responses
        val mockHttpClient = mockk<HttpClient>()
        every { mockHttpClient.request(any()) } returns (
            customResponse ?: HttpClient.Response(
                statusCode = 200,
                body =
                    if (emptyApiConfig) {
                        """{"configs": {}}"""
                    } else {
                        DEFAULT_API_REMOTE_CONFIG_JSON.trimIndent()
                    },
                headers = emptyMap(),
                statusMessage = "OK",
            )
        )

        return RemoteConfigClientImpl(
            apiKey = apiKey,
            serverZone = serverZone,
            coroutineScope = testScope,
            networkIODispatcher = testDispatcher,
            storageIODispatcher = testDispatcher,
            remoteConfigStorage = StorageBackedRemoteConfigStorage(storage),
            httpClient = mockHttpClient,
            logger = if (useVerifiableLogger) logger else silentLogger,
            time = time,
        )
    }

    // region Subscription Management

    @Test
    fun `subscribe with cached data - multiple callbacks for same key all receive updates`() =
        runTest {
            val client = createClient()
            val callbacks = mutableListOf<ConfigMap?>()

            // Pre-populate storage with all expected keys to avoid invalidation
            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            // Subscribe multiple callbacks to same key
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, _, _ ->
                callbacks.add(
                    config,
                )
            }
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, _, _ ->
                callbacks.add(
                    config,
                )
            }
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, _, _ ->
                callbacks.add(
                    config,
                )
            }

            testDispatcher.scheduler.advanceUntilIdle()

            // 3 CACHE callbacks + 3 REMOTE callbacks (empty config from emptyApiConfig)
            assertEquals(6, callbacks.size)
            // First 3 are cache, last 3 are remote (empty)
            callbacks.take(3).forEach { assertEquals("medium", it!!["defaultMaskLevel"]) }
            callbacks.drop(3).forEach { assertNull(it) }
        }

    @Test
    fun `subscribe with cached data - different keys receive only their config`() =
        runTest {
            val client = createClient()
            val privacyCallbacks = mutableListOf<Pair<ConfigMap?, Source>>()
            val samplingCallbacks = mutableListOf<Pair<ConfigMap?, Source>>()

            // Pre-populate storage with both configs
            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            // Subscribe to different keys
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, _ ->
                privacyCallbacks.add(config to source)
            }
            client.subscribeAndRetain(SessionReplaySamplingConfig) { config, source, _ ->
                samplingCallbacks.add(config to source)
            }

            testDispatcher.scheduler.advanceUntilIdle()

            // CACHE callback has specific config; REMOTE callback is empty (emptyApiConfig)
            assertTrue(privacyCallbacks.size >= 1)
            val privacyCache = privacyCallbacks.first { it.second == Source.CACHE }.first!!
            assertEquals("medium", privacyCache["defaultMaskLevel"])
            assertFalse(privacyCache.containsKey("sample_rate"))

            assertTrue(samplingCallbacks.size >= 1)
            val samplingCache = samplingCallbacks.first { it.second == Source.CACHE }.first!!
            assertEquals(1.0, samplingCache["sample_rate"])
            assertEquals(true, samplingCache["capture_enabled"])
        }

    @Test
    fun `subscribe with weak references - external counter tracks temp callback behavior`() =
        runTest {
            val client = createClient(emptyApiConfig = false)
            var tempCallbackInvocations = 0
            var persistentCallbackInvocations = 0

            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            // Add persistent callback that stays in memory
            val persistentCallback =
                RemoteConfigClient.RemoteConfigCallback { _, _, _ ->
                    persistentCallbackInvocations++
                }
            client.subscribeAndRetain(SessionReplayPrivacyConfig, callback = persistentCallback)
            testDispatcher.scheduler.advanceUntilIdle()
            // Persistent callback should have received initial cache + remote
            assertEquals(
                2,
                persistentCallbackInvocations,
                "Persistent callback should receive initial cache",
            )

            // Advance past the cooldown before subscribing again
            now += 15 * 60 * 1_000L

            // Create temp callbacks in limited scope with counter
            run {
                val tempCallback =
                    RemoteConfigClient.RemoteConfigCallback { _, _, _ ->
                        tempCallbackInvocations++
                    }
                // Intentionally NOT retained — this callback must be GC-eligible.
                client.subscribe(SessionReplayPrivacyConfig, callback = tempCallback)
            }
            testDispatcher.scheduler.advanceUntilIdle()

            // Temp callback should have received initial cache + remote
            assertEquals(2, tempCallbackInvocations, "Temp callbacks should receive initial cache")

            // Force GC and trigger cleanup
            repeat(5) {
                System.gc()
                Thread.sleep(10)
            }

            // Advance past the cooldown and trigger an explicit refresh. A successful
            // refresh broadcasts to all live subscribers (persistent), while the GC'd
            // temp callback receives nothing.
            now += 15 * 60 * 1_000L
            client.updateConfigs()
            testDispatcher.scheduler.advanceUntilIdle()

            // Add a new subscriber to trigger dead-reference cleanup.
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, _, _ -> }
            testDispatcher.scheduler.advanceUntilIdle()

            // Temp callback was invoked before GC; persistent keeps receiving refresh updates.
            assertTrue(tempCallbackInvocations >= 2)
            assertTrue(persistentCallbackInvocations >= 3)

            // Keep a strong reference to the persistent callback past the assertions so
            // GC above can't collect it — otherwise the refresh broadcast would find no
            // live subscriber (the var is otherwise unused after subscribe).
            assertNotNull(persistentCallback)
        }

    @Test
    fun `subscribe with callback exceptions - isolate exception and don't cascade failure`() =
        runTest {
            val client = createClient(useVerifiableLogger = true)
            val workingCallbacks = mutableListOf<Pair<ConfigMap?, Source>>()

            // Pre-populate storage to ensure callbacks are triggered
            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            // Add callback that throws exception
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, _, _ ->
                throw RuntimeException("Test exception")
            }

            // Add working callbacks
            client.subscribeAndRetain(
                SessionReplayPrivacyConfig,
            ) { config, source, _ -> workingCallbacks.add(config to source) }
            client.subscribeAndRetain(
                SessionReplayPrivacyConfig,
            ) { config, source, _ -> workingCallbacks.add(config to source) }

            testDispatcher.scheduler.advanceUntilIdle()

            // 2 CACHE + 2 REMOTE (empty from emptyApiConfig) = 4
            assertEquals(4, workingCallbacks.size)
            assertEquals(2, workingCallbacks.count { it.second == Source.CACHE })
            assertEquals(2, workingCallbacks.count { it.second == Source.REMOTE })
            verify {
                logger.error(
                    match<String> { it.contains("Exception in subscriber callback") },
                )
            }
        }

    @Test
    fun `subscribe with immediate cache notification - correct source and data`() =
        runTest {
            val client = createClient()

            // Pre-populate storage with nested config blob
            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                """
                {
                    "sessionReplay": {
                        "sr_android_privacy_config": {
                            "defaultMaskLevel": "strict"
                        },
                        "sr_android_sampling_config": {
                            "sample_rate": 0.003,
                            "capture_enabled": false
                        }
                    }
                }
                """.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            val results = mutableListOf<Triple<ConfigMap?, Source, Long?>>()

            // Subscribe - should immediately get cached data, then REMOTE
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, timestamp ->
                results.add(Triple(config, source, timestamp))
            }

            testDispatcher.scheduler.advanceUntilIdle()

            // First callback is CACHE with original data
            assertTrue(results.size >= 1)
            val cacheResult = results.first { it.second == Source.CACHE }
            val cacheConfig = cacheResult.first!!
            assertEquals(Source.CACHE, cacheResult.second)
            assertEquals(1234567890L, cacheResult.third)
            assertEquals("strict", cacheConfig["defaultMaskLevel"])
        }

    @Test
    fun `subscribe multiple times with same callback - each creates separate registration`() =
        runTest {
            val client = createClient(useVerifiableLogger = true)
            var callCount = 0

            // Pre-populate storage to ensure callbacks are triggered
            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                """
                {
                    "sessionReplay": {
                        "sr_android_privacy_config": {
                            "defaultMaskLevel": "moderate"
                        },
                        "sr_android_sampling_config": {
                            "sample_rate": 0.15,
                            "capture_enabled": true
                        }
                    }
                }
                """.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            val callback = RemoteConfigClient.RemoteConfigCallback { _, _, _ -> callCount++ }

            // Subscribe same callback reference multiple times
            client.subscribeAndRetain(SessionReplayPrivacyConfig, callback = callback)
            client.subscribeAndRetain(SessionReplayPrivacyConfig, callback = callback)
            client.subscribeAndRetain(SessionReplayPrivacyConfig, callback = callback)

            testDispatcher.scheduler.advanceUntilIdle()

            // 3 CACHE + 3 REMOTE (empty from emptyApiConfig) = 6
            assertEquals(6, callCount)
            verify(exactly = 3) { logger.debug(match<String> { it.contains("Added subscriber") }) }
        }

    @Test
    fun `subscribe with old-format cache - stale blob is ignored and overwritten by fetch`() =
        runTest {
            // emptyApiConfig = false so the fetch returns a real nested blob. This
            // guards the prior fire-and-forget clear race: the stale blob must be
            // replaced by the fetched nested config, never clobbering it back to empty.
            val client = createClient(useVerifiableLogger = true, emptyApiConfig = false)
            val results = mutableListOf<Pair<ConfigMap?, Source>>()

            // Pre-populate storage with old pre-flattened format (keys contain dots)
            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                """
                {
                    "sessionReplay.sr_android_privacy_config": {
                        "defaultMaskLevel": "light"
                    }
                }
                """.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, _ ->
                results.add(config to source)
            }

            testDispatcher.scheduler.advanceUntilIdle()

            // Old-format blob is detected and ignored — no CACHE delivery
            assertFalse(results.any { it.second == Source.CACHE }, "Old-format stale blob must not produce a CACHE delivery")
            // The fetch must overwrite storage with the nested format: top-level
            // "sessionReplay" key present, no dotted keys remaining.
            val storedKeys =
                org.json.JSONObject(storage.read(Storage.Constants.REMOTE_CONFIG)!!)
                    .keys().asSequence().toList()
            assertTrue(storedKeys.contains("sessionReplay"), "Fetched nested blob must be stored")
            assertFalse(storedKeys.any { "." in it }, "Old dotted keys must be gone from storage")
            verify { logger.debug(match<String> { it.contains("old pre-flattened cache format") }) }
        }

    // endregion Subscription Management

    // region Rate Limiting

    @Test
    fun `consecutive subscribe calls during in-flight fetch - both should be notified`() =
        runTest {
            // Create a mock HttpClient that we can control when it returns
            val mockHttpClient = mockk<HttpClient>()
            val requestSlot = slot<HttpClient.Request>()

            every { mockHttpClient.request(capture(requestSlot)) } returns
                HttpClient.Response(
                    statusCode = 200,
                    body = DEFAULT_API_REMOTE_CONFIG_JSON.trimIndent(),
                    headers = emptyMap(),
                    statusMessage = "OK",
                )

            val client =
                RemoteConfigClientImpl(
                    apiKey = "test-key",
                    serverZone = ServerZone.US,
                    coroutineScope = testScope,
                    networkIODispatcher = testDispatcher,
                    storageIODispatcher = testDispatcher,
                    storage = storage,
                    httpClient = mockHttpClient,
                    logger = silentLogger,
                )

            val firstCallbackResults = mutableListOf<Pair<ConfigMap?, Source>>()
            val secondCallbackResults = mutableListOf<Pair<ConfigMap?, Source>>()

            // Ensure no rate limiting by setting timestamp to 0 (old enough)
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "0")

            // First subscribe call - should trigger HTTP request
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, _ ->
                firstCallbackResults.add(config to source)
            }

            // Second subscribe call immediately after - should NOT trigger another HTTP request
            // but should still get notified when first request completes
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, _ ->
                secondCallbackResults.add(config to source)
            }

            // Advance the dispatcher to complete both subscribe calls and the HTTP request
            testDispatcher.scheduler.advanceUntilIdle()

            // Verify HTTP request was made only once
            assertTrue(requestSlot.isCaptured, "Should have made exactly one HTTP request")

            // Verify both callbacks received the remote config
            assertTrue(
                firstCallbackResults.any { it.second == Source.REMOTE },
                "First callback should receive REMOTE config. Got: $firstCallbackResults",
            )
            assertTrue(
                secondCallbackResults.any { it.second == Source.REMOTE },
                "Second callback should receive REMOTE config. Got: $secondCallbackResults",
            )

            // Verify both got the same config data
            val firstRemoteConfig = firstCallbackResults.first { it.second == Source.REMOTE }.first
            val secondRemoteConfig = secondCallbackResults.first { it.second == Source.REMOTE }.first
            assertEquals(firstRemoteConfig, secondRemoteConfig, "Both callbacks should get the same config")
        }

    @Test
    fun `in-flight fetch protection - multiple consecutive calls result in single request with proper skipping`() =
        runTest {
            val requestSlot = slot<HttpClient.Request>()
            val requestSlots = mutableListOf<HttpClient.Request>()
            val mockHttpClient = mockk<HttpClient>()

            // Capture all requests to verify only one is made
            every { mockHttpClient.request(capture(requestSlot)) } answers {
                requestSlots.add(requestSlot.captured)
                HttpClient.Response(
                    statusCode = 200,
                    body = DEFAULT_API_REMOTE_CONFIG_JSON.trimIndent(),
                    headers = emptyMap(),
                    statusMessage = "OK",
                )
            }

            val client =
                RemoteConfigClientImpl(
                    apiKey = "test-key",
                    serverZone = ServerZone.US,
                    coroutineScope = testScope,
                    networkIODispatcher = testDispatcher,
                    storageIODispatcher = testDispatcher,
                    remoteConfigStorage = StorageBackedRemoteConfigStorage(storage),
                    httpClient = mockHttpClient,
                    logger = logger,
                    time = time,
                )

            val callbackResults = mutableListOf<Pair<ConfigMap?, Source>>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, _ ->
                callbackResults.add(config to source)
            }

            // Make multiple consecutive updateConfigs calls
            client.updateConfigs()
            client.updateConfigs()
            client.updateConfigs()

            testDispatcher.scheduler.advanceUntilIdle()

            // Verify only one HTTP request was made despite multiple calls
            assertEquals(1, requestSlots.size, "Should make only one HTTP request despite multiple updateConfigs calls")

            // Verify callback received remote config
            assertTrue(
                callbackResults.size == 1 &&
                    callbackResults.first().second == Source.REMOTE,
                "Should receive one REMOTE config from successful fetch",
            )

            // Advance past the cooldown and verify that new calls can proceed
            now += 15 * 60 * 1_000L
            requestSlots.clear()

            client.updateConfigs()
            testDispatcher.scheduler.advanceUntilIdle()

            // Should allow new request after previous fetch completed
            assertEquals(1, requestSlots.size, "Should allow new request after previous fetch completed")
        }

    @Test
    fun `rate limiting - blocks calls within interval and allows calls after interval with proper timing`() =
        runTest {
            var now = 1_000_000L
            val time = mockk<Time>()
            every { time.nowMillis() } answers { now }
            val requestSlots = mutableListOf<HttpClient.Request>()
            val mockHttpClient = mockk<HttpClient>()

            every { mockHttpClient.request(any()) } answers {
                val request = firstArg<HttpClient.Request>()
                requestSlots.add(request)
                HttpClient.Response(
                    statusCode = 200,
                    body = DEFAULT_API_REMOTE_CONFIG_JSON.trimIndent(),
                    headers = emptyMap(),
                    statusMessage = "OK",
                )
            }

            val client =
                RemoteConfigClientImpl(
                    apiKey = "test-key",
                    serverZone = ServerZone.US,
                    coroutineScope = testScope,
                    networkIODispatcher = testDispatcher,
                    storageIODispatcher = testDispatcher,
                    remoteConfigStorage = StorageBackedRemoteConfigStorage(storage),
                    httpClient = mockHttpClient,
                    logger = logger,
                    time = time,
                )

            val callbackResults = mutableListOf<Pair<ConfigMap?, Source>>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, _ ->
                callbackResults.add(config to source)
            }

            // Test 1: No previous timestamp - should allow request
            client.updateConfigs()
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(1, requestSlots.size, "Should allow request when no previous timestamp exists")

            // Test 2: One millisecond inside the 15-minute window - should block requests
            now += 15 * 60 * 1_000L - 1
            val recentTimestamp = now - (15 * 60 * 1_000L - 1)
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, recentTimestamp.toString())
            requestSlots.clear()

            client.updateConfigs()
            client.updateConfigs() // Multiple calls should all be blocked
            testDispatcher.scheduler.advanceUntilIdle()

            assertTrue(requestSlots.isEmpty(), "Should block requests within 15-minute rate limit window")

            // Test 3: One millisecond outside the 15-minute window - should allow request
            now += 2
            val oldTimestamp = now - (15 * 60 * 1_000L + 1)
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, oldTimestamp.toString())
            requestSlots.clear()

            client.updateConfigs()
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(1, requestSlots.size, "Should allow request after 15-minute rate limit window expires")

            // Test 4: Verify timestamp gets updated after successful fetch
            val storedTimestamp = storage.read(Storage.Constants.REMOTE_CONFIG_TIMESTAMP)?.toLongOrNull()

            assertTrue(
                storedTimestamp != null && storedTimestamp > oldTimestamp,
                "Should update timestamp after successful fetch",
            )
            assertEquals(now, storedTimestamp, "Updated timestamp should match the successful fetch time")

            // Verify callback received remote configs from allowed requests
            assertTrue(
                callbackResults.any { it.second == Source.REMOTE },
                "Should receive REMOTE configs from successful fetches",
            )
        }

    @Nested
    inner class ClockChanges {
        private val now = 1_000_000L
        private val time = mockk<Time> { every { nowMillis() } returns now }

        @ParameterizedTest
        @ValueSource(longs = [-120_000L, 120_000L, -840_000L, 840_000L])
        fun `should throttle when persisted timestamp is within fifteen minutes in either direction`(offsetMs: Long) =
            runTest {
                storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, (now + offsetMs).toString())
                val http = httpClientReturning(successResponse())
                val client = createRetryClient(http, time = time)

                client.updateConfigs()
                testDispatcher.scheduler.advanceUntilIdle()

                verify(exactly = 0) { http.request(any()) }
            }

        @ParameterizedTest
        @ValueSource(longs = [-960_000L, 960_000L])
        fun `should fetch when persisted timestamp is over fifteen minutes away in either direction`(offsetMs: Long) =
            runTest {
                storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, (now + offsetMs).toString())
                val http = httpClientReturning(successResponse())
                val client = createRetryClient(http, time = time)

                client.updateConfigs()
                testDispatcher.scheduler.advanceUntilIdle()

                verify(exactly = 1) { http.request(any()) }
            }
    }

    // endregion Rate Limiting

    // region API Response Edge Cases

    @Test
    fun `API returns null response body`() =
        runTest {
            val client =
                createClient(
                    customResponse =
                        HttpClient.Response(
                            statusCode = 200,
                            body = null,
                            headers = emptyMap(),
                            statusMessage = "OK",
                        ),
                )

            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            val results = mutableListOf<Source>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, source, _ -> results.add(source) }
            testDispatcher.scheduler.advanceUntilIdle()

            // Cache satisfies the subscribe; a failed fetch delivers no failure callback.
            assertTrue(results.contains(Source.CACHE), "Should receive cached config despite null API response")
            assertFalse(results.contains(Source.REMOTE), "No failure callback once cache was delivered")
        }

    @Test
    fun `API returns malformed JSON`() =
        runTest {
            val client =
                createClient(
                    customResponse =
                        HttpClient.Response(
                            statusCode = 200,
                            body = """{this is not valid json at all}""",
                            headers = emptyMap(),
                            statusMessage = "OK",
                        ),
                )

            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
            )

            val results = mutableListOf<Source>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, source, _ -> results.add(source) }
            testDispatcher.scheduler.advanceUntilIdle()

            // Cache satisfies the subscribe; a failed parse delivers no failure callback.
            assertTrue(results.contains(Source.CACHE), "Should receive cached config despite malformed JSON")
            assertFalse(results.contains(Source.REMOTE), "No failure callback once cache was delivered")
        }

    @Test
    fun `API returns JSON with null config fields`() =
        runTest {
            val client =
                createClient(
                    customResponse =
                        HttpClient.Response(
                            statusCode = 200,
                            body =
                                """
                                {
                                    "configs": {
                                        "sessionReplay": {
                                            "sr_android_privacy_config": null,
                                            "sr_android_sampling_config": {
                                                "sample_rate": null,
                                                "capture_enabled": null
                                            }
                                        }
                                    }
                                }
                                """.trimIndent(),
                            headers = emptyMap(),
                            statusMessage = "OK",
                        ),
                )

            var callbackCount = 0
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, _, _ -> callbackCount++ }
            client.subscribeAndRetain(SessionReplaySamplingConfig) { _, _, _ -> callbackCount++ }
            testDispatcher.scheduler.advanceUntilIdle()

            client.updateConfigs() // Should handle null fields gracefully
            testDispatcher.scheduler.advanceUntilIdle()

            assertTrue(callbackCount >= 1, "Client should handle null fields without crashing")
        }

    @Test
    fun `API returns JSON with wrong data types`() =
        runTest {
            val client =
                createClient(
                    customResponse =
                        HttpClient.Response(
                            statusCode = 200,
                            body =
                                """
                                {
                                    "configs": {
                                        "sessionReplay": {
                                            "sr_android_privacy_config": "this should be an object",
                                            "sr_android_sampling_config": [1, 2, 3, "array instead of object"]
                                        }
                                    }
                                }
                                """.trimIndent(),
                            headers = emptyMap(),
                            statusMessage = "OK",
                        ),
                )

            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            val results = mutableListOf<Source>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, source, _ ->
                results.add(source)
            }
            testDispatcher.scheduler.advanceUntilIdle()
            // CACHE from stored data + REMOTE (dot-path fails on wrong types, delivers empty)
            assertTrue(results.contains(Source.CACHE), "Should receive cached config")
            assertTrue(results.size >= 1, "Client should handle wrong data types without crashing")
        }

    @Test
    fun `API returns empty string response`() =
        runTest {
            val client =
                createClient(
                    customResponse =
                        HttpClient.Response(
                            statusCode = 200,
                            body = "",
                            headers = emptyMap(),
                            statusMessage = "OK",
                        ),
                )

            val results = mutableListOf<Triple<ConfigMap?, Source, Long?>>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, timestamp ->
                results.add(Triple(config, source, timestamp))
            }
            testDispatcher.scheduler.advanceUntilIdle()

            // No CACHE (no pre-populated storage). Fetch fails (empty body) → null REMOTE delivered.
            assertEquals(1, results.size, "Expected one null REMOTE callback on empty response")
            assertNull(results.single().first, "Config should be null on failed fetch")
            assertEquals(Source.REMOTE, results.single().second, "Source should be REMOTE on fetch failure")
        }

    @Test
    fun `API returns 500 error`() =
        runTest {
            val client =
                createClient(
                    customResponse =
                        HttpClient.Response(
                            statusCode = 500,
                            body = """{"error": "Something went wrong"}""",
                            headers = emptyMap(),
                            statusMessage = "Internal Server Error",
                        ),
                )

            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            val results = mutableListOf<Source>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, source, _ -> results.add(source) }
            testDispatcher.scheduler.advanceUntilIdle()

            // Cache satisfies the subscribe; a 500 fetch failure delivers no failure callback.
            assertTrue(results.contains(Source.CACHE), "Should receive cached config despite server error")
            assertFalse(results.contains(Source.REMOTE), "No failure callback once cache was delivered")
        }

    @Test
    fun `API returns deeply nested garbage JSON`() =
        runTest {
            val client =
                createClient(
                    customResponse =
                        HttpClient.Response(
                            statusCode = 200,
                            body =
                                """
                                {
                                    "configs": {
                                        "sessionReplay": {
                                            "sr_android_privacy_config": {
                                                "nested": {
                                                    "deeply": {
                                                        "very": {
                                                            "much": {
                                                                "so": null,
                                                                "random": [{"key": "value"}, null, 42, true]
                                                            }
                                                        }
                                                    }
                                                },
                                                "defaultMaskLevel": 12345
                                            }
                                        }
                                    }
                                }
                                """.trimIndent(),
                            headers = emptyMap(),
                            statusMessage = "OK",
                        ),
                )

            var callbackCount = 0
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, _, _ -> callbackCount++ }
            testDispatcher.scheduler.advanceUntilIdle()
            assertTrue(
                callbackCount == 1,
                "Client should handle deeply nested garbage without crashing",
            )

            // Advance past the cooldown before requesting an update
            now += 15 * 60 * 1_000L

            client.updateConfigs()
            testDispatcher.scheduler.advanceUntilIdle()
            assertTrue(
                callbackCount == 2,
                "Client should handle deeply nested garbage without crashing",
            )
        }

    @Test
    fun `API returns valid JSON but missing configs key`() =
        runTest {
            val client =
                createClient(
                    customResponse =
                        HttpClient.Response(
                            statusCode = 200,
                            body =
                                """
                                {
                                    "status": "success",
                                    "message": "Everything is fine",
                                    "data": {
                                        "someOtherField": "value"
                                    }
                                }
                                """.trimIndent(),
                            headers = emptyMap(),
                            statusMessage = "OK",
                        ),
                )

            val results = mutableListOf<Triple<ConfigMap?, Source, Long?>>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, timestamp ->
                results.add(Triple(config, source, timestamp))
            }
            testDispatcher.scheduler.advanceUntilIdle()

            // No CACHE. Missing "configs" key → fetch returns null → null REMOTE delivered.
            assertEquals(1, results.size, "Should deliver null REMOTE when configs key is missing")
            assertNull(results.single().first, "Config should be null when configs key absent")
            assertEquals(Source.REMOTE, results.single().second, "Source should be REMOTE")
        }

    // endregion API Response Edge Cases

    // region Additional Coverage

    @Test
    fun `server zone EU - uses correct endpoint URL`() =
        runTest {
            val requestSlot = slot<HttpClient.Request>()
            val mockHttpClient = mockk<HttpClient>()
            every { mockHttpClient.request(capture(requestSlot)) } returns
                HttpClient.Response(
                    statusCode = 200,
                    body = """{"configs": {}}""",
                    headers = emptyMap(),
                    statusMessage = "OK",
                )

            val client =
                RemoteConfigClientImpl(
                    apiKey = "test-key-eu",
                    serverZone = ServerZone.EU,
                    coroutineScope = testScope,
                    networkIODispatcher = testDispatcher,
                    storageIODispatcher = testDispatcher,
                    storage = storage,
                    httpClient = mockHttpClient,
                    logger = logger,
                )

            client.updateConfigs()
            testDispatcher.scheduler.advanceUntilIdle()

            // Verify correct EU endpoint URL is used
            assertTrue(requestSlot.isCaptured, "Should have captured HTTP request")
            val capturedRequest = requestSlot.captured
            val url = capturedRequest.url

            assertEquals(
                "https://sr-client-cfg.eu.amplitude.com/config/test-key-eu?config_group=android",
                url,
            )
            assertFalse(capturedRequest.headers.containsKey("Authorization"))
            assertEquals(
                HttpClient.Request.Method.GET,
                capturedRequest.method,
                "Should use GET method",
            )
        }

    @Test
    fun `server zone US - uses correct endpoint URL and sends SDK build version`() =
        runTest {
            val requestSlot = slot<HttpClient.Request>()
            val mockHttpClient = mockk<HttpClient>()
            every { mockHttpClient.request(capture(requestSlot)) } returns
                HttpClient.Response(
                    statusCode = 200,
                    body = """{"configs": {}}""",
                    headers = emptyMap(),
                    statusMessage = "OK",
                )

            val client =
                RemoteConfigClientImpl(
                    apiKey = "test-key-us",
                    serverZone = ServerZone.US,
                    coroutineScope = testScope,
                    networkIODispatcher = testDispatcher,
                    storageIODispatcher = testDispatcher,
                    storage = storage,
                    httpClient = mockHttpClient,
                    logger = logger,
                )

            client.updateConfigs()
            testDispatcher.scheduler.advanceUntilIdle()

            // Verify correct US endpoint URL is used
            assertTrue(requestSlot.isCaptured, "Should have captured HTTP request")
            val capturedRequest = requestSlot.captured
            val url = capturedRequest.url

            assertEquals(
                "https://sr-client-cfg.amplitude.com/config/test-key-us?config_group=android",
                url,
            )
            val sdkVersion = System.getProperty("amplitude.test.sdkVersion")
            assertEquals("amplitude-kotlin/$sdkVersion", capturedRequest.headers["X-Client-Library"])
            assertFalse(capturedRequest.headers.containsKey("Authorization"))
            assertEquals(
                HttpClient.Request.Method.GET,
                capturedRequest.method,
                "Should use GET method",
            )
        }

    @Test
    fun `API key is encoded as a single URL path segment`() =
        runTest {
            val requestSlot = slot<HttpClient.Request>()
            val mockHttpClient = mockk<HttpClient>()
            every { mockHttpClient.request(capture(requestSlot)) } returns
                HttpClient.Response(
                    statusCode = 200,
                    body = """{"configs": {}}""",
                    headers = emptyMap(),
                    statusMessage = "OK",
                )

            val client =
                RemoteConfigClientImpl(
                    apiKey = "test/key ?#%+",
                    serverZone = ServerZone.US,
                    coroutineScope = testScope,
                    networkIODispatcher = testDispatcher,
                    storageIODispatcher = testDispatcher,
                    storage = storage,
                    httpClient = mockHttpClient,
                    logger = logger,
                )

            client.updateConfigs()
            testDispatcher.scheduler.advanceUntilIdle()

            assertTrue(requestSlot.isCaptured, "Should have captured HTTP request")
            val capturedRequest = requestSlot.captured
            val url = capturedRequest.url

            assertEquals(
                "https://sr-client-cfg.amplitude.com/config/test%2Fkey%20%3F%23%25%2B?config_group=android",
                url,
            )
            assertFalse(capturedRequest.headers.containsKey("Authorization"))
            assertEquals(
                HttpClient.Request.Method.GET,
                capturedRequest.method,
                "Should use GET method",
            )
        }

    @Test
    fun `should omit the API key and URL from remote config failure logs`() =
        runTest {
            MockWebServer().use { server ->
                val apiKey = "test-config-api-key"
                val path = "/config/$apiKey?config_group=android"
                val url = server.url(path).toString()
                server.enqueue(MockResponse().setStatus("HTTP/1.1 403 Forbidden for URL: $url"))
                val logger = mockk<Logger>(relaxed = true)
                val httpClient = HttpClient(Configuration(apiKey = apiKey), logger)
                val localHttpClient = mockk<HttpClient>()
                every { localHttpClient.request(any()) } answers {
                    val request = firstArg<HttpClient.Request>()
                    httpClient.request(request.copy(url = server.url(URL(request.url).file).toString()))
                }

                val client =
                    RemoteConfigClientImpl(
                        apiKey = apiKey,
                        serverZone = ServerZone.US,
                        coroutineScope = testScope,
                        networkIODispatcher = testDispatcher,
                        storageIODispatcher = testDispatcher,
                        storage = storage,
                        httpClient = localHttpClient,
                        logger = logger,
                    )

                client.updateConfigs()
                testDispatcher.scheduler.advanceUntilIdle()

                assertEquals(path, server.takeRequest(1, TimeUnit.SECONDS)?.path)
                verify(exactly = 0) {
                    logger.warn(match { it.contains(apiKey) })
                    logger.error(match { it.contains(apiKey) })
                }
                verify {
                    logger.warn("Failed to get input stream, falling back to error stream (HTTP 403): java.io.IOException")
                    logger.error("Client error on fetch remote config: 403")
                }
            }
        }

    @Test
    fun `should log only the exception class for an invalid remote config response`() =
        runTest {
            val responseBody = "synthetic-invalid-config"
            val client =
                createClient(
                    customResponse = HttpClient.Response(statusCode = 200, body = responseBody),
                    useVerifiableLogger = true,
                )

            client.updateConfigs()
            testDispatcher.scheduler.advanceUntilIdle()

            verify { logger.error("Failed to parse configs from response: org.json.JSONException") }
            verify(exactly = 0) { logger.error(match { responseBody in it }) }
        }

    @Test
    fun `ConfigMap extension functions - safe type extraction`() {
        val testConfig: ConfigMap =
            mapOf(
                "stringValue" to "test",
                "booleanValue" to true,
                "doubleValue" to 3.14,
                "intValue" to 42,
                "numberAsString" to "123",
                "stringList" to listOf("a", "b", "c"),
                "mixedList" to listOf("string", 123),
                "wrongType" to mapOf("nested" to "object"),
            )

        // Test getString
        assertEquals("test", testConfig.getString("stringValue"))
        assertEquals("default", testConfig.getString("nonExistent", "default"))
        assertEquals("", testConfig.getString("nonExistent"))

        // Test getBoolean
        assertEquals(true, testConfig.getBoolean("booleanValue"))
        assertEquals(false, testConfig.getBoolean("nonExistent"))
        assertEquals(false, testConfig.getBoolean("stringValue"))

        // Test getDouble with various input types
        assertEquals(3.14, testConfig.getDouble("doubleValue"))
        assertEquals(42.0, testConfig.getDouble("intValue")) // Number conversion
        assertEquals(123.0, testConfig.getDouble("numberAsString")) // String conversion
        assertEquals(0.0, testConfig.getDouble("nonExistent"))
        assertEquals(0.0, testConfig.getDouble("wrongType"))

        // Test getInt with various input types
        assertEquals(42, testConfig.getInt("intValue"))
        assertEquals(3, testConfig.getInt("doubleValue")) // Number conversion
        assertEquals(123, testConfig.getInt("numberAsString")) // String conversion
        assertEquals(0, testConfig.getInt("nonExistent"))
        assertEquals(0, testConfig.getInt("wrongType"))

        // Test getStringList
        assertEquals(listOf("a", "b", "c"), testConfig.getStringList("stringList"))
        assertEquals(listOf("string"), testConfig.getStringList("mixedList")) // Filters non-strings
        assertEquals(emptyList<String>(), testConfig.getStringList("nonExistent"))
        assertEquals(emptyList<String>(), testConfig.getStringList("wrongType"))
    }

    @Test
    fun `successful remote config storage write`() =
        runTest {
            val client =
                createClient(
                    emptyApiConfig = false,
                    useVerifiableLogger = true,
                    customResponse =
                        HttpClient.Response(
                            statusCode = 200,
                            body = DEFAULT_API_REMOTE_CONFIG_JSON.trimIndent(),
                            headers = emptyMap(),
                            statusMessage = "OK",
                        ),
                )

            var remoteCallbacks = mutableListOf<Pair<ConfigMap?, Source>>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, _ ->
                remoteCallbacks.add(config to source)
            }
            testDispatcher.scheduler.advanceUntilIdle()

            client.updateConfigs()
            testDispatcher.scheduler.advanceUntilIdle()

            // Should have stored config and triggered REMOTE notification
            assertTrue(
                remoteCallbacks.any { it.second == Source.REMOTE },
                "Should receive REMOTE config",
            )
            verify {
                logger.debug(
                    match<String> { it.contains("Successfully stored remote configs to storage") },
                )
            }
        }

    @Test
    fun `storage read failure - handles exceptions gracefully`() =
        runTest {
            // Use a custom storage that throws exceptions
            val failingStorage =
                object : Storage {
                    override fun read(key: Storage.Constants): String? {
                        throw RuntimeException("Storage read failed")
                    }

                    override suspend fun write(
                        key: Storage.Constants,
                        value: String,
                    ) {
                    }

                    override suspend fun remove(key: Storage.Constants) {}

                    override suspend fun writeEvent(event: BaseEvent) {}

                    override suspend fun rollover() {}

                    override fun readEventsContent(): List<Any> = emptyList()

                    override suspend fun getEventsString(content: Any): String = ""

                    override fun getResponseHandler(
                        eventPipeline: EventPipeline,
                        configuration: Configuration,
                        scope: CoroutineScope,
                        storageDispatcher: CoroutineDispatcher,
                    ): ResponseHandler = mockk()
                }

            val client =
                RemoteConfigClientImpl(
                    apiKey = "test-key",
                    serverZone = ServerZone.US,
                    coroutineScope = testScope,
                    networkIODispatcher = testDispatcher,
                    storageIODispatcher = testDispatcher,
                    storage = failingStorage,
                    httpClient =
                        mockk<HttpClient>().apply {
                            every { request(any()) } returns
                                HttpClient.Response(
                                    statusCode = 200,
                                    body = """{"configs": {}}""",
                                    headers = emptyMap(),
                                    statusMessage = "OK",
                                )
                        },
                    logger = logger,
                )

            val callbacks = mutableListOf<Pair<ConfigMap?, Source>>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, _ ->
                callbacks.add(config to source)
            }
            testDispatcher.scheduler.advanceUntilIdle()

            // A cache-read failure is logged and yields no CACHE delivery. The fetch
            // itself succeeds (empty configs), so the subscriber receives exactly one
            // REMOTE callback with a null config (key absent) instead of hanging.
            assertFalse(
                callbacks.any { it.second == Source.CACHE },
                "Should not deliver cache on storage read failure",
            )
            assertEquals(1, callbacks.size, "Subscriber should be notified exactly once")
            assertNull(callbacks.first().first, "Absent key from empty fetch resolves to null")
            assertEquals(Source.REMOTE, callbacks.first().second)
            verify {
                logger.error(
                    match<String> { it.contains("Failed to parse all stored configs") },
                )
            }
        }

    @Test
    fun `rate-limit timestamp read failure - handled gracefully without leaking`() =
        runTest {
            // Storage where the cache blob is absent (no CACHE delivery) and the
            // persisted timestamp read throws. The refresh must
            // swallow that error, fall through to the fetch, and not crash.
            val rateLimitFailingStorage =
                object : Storage {
                    override fun read(key: Storage.Constants): String? {
                        if (key == Storage.Constants.REMOTE_CONFIG_TIMESTAMP) {
                            throw RuntimeException("Timestamp read failed")
                        }
                        return null
                    }

                    override suspend fun write(
                        key: Storage.Constants,
                        value: String,
                    ) {
                    }

                    override suspend fun remove(key: Storage.Constants) {}

                    override suspend fun writeEvent(event: BaseEvent) {}

                    override suspend fun rollover() {}

                    override fun readEventsContent(): List<Any> = emptyList()

                    override suspend fun getEventsString(content: Any): String = ""

                    override fun getResponseHandler(
                        eventPipeline: EventPipeline,
                        configuration: Configuration,
                        scope: CoroutineScope,
                        storageDispatcher: CoroutineDispatcher,
                    ): ResponseHandler = mockk()
                }

            val client =
                RemoteConfigClientImpl(
                    apiKey = "test-key",
                    serverZone = ServerZone.US,
                    coroutineScope = testScope,
                    networkIODispatcher = testDispatcher,
                    storageIODispatcher = testDispatcher,
                    remoteConfigStorage = StorageBackedRemoteConfigStorage(rateLimitFailingStorage),
                    httpClient =
                        mockk<HttpClient>().apply {
                            every { request(any()) } returns
                                HttpClient.Response(
                                    statusCode = 200,
                                    body = """{"configs": {}}""",
                                    headers = emptyMap(),
                                    statusMessage = "OK",
                                )
                        },
                    logger = logger,
                    time = time,
                )

            val callbacks = mutableListOf<Pair<ConfigMap?, Source>>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, _ ->
                callbacks.add(config to source)
            }
            testDispatcher.scheduler.advanceUntilIdle()

            // Expire the initial success before refreshing with a failed timestamp read.
            now += 15 * 60 * 1_000L
            client.updateConfigs()
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(2, callbacks.size, "Subscriber should receive both the initial fetch and the refresh")
            assertTrue(
                callbacks.all { it.first == null && it.second == Source.REMOTE },
                "All deliveries are null REMOTE from the empty fetch, got: $callbacks",
            )
        }

    @Test
    fun `corrupted storage data - handles parsing exceptions`() =
        runTest {
            val client = createClient(useVerifiableLogger = true)

            // Write corrupted JSON to storage
            storage.write(Storage.Constants.REMOTE_CONFIG, "{this is corrupted json")
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "not_a_number")

            val results = mutableListOf<Source>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, source, _ ->
                results.add(source)
            }
            testDispatcher.scheduler.advanceUntilIdle()

            // No CACHE callback (corrupted), but REMOTE callback fires (empty from emptyApiConfig)
            assertFalse(results.contains(Source.CACHE), "Should not deliver corrupted cache")
            assertTrue(results.contains(Source.REMOTE), "Should still receive REMOTE notification")
            verify {
                logger.error(
                    match<String> { it.contains("Failed to parse all stored configs") },
                )
            }
        }

    @Test
    fun `storage with non-map values at top level - still resolves valid nested paths`() =
        runTest {
            val client = createClient(useVerifiableLogger = true)

            // Write storage with mixed data types at top level
            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                """
                {
                    "sessionReplay": {
                        "sr_android_privacy_config": {
                            "defaultMaskLevel": "medium"
                        },
                        "sr_android_sampling_config": {
                            "sample_rate": 1.0,
                            "capture_enabled": true
                        }
                    },
                    "invalidKey1": "string_instead_of_object",
                    "invalidKey2": [1, 2, 3]
                }
                """.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            var callbackInvoked = false
            // Hold a strong reference: subscribers are weakly held, and the full suite
            // can GC an inline lambda before the cache delivery fires.
            val callback =
                RemoteConfigClient.RemoteConfigCallback { _, _, _ ->
                    callbackInvoked = true
                }
            client.subscribeAndRetain(SessionReplayPrivacyConfig, callback = callback)
            testDispatcher.scheduler.advanceUntilIdle()

            // Should resolve the valid nested path despite other top-level junk
            assertTrue(callbackInvoked, "Should resolve valid dot-path despite non-map top-level entries")
            assertNotNull(callback)
        }

    // endregion Additional Coverage

    // region DeliveryMode

    @Nested
    inner class WaitForRemoteDeliveryMode {
        @Test
        fun `WaitForRemote delivers remote when fetch returns within timeout`() =
            runTest {
                val client = createClient(emptyApiConfig = false)
                val results = mutableListOf<Triple<ConfigMap?, Source, Long?>>()
                storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "0")

                client.subscribeAndRetain(
                    key = SessionReplayPrivacyConfig,
                    deliveryMode = RemoteConfigClient.DeliveryMode.WaitForRemote(timeoutMs = 5_000L),
                ) { config, source, timestamp ->
                    results.add(Triple(config, source, timestamp))
                }

                testDispatcher.scheduler.advanceUntilIdle()

                assertEquals(1, results.size, "Expected exactly one initial delivery, got: $results")
                assertEquals(Source.REMOTE, results.single().second)
                assertEquals("medium", results.single().first!!["defaultMaskLevel"])
            }

        @Test
        fun `WaitForRemote falls back to cache when fetch fails`() =
            runTest {
                // HTTP returns 500. WaitForRemote can't get a remote, so it falls back to
                // the cached value (mirrors iOS) rather than signalling a failure.
                val mockHttpClient = mockk<HttpClient>()
                every { mockHttpClient.request(any()) } returns
                    HttpClient.Response(
                        statusCode = 500,
                        body = "",
                        headers = emptyMap(),
                        statusMessage = "Internal Server Error",
                    )
                val client =
                    RemoteConfigClientImpl(
                        apiKey = "test-key",
                        serverZone = ServerZone.US,
                        coroutineScope = testScope,
                        networkIODispatcher = testDispatcher,
                        storageIODispatcher = testDispatcher,
                        storage = storage,
                        httpClient = mockHttpClient,
                        logger = silentLogger,
                    )

                // Pre-populate cache — the failed fetch should fall back to it.
                storage.write(
                    Storage.Constants.REMOTE_CONFIG,
                    DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
                )
                storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

                val results = mutableListOf<Triple<ConfigMap?, Source, Long?>>()
                client.subscribeAndRetain(
                    key = SessionReplayPrivacyConfig,
                    deliveryMode = RemoteConfigClient.DeliveryMode.WaitForRemote(timeoutMs = 100L),
                ) { config, source, timestamp ->
                    results.add(Triple(config, source, timestamp))
                }

                testDispatcher.scheduler.advanceUntilIdle()

                assertEquals(1, results.size, "Expected one cache fallback delivery, got: $results")
                val (config, source, _) = results.single()
                assertEquals(Source.CACHE, source, "Failed fetch with cache must deliver Source.CACHE")
                assertEquals("medium", config!!["defaultMaskLevel"], "Should deliver the cached config")
            }

        @Test
        fun `WaitForRemote falls back to cache as absent-key when cached blob lacks the key`() =
            runTest {
                // Fetch fails (500) and the cached blob exists but does not contain the
                // subscribed key. iOS delivers (null, CACHE, lastFetch) here — a valid
                // "cached, key absent" answer — NOT the (null, REMOTE, null) failure
                // signal. A non-null timestamp is what distinguishes the two.
                val mockHttpClient = mockk<HttpClient>()
                every { mockHttpClient.request(any()) } returns
                    HttpClient.Response(
                        statusCode = 500,
                        body = "",
                        headers = emptyMap(),
                        statusMessage = "Internal Server Error",
                    )
                val client =
                    RemoteConfigClientImpl(
                        apiKey = "test-key",
                        serverZone = ServerZone.US,
                        coroutineScope = testScope,
                        networkIODispatcher = testDispatcher,
                        storageIODispatcher = testDispatcher,
                        storage = storage,
                        httpClient = mockHttpClient,
                        logger = silentLogger,
                    )

                // Cached blob only has sessionReplay.* — the Diagnostics key is absent.
                storage.write(
                    Storage.Constants.REMOTE_CONFIG,
                    DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
                )
                storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

                val results = mutableListOf<Triple<ConfigMap?, Source, Long?>>()
                client.subscribeAndRetain(
                    key = Diagnostics,
                    deliveryMode = RemoteConfigClient.DeliveryMode.WaitForRemote(timeoutMs = 100L),
                ) { config, source, timestamp ->
                    results.add(Triple(config, source, timestamp))
                }

                testDispatcher.scheduler.advanceUntilIdle()

                assertEquals(1, results.size, "Expected one absent-key cache delivery, got: $results")
                val (config, source, timestamp) = results.single()
                assertNull(config, "Absent key in cache must deliver null config")
                assertEquals(Source.CACHE, source, "Cached blob (key absent) must deliver Source.CACHE")
                assertEquals(1234567890L, timestamp, "Absent-key cache must carry the cache timestamp, not null")
            }

        @Test
        fun `WaitForRemote treats an empty cached blob as cache, not a miss`() =
            runTest {
                // Fetch fails (500) and the cache holds an empty but successfully-fetched
                // blob ({}). That is a valid "we fetched, there was nothing" answer:
                // deliver (null, CACHE, ts), NOT the (null, REMOTE, null) failure signal.
                val mockHttpClient = mockk<HttpClient>()
                every { mockHttpClient.request(any()) } returns
                    HttpClient.Response(
                        statusCode = 500,
                        body = "",
                        headers = emptyMap(),
                        statusMessage = "Internal Server Error",
                    )
                val client =
                    RemoteConfigClientImpl(
                        apiKey = "test-key",
                        serverZone = ServerZone.US,
                        coroutineScope = testScope,
                        networkIODispatcher = testDispatcher,
                        storageIODispatcher = testDispatcher,
                        storage = storage,
                        httpClient = mockHttpClient,
                        logger = silentLogger,
                    )

                storage.write(Storage.Constants.REMOTE_CONFIG, "{}")
                storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

                val results = mutableListOf<Triple<ConfigMap?, Source, Long?>>()
                client.subscribeAndRetain(
                    key = SessionReplayPrivacyConfig,
                    deliveryMode = RemoteConfigClient.DeliveryMode.WaitForRemote(timeoutMs = 100L),
                ) { config, source, timestamp ->
                    results.add(Triple(config, source, timestamp))
                }

                testDispatcher.scheduler.advanceUntilIdle()

                assertEquals(1, results.size, "Expected one empty-cache delivery, got: $results")
                val (config, source, timestamp) = results.single()
                assertNull(config, "Empty cached blob resolves to null config")
                assertEquals(Source.CACHE, source, "Empty cached blob must deliver Source.CACHE")
                assertEquals(1234567890L, timestamp, "Empty cache must carry the cache timestamp, not null")
            }

        @Test
        fun `successful fetch still delivers when persisting to storage fails`() =
            runTest {
                // The network/parse succeeds but storage.write throws. The valid in-memory
                // blob must NOT be discarded — the subscriber still receives the remote
                // config (mirrors iOS `try? storage.setConfig`).
                val throwingStorage = mockk<Storage>(relaxed = true)
                coEvery { throwingStorage.read(any()) } returns null
                coEvery { throwingStorage.write(Storage.Constants.REMOTE_CONFIG, any()) } throws
                    RuntimeException("disk full")

                val mockHttpClient = mockk<HttpClient>()
                every { mockHttpClient.request(any()) } returns
                    HttpClient.Response(
                        statusCode = 200,
                        body = DEFAULT_API_REMOTE_CONFIG_JSON.trimIndent(),
                        headers = emptyMap(),
                        statusMessage = "OK",
                    )
                val client =
                    RemoteConfigClientImpl(
                        apiKey = "test-key",
                        serverZone = ServerZone.US,
                        coroutineScope = testScope,
                        networkIODispatcher = testDispatcher,
                        storageIODispatcher = testDispatcher,
                        storage = throwingStorage,
                        httpClient = mockHttpClient,
                        logger = silentLogger,
                    )

                val results = mutableListOf<Triple<ConfigMap?, Source, Long?>>()
                client.subscribeAndRetain(
                    key = SessionReplayPrivacyConfig,
                    deliveryMode = RemoteConfigClient.DeliveryMode.WaitForRemote(timeoutMs = 1000L),
                ) { config, source, timestamp ->
                    results.add(Triple(config, source, timestamp))
                }

                testDispatcher.scheduler.advanceUntilIdle()

                assertEquals(1, results.size, "Expected one remote delivery despite storage failure, got: $results")
                val (config, source, timestamp) = results.single()
                assertEquals(Source.REMOTE, source, "Must deliver remote despite a storage write failure")
                assertNotNull(config, "Remote config must be delivered from memory")
                assertEquals("medium", config!!["defaultMaskLevel"], "Delivered the fetched remote config")
                assertNotNull(timestamp, "Successful fetch carries a non-null timestamp")
            }

        @Test
        fun `WaitForRemote receives null REMOTE immediately when fetch fails and cache is empty`() =
            runTest {
                // HTTP returns 500: no cache, failure path claims the gate immediately.
                // Subscriber receives null REMOTE — no wait for the timeout.
                val mockHttpClient = mockk<HttpClient>()
                every { mockHttpClient.request(any()) } returns
                    HttpClient.Response(
                        statusCode = 500,
                        body = "",
                        headers = emptyMap(),
                        statusMessage = "Internal Server Error",
                    )
                val client =
                    RemoteConfigClientImpl(
                        apiKey = "test-key",
                        serverZone = ServerZone.US,
                        coroutineScope = testScope,
                        networkIODispatcher = testDispatcher,
                        storageIODispatcher = testDispatcher,
                        storage = storage,
                        httpClient = mockHttpClient,
                        logger = silentLogger,
                    )

                val results = mutableListOf<Triple<ConfigMap?, Source, Long?>>()
                client.subscribeAndRetain(
                    key = Diagnostics,
                    deliveryMode = RemoteConfigClient.DeliveryMode.WaitForRemote(timeoutMs = 50L),
                ) { config, source, timestamp ->
                    results.add(Triple(config, source, timestamp))
                }

                testDispatcher.scheduler.advanceUntilIdle()

                assertEquals(1, results.size, "Expected one null REMOTE delivery on fetch failure, got: $results")
                assertNull(results.single().first, "Expected null config on fetch failure")
                assertEquals(Source.REMOTE, results.single().second, "Fetch failure must deliver Source.REMOTE")
            }

        @Test
        fun `WaitForRemote does not deliver cache up front before remote arrives`() =
            runTest {
                val client = createClient(emptyApiConfig = false)

                // Pre-populate cache to ensure DeliveryMode.All would have delivered it.
                storage.write(
                    Storage.Constants.REMOTE_CONFIG,
                    DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
                )
                storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "0")

                val sources = mutableListOf<Source>()
                client.subscribeAndRetain(
                    key = SessionReplayPrivacyConfig,
                    deliveryMode = RemoteConfigClient.DeliveryMode.WaitForRemote(timeoutMs = 5_000L),
                ) { _, source, _ ->
                    sources.add(source)
                }

                testDispatcher.scheduler.advanceUntilIdle()

                // WaitForRemote should NOT have delivered cache first;
                // only the remote callback should fire.
                assertEquals(listOf(Source.REMOTE), sources)
            }

        @Test
        fun `default subscribe overload preserves existing All semantics`() =
            runTest {
                val client = createClient(emptyApiConfig = false)
                val sources = mutableListOf<Source>()
                storage.write(
                    Storage.Constants.REMOTE_CONFIG,
                    DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
                )
                storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "0")

                // The pre-existing single-arg overload must still deliver cache then remote.
                client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, source, _ ->
                    sources.add(source)
                }

                testDispatcher.scheduler.advanceUntilIdle()

                // Cache delivered first, then remote.
                assertEquals(listOf(Source.CACHE, Source.REMOTE), sources)
            }

        @Test
        fun `WaitForRemote receives later refreshes after its initial delivery`() =
            runTest {
                // The delivery mode governs only the INITIAL callback; afterward a
                // WaitForRemote subscriber receives subsequent successful fetches as
                // updates, the same as All (matches iOS, AmplitudeCore-Swift#80).
                //
                // First fetch fails (500) with a cache present, so the fallback delivers
                // CACHE. A later successful refresh MUST then deliver a REMOTE update.
                var responseProvider: () -> HttpClient.Response = {
                    HttpClient.Response(
                        statusCode = 500,
                        body = "",
                        headers = emptyMap(),
                        statusMessage = "Internal Server Error",
                    )
                }
                val mockHttpClient = mockk<HttpClient>()
                every { mockHttpClient.request(any()) } answers { responseProvider() }

                val client =
                    RemoteConfigClientImpl(
                        apiKey = "test-key",
                        serverZone = ServerZone.US,
                        coroutineScope = testScope,
                        networkIODispatcher = testDispatcher,
                        storageIODispatcher = testDispatcher,
                        storage = storage,
                        httpClient = mockHttpClient,
                        logger = silentLogger,
                    )

                // Pre-populate cache so the failed fetch falls back to it.
                storage.write(
                    Storage.Constants.REMOTE_CONFIG,
                    DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
                )
                storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

                val results = mutableListOf<Pair<ConfigMap?, Source>>()
                client.subscribeAndRetain(
                    key = SessionReplayPrivacyConfig,
                    deliveryMode = RemoteConfigClient.DeliveryMode.WaitForRemote(timeoutMs = 50L),
                ) { config, source, _ ->
                    results.add(config to source)
                }

                testDispatcher.scheduler.advanceUntilIdle()

                // Failed fetch with a cache present delivers the CACHE fallback.
                assertEquals(
                    listOf(Source.CACHE),
                    results.map { it.second },
                    "Expected cache fallback as the single delivery, got: $results",
                )

                // Flip to a fresh successful payload and trigger a refresh. WaitForRemote
                // already had its initial delivery, so the refresh delivers a REMOTE update.
                responseProvider = {
                    HttpClient.Response(
                        statusCode = 200,
                        body = DEFAULT_API_REMOTE_CONFIG_JSON.trimIndent(),
                        headers = emptyMap(),
                        statusMessage = "OK",
                    )
                }
                storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "0")

                client.updateConfigs()
                testDispatcher.scheduler.advanceUntilIdle()

                assertEquals(
                    listOf(Source.CACHE, Source.REMOTE),
                    results.map { it.second },
                    "WaitForRemote should receive the refresh as a REMOTE update after its initial delivery, got: $results",
                )
                assertEquals(
                    "medium",
                    results.last().first?.get("defaultMaskLevel"),
                    "The refresh update must carry the fresh remote config",
                )
            }

        @Test
        fun `WaitForRemote unblocks immediately when key is absent from successful fetch`() =
            runTest {
                // When the response is successful but does NOT include the
                // requested key, all subscribers still get a REMOTE notification
                // with emptyMap(). WaitForRemote is unblocked immediately.
                val mockHttpClient = mockk<HttpClient>()
                every { mockHttpClient.request(any()) } returns
                    HttpClient.Response(
                        statusCode = 200,
                        // sessionReplay only — ANALYTICS_SDK/DIAGNOSTICS absent.
                        body = DEFAULT_API_REMOTE_CONFIG_JSON.trimIndent(),
                        headers = emptyMap(),
                        statusMessage = "OK",
                    )
                val client =
                    RemoteConfigClientImpl(
                        apiKey = "test-key",
                        serverZone = ServerZone.US,
                        coroutineScope = testScope,
                        networkIODispatcher = testDispatcher,
                        storageIODispatcher = testDispatcher,
                        storage = storage,
                        httpClient = mockHttpClient,
                        logger = silentLogger,
                    )

                val results = mutableListOf<Triple<ConfigMap?, Source, Long?>>()
                client.subscribeAndRetain(
                    key = AnalyticsSdk,
                    deliveryMode = RemoteConfigClient.DeliveryMode.WaitForRemote(timeoutMs = 60_000L),
                ) { config, source, timestamp ->
                    results.add(Triple(config, source, timestamp))
                }

                // Run pending tasks. NOT advancing near the 60_000ms timeout.
                testDispatcher.scheduler.runCurrent()
                testDispatcher.scheduler.advanceTimeBy(10L)
                testDispatcher.scheduler.runCurrent()

                assertEquals(
                    1,
                    results.size,
                    "Expected exactly one delivery before the timeout, got: $results",
                )
                val (config, source, _) = results.single()
                assertEquals(Source.REMOTE, source, "Absent-key delivery should report Source.REMOTE")
                assertTrue(
                    config == null,
                    "Expected empty config for absent key, got: $config",
                )
            }

        @Test
        fun `WaitForRemote unblocks immediately on empty successful fetch`() =
            runTest {
                // When the server returns 200 with {"configs": {}}, all subscribers
                // are notified with REMOTE + emptyMap(). WaitForRemote is unblocked
                // by the REMOTE delivery, not the timeout fallback.
                val client = createClient(emptyApiConfig = true) // returns {"configs":{}}
                storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "0")

                val results = mutableListOf<Triple<ConfigMap?, Source, Long?>>()
                client.subscribeAndRetain(
                    key = SessionReplayPrivacyConfig,
                    deliveryMode = RemoteConfigClient.DeliveryMode.WaitForRemote(timeoutMs = 60_000L),
                ) { config, source, timestamp ->
                    results.add(Triple(config, source, timestamp))
                }

                // Run only the currently-pending tasks and a tiny virtual-time
                // nudge — nowhere near the 60_000ms timeout.
                testDispatcher.scheduler.runCurrent()
                testDispatcher.scheduler.advanceTimeBy(10L)
                testDispatcher.scheduler.runCurrent()

                assertEquals(
                    1,
                    results.size,
                    "Expected one delivery from empty-config path, got: $results",
                )
                val (config, source, _) = results.single()
                assertEquals(Source.REMOTE, source, "Empty-config delivery should report Source.REMOTE")
                assertTrue(
                    config == null,
                    "Expected empty config, got: $config",
                )
            }

        @Test
        fun `WaitForRemote does not interfere with All subscribers on the absent key`() =
            runTest {
                // All subscribers on a key absent from a successful response receive a
                // REMOTE notification with a null config (and a valid timestamp).
                val mockHttpClient = mockk<HttpClient>()
                every { mockHttpClient.request(any()) } returns
                    HttpClient.Response(
                        statusCode = 200,
                        body = DEFAULT_API_REMOTE_CONFIG_JSON.trimIndent(),
                        headers = emptyMap(),
                        statusMessage = "OK",
                    )
                val client =
                    RemoteConfigClientImpl(
                        apiKey = "test-key",
                        serverZone = ServerZone.US,
                        coroutineScope = testScope,
                        networkIODispatcher = testDispatcher,
                        storageIODispatcher = testDispatcher,
                        storage = storage,
                        httpClient = mockHttpClient,
                        logger = silentLogger,
                    )

                val results = mutableListOf<Triple<ConfigMap?, Source, Long?>>()
                client.subscribeAndRetain(Diagnostics) { config, source, timestamp ->
                    results.add(Triple(config, source, timestamp))
                }

                testDispatcher.scheduler.advanceUntilIdle()

                // No cache on DIAGNOSTICS. REMOTE fires with empty config (key absent).
                assertEquals(1, results.size, "All subscriber on absent key should receive REMOTE, got: $results")
                val (config, source, _) = results.single()
                assertEquals(Source.REMOTE, source)
                assertTrue(config == null, "Absent key should deliver null")
            }

        @Test
        fun `All-mode serializes callback delivery to prevent concurrent invocations`() {
            // Regression: the immediate cache delivery and the remote broadcast can
            // invoke the callback from different dispatchers. This test blocks inside
            // the first callback and verifies the second waits — no concurrent calls.
            val networkExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
            val storageExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
            val networkDispatcher = networkExecutor.asCoroutineDispatcher()
            val storageDispatcher = storageExecutor.asCoroutineDispatcher()
            val realScope =
                CoroutineScope(
                    kotlinx.coroutines.SupervisorJob() +
                        kotlinx.coroutines.Dispatchers.Default,
                )
            try {
                // The remote response is gated behind a latch so its timing is fully
                // deterministic: it returns only after the test releases it, removing any
                // wall-clock race between the network call and delivery ordering.
                val releaseRemote = java.util.concurrent.CountDownLatch(1)
                val mockHttpClient = mockk<HttpClient>()
                every { mockHttpClient.request(any()) } answers {
                    releaseRemote.await(5_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    HttpClient.Response(
                        statusCode = 200,
                        body = DEFAULT_API_REMOTE_CONFIG_JSON.trimIndent(),
                        headers = emptyMap(),
                        statusMessage = "OK",
                    )
                }

                val freshStorage = InMemoryStorage()
                kotlinx.coroutines.runBlocking {
                    freshStorage.write(
                        Storage.Constants.REMOTE_CONFIG,
                        """
                        {
                            "sessionReplay": {
                                "sr_android_privacy_config": {
                                    "defaultMaskLevel": "STALE"
                                },
                                "sr_android_sampling_config": {
                                    "sample_rate": 0.0,
                                    "capture_enabled": false
                                }
                            }
                        }
                        """.trimIndent(),
                    )
                    freshStorage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1")
                }

                val client =
                    RemoteConfigClientImpl(
                        apiKey = "race-key",
                        serverZone = ServerZone.US,
                        coroutineScope = realScope,
                        networkIODispatcher = networkDispatcher,
                        storageIODispatcher = storageDispatcher,
                        storage = freshStorage,
                        httpClient = mockHttpClient,
                        logger = silentLogger,
                    )

                // Track concurrency: increment on entry, decrement on exit. Peak must
                // never exceed 1. The cache delivery holds the lock while a concurrent
                // refresh broadcast attempts the remote delivery on another thread — if
                // the lock were missing, the two callbacks would overlap and peak > 1.
                val concurrentCount = java.util.concurrent.atomic.AtomicInteger(0)
                val peakConcurrent = java.util.concurrent.atomic.AtomicInteger(0)
                val allDeliveries = java.util.Collections.synchronizedList(mutableListOf<Pair<ConfigMap?, Source>>())
                val cacheEntered = java.util.concurrent.CountDownLatch(1)
                val allDone = java.util.concurrent.CountDownLatch(2)

                client.subscribeAndRetain(
                    key = SessionReplayPrivacyConfig,
                    deliveryMode = RemoteConfigClient.DeliveryMode.All,
                ) { config, source, _ ->
                    val current = concurrentCount.incrementAndGet()
                    peakConcurrent.updateAndGet { peak -> maxOf(peak, current) }
                    if (source == Source.CACHE) {
                        // Signal the cache delivery is in-flight, then hold the lock long
                        // enough for the refresh broadcast to attempt its delivery.
                        cacheEntered.countDown()
                        Thread.sleep(300)
                    }
                    allDeliveries.add(config to source)
                    concurrentCount.decrementAndGet()
                    allDone.countDown()
                }

                // Once the cache delivery is inside the callback (holding the lock),
                // release the remote and trigger a refresh broadcast that races it.
                assertTrue(
                    cacheEntered.await(5_000L, java.util.concurrent.TimeUnit.MILLISECONDS),
                    "Expected the immediate cache delivery",
                )
                releaseRemote.countDown()
                client.updateConfigs()

                val gotBoth = allDone.await(5_000L, java.util.concurrent.TimeUnit.MILLISECONDS)

                assertTrue(
                    gotBoth,
                    "Expected two deliveries (cache + remote), got: $allDeliveries",
                )
                assertEquals(
                    1,
                    peakConcurrent.get(),
                    "Callback must never be invoked concurrently; peak was ${peakConcurrent.get()}",
                )
                // Final observed config must be the fresh remote, not the stale cache.
                val snapshot = synchronized(allDeliveries) { allDeliveries.toList() }
                val last = snapshot.last()
                assertEquals(
                    Source.REMOTE,
                    last.second,
                    "Last delivery must be the fresh remote: $snapshot",
                )
                assertEquals(
                    "medium",
                    last.first!!["defaultMaskLevel"],
                    "Last delivery must carry fresh remote data: $snapshot",
                )
            } finally {
                realScope.cancel()
                networkExecutor.shutdownNow()
                storageExecutor.shutdownNow()
            }
        }

        @Test
        fun `WaitForRemote delivers a late remote after the timeout fallback`() {
            // After the timeout fallback delivers the cache, a remote that lands later
            // IS delivered as an update (matches iOS, AmplitudeCore-Swift#80).
            // Uses real dispatchers and a gated HTTP response to exercise it end-to-end.
            val networkExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
            val storageExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
            val networkDispatcher = networkExecutor.asCoroutineDispatcher()
            val storageDispatcher = storageExecutor.asCoroutineDispatcher()
            val realScope =
                CoroutineScope(
                    kotlinx.coroutines.SupervisorJob() +
                        kotlinx.coroutines.Dispatchers.Default,
                )
            try {
                // The remote response is gated: it returns only after the test releases
                // it, which happens after the timeout fallback has already fired. This
                // removes the wall-clock race between the 30ms timeout and the response.
                val releaseRemote = java.util.concurrent.CountDownLatch(1)
                val mockHttpClient = mockk<HttpClient>()
                every { mockHttpClient.request(any()) } answers {
                    releaseRemote.await(5_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    HttpClient.Response(
                        statusCode = 200,
                        body = DEFAULT_API_REMOTE_CONFIG_JSON.trimIndent(),
                        headers = emptyMap(),
                        statusMessage = "OK",
                    )
                }

                val freshStorage = InMemoryStorage()
                // Cache contains a marker that differs from the fresh remote so
                // we can tell which delivery the subscriber observed last.
                kotlinx.coroutines.runBlocking {
                    freshStorage.write(
                        Storage.Constants.REMOTE_CONFIG,
                        """
                        {
                            "sessionReplay": {
                                "sr_android_privacy_config": {
                                    "defaultMaskLevel": "STALE"
                                },
                                "sr_android_sampling_config": {
                                    "sample_rate": 0.0,
                                    "capture_enabled": false
                                }
                            }
                        }
                        """.trimIndent(),
                    )
                    freshStorage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1")
                }

                val client =
                    RemoteConfigClientImpl(
                        apiKey = "race-key",
                        serverZone = ServerZone.US,
                        coroutineScope = realScope,
                        networkIODispatcher = networkDispatcher,
                        storageIODispatcher = storageDispatcher,
                        storage = freshStorage,
                        httpClient = mockHttpClient,
                        logger = silentLogger,
                    )

                val results = java.util.Collections.synchronizedList(mutableListOf<Pair<ConfigMap?, Source>>())
                val firstDelivery = java.util.concurrent.CountDownLatch(1)

                // The WaitForRemote subscriber's own deliveries drive the test: a CACHE
                // fallback first, then the late REMOTE once the gated fetch completes.
                val lateRemote = java.util.concurrent.CountDownLatch(1)
                client.subscribeAndRetain(
                    key = SessionReplayPrivacyConfig,
                    deliveryMode = RemoteConfigClient.DeliveryMode.WaitForRemote(timeoutMs = 30L),
                ) { config, source, _ ->
                    results.add(config to source)
                    if (source == Source.CACHE) firstDelivery.countDown()
                    if (source == Source.REMOTE) lateRemote.countDown()
                }

                // The 30ms timeout fires before the gated remote, delivering the cache fallback.
                assertTrue(
                    firstDelivery.await(5_000L, java.util.concurrent.TimeUnit.MILLISECONDS),
                    "Expected the timeout cache fallback delivery, got: $results",
                )
                // Let the gated remote complete; the late remote is now delivered as an update.
                releaseRemote.countDown()
                assertTrue(
                    lateRemote.await(5_000L, java.util.concurrent.TimeUnit.MILLISECONDS),
                    "Expected the late remote to be delivered as an update, got: $results",
                )
                val snapshot = synchronized(results) { results.toList() }
                assertEquals(
                    listOf(Source.CACHE, Source.REMOTE),
                    snapshot.map { it.second },
                    "Expected cache fallback then a late REMOTE update, got: $snapshot",
                )
                assertEquals(
                    "STALE",
                    snapshot.first().first!!["defaultMaskLevel"],
                    "First delivery is the cache fallback",
                )
                assertEquals(
                    "medium",
                    snapshot.last().first!!["defaultMaskLevel"],
                    "Second delivery carries the fresh remote config",
                )
            } finally {
                realScope.cancel()
                networkExecutor.shutdownNow()
                storageExecutor.shutdownNow()
            }
        }
    }

    @Test
    fun `subscribe with no cache delivers null REMOTE when fetch fails`() =
        runTest {
            val mockHttpClient = mockk<HttpClient>()
            every { mockHttpClient.request(any()) } returns
                HttpClient.Response(
                    statusCode = 500,
                    body = """{"error": "Internal Server Error"}""",
                    headers = emptyMap(),
                    statusMessage = "Internal Server Error",
                )
            val client =
                RemoteConfigClientImpl(
                    apiKey = "test-key",
                    serverZone = ServerZone.US,
                    coroutineScope = testScope,
                    networkIODispatcher = testDispatcher,
                    storageIODispatcher = testDispatcher,
                    storage = storage,
                    httpClient = mockHttpClient,
                    logger = silentLogger,
                )

            val results = mutableListOf<Triple<ConfigMap?, Source, Long?>>()
            // Subscribe with All mode and no pre-populated cache
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, timestamp ->
                results.add(Triple(config, source, timestamp))
            }

            testDispatcher.scheduler.advanceUntilIdle()

            // Fetch failed — All subscriber must receive exactly one null REMOTE callback
            assertEquals(1, results.size, "Expected one null REMOTE callback on fetch failure, got: $results")
            val (config, source, _) = results.single()
            assertEquals(Source.REMOTE, source, "Failed fetch must report Source.REMOTE")
            assertNull(config, "Failed fetch must deliver null config")
        }

    @Test
    fun `All subscriber receives ongoing remote updates from later refreshes`() =
        runTest {
            val client = createClient(emptyApiConfig = false)

            val remoteDeliveries = mutableListOf<ConfigMap?>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, _ ->
                if (source == Source.REMOTE) remoteDeliveries.add(config)
            }
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(1, remoteDeliveries.size, "Initial subscribe should deliver one REMOTE")

            // A later refresh (distinct fetch) must deliver again to the All subscriber.
            now += 15 * 60 * 1_000L
            client.updateConfigs()
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(2, remoteDeliveries.size, "All subscriber should receive the refresh update")
        }

    @Test
    fun `All subscriber never receives stale cache after a remote`() =
        runTest {
            val client = createClient(emptyApiConfig = false)
            // Cache present, and a refresh is interleaved with the subscribe so a remote
            // can race ahead of the cache delivery.
            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "0")

            val sources = mutableListOf<Source>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, source, _ ->
                sources.add(source)
            }
            client.updateConfigs()
            testDispatcher.scheduler.advanceUntilIdle()

            // Invariant: a CACHE delivery must never follow a REMOTE one.
            val firstRemote = sources.indexOf(Source.REMOTE)
            if (firstRemote >= 0) {
                assertFalse(
                    sources.drop(firstRemote + 1).contains(Source.CACHE),
                    "Stale CACHE delivered after REMOTE: $sources",
                )
            }
        }

    @Test
    fun `subscribe reuses a recent successful fetch without a new request`() =
        runTest {
            val requests = mutableListOf<HttpClient.Request>()
            val mockHttpClient = mockk<HttpClient>()
            every { mockHttpClient.request(any()) } answers {
                requests.add(firstArg())
                HttpClient.Response(
                    statusCode = 200,
                    body = DEFAULT_API_REMOTE_CONFIG_JSON.trimIndent(),
                    headers = emptyMap(),
                    statusMessage = "OK",
                )
            }
            val client =
                RemoteConfigClientImpl(
                    apiKey = "test-key",
                    serverZone = ServerZone.US,
                    coroutineScope = testScope,
                    networkIODispatcher = testDispatcher,
                    storageIODispatcher = testDispatcher,
                    storage = storage,
                    httpClient = mockHttpClient,
                    logger = silentLogger,
                )

            // First subscribe triggers a single fetch.
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, _, _ -> }
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(1, requests.size, "First subscribe should make one request")

            // Second subscribe within the rate-limit window reuses the fresh result —
            // no new request — and still gets a REMOTE delivery (DeliveryMode.All).
            val allSources = mutableListOf<Source>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, source, _ -> allSources.add(source) }
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(1, requests.size, "Second subscribe should reuse, not refetch")
            assertTrue(allSources.contains(Source.REMOTE), "Reuse delivers REMOTE to All, got: $allSources")

            // A WaitForRemote subscriber also reuses the fresh result with no new request.
            val waitResults = mutableListOf<Pair<ConfigMap?, Source>>()
            client.subscribeAndRetain(
                key = SessionReplayPrivacyConfig,
                deliveryMode = RemoteConfigClient.DeliveryMode.WaitForRemote(timeoutMs = 5_000L),
            ) { config, source, _ -> waitResults.add(config to source) }
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(1, requests.size, "WaitForRemote should reuse, not refetch")
            assertEquals(1, waitResults.size, "WaitForRemote delivers exactly once")
            assertEquals(Source.REMOTE, waitResults.single().second, "Reuse delivers REMOTE to WaitForRemote")
        }

    // endregion DeliveryMode

    // region Dot-Path and Key Alignment

    @Test
    fun `subscribe with top-level key returns entire subtree`() =
        runTest {
            val client = createClient(emptyApiConfig = false)
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "0")

            var receivedConfig: ConfigMap? = null
            client.subscribeAndRetain(Key.Custom("sessionReplay")) { config, _, _ ->
                receivedConfig = config
            }
            testDispatcher.scheduler.advanceUntilIdle()

            // "sessionReplay" should return the entire subtree
            val config = checkNotNull(receivedConfig) { "Subscriber should receive subtree" }

            @Suppress("UNCHECKED_CAST")
            val privacyConfig = config["sr_android_privacy_config"] as? Map<String, Any>
            assertEquals("medium", privacyConfig?.get("defaultMaskLevel"))
            @Suppress("UNCHECKED_CAST")
            val samplingConfig = config["sr_android_sampling_config"] as? Map<String, Any>
            assertEquals(true, samplingConfig?.get("capture_enabled"))
        }

    @Test
    fun `subscribe with Custom key resolves dot-path correctly`() =
        runTest {
            val client = createClient(emptyApiConfig = false)
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "0")

            var receivedConfig: ConfigMap? = null
            client.subscribeAndRetain(Key.Custom("sessionReplay.sr_android_privacy_config")) { config, _, _ ->
                receivedConfig = config
            }
            testDispatcher.scheduler.advanceUntilIdle()

            val config = checkNotNull(receivedConfig)
            assertEquals("medium", config["defaultMaskLevel"])
        }

    @Test
    fun `Custom key works with cached data`() =
        runTest {
            val client = createClient()

            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            val results = mutableListOf<Pair<ConfigMap?, Source>>()
            client.subscribeAndRetain(Key.Custom("sessionReplay.sr_android_sampling_config")) { config, source, _ ->
                results.add(config to source)
            }
            testDispatcher.scheduler.advanceUntilIdle()

            // First delivery is CACHE with specific config
            assertTrue(results.isNotEmpty())
            val cacheEntry = results.first { it.second == Source.CACHE }
            val cacheConfig = cacheEntry.first!!
            val cacheSource = cacheEntry.second
            assertEquals(Source.CACHE, cacheSource)
            assertEquals(1.0, cacheConfig["sample_rate"])
            assertEquals(true, cacheConfig["capture_enabled"])
        }

    @Test
    fun `old pre-flattened cache format is discarded and storage is cleared`() =
        runTest {
            val client = createClient(useVerifiableLogger = true)

            // Old format: keys are "topLevel.nested" (flat)
            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                """
                {
                    "sessionReplay.sr_android_privacy_config": {
                        "defaultMaskLevel": "medium"
                    },
                    "sessionReplay.sr_android_sampling_config": {
                        "sample_rate": 1.0,
                        "capture_enabled": true
                    }
                }
                """.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            val results = mutableListOf<Pair<ConfigMap?, Source>>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, _ ->
                results.add(config to source)
            }
            testDispatcher.scheduler.advanceUntilIdle()

            // Old-format blob must not produce a CACHE delivery
            assertFalse(results.any { it.second == Source.CACHE }, "Old-format stale blob must not produce a CACHE delivery")
            // After clear + empty-config fetch, storage must have no dotted top-level keys
            val storedJson = storage.read(Storage.Constants.REMOTE_CONFIG)
            if (!storedJson.isNullOrBlank()) {
                val storedKeys = org.json.JSONObject(storedJson).keys().asSequence().toList()
                assertFalse(storedKeys.any { "." in it }, "Old dotted keys must be gone from storage")
            }
            verify { logger.debug(match<String> { it.contains("old pre-flattened cache format") }) }
        }

    @Test
    fun `dot-path to non-existent path returns null`() =
        runTest {
            val client = createClient()

            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            var receivedConfig: ConfigMap? = null
            client.subscribeAndRetain(Key.Custom("nonExistent.path")) { config, _, _ ->
                receivedConfig = config
            }
            testDispatcher.scheduler.advanceUntilIdle()

            // Should receive null (dot-path does not resolve)
            assertNull(receivedConfig)
        }

    @Test
    fun `dot-path leaf preserves explicit null entries with a JSON null sentinel`() =
        runTest {
            val client = createClient()
            val results = mutableListOf<Pair<ConfigMap?, Source>>()

            // Leaf contains a JSON null (becomes Java null via toMapObj). The delivered
            // ConfigMap uses a sentinel so presence is preserved without a Kotlin null value.
            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                """
                {
                    "sessionReplay": {
                        "sr_android_privacy_config": {
                            "defaultMaskLevel": "medium",
                            "optionalField": null
                        }
                    }
                }
                """.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, _ ->
                results.add(config to source)
            }
            testDispatcher.scheduler.advanceUntilIdle()

            val cache = results.first { it.second == Source.CACHE }.first
            assertEquals("medium", cache!!["defaultMaskLevel"])
            assertTrue(cache.containsKey("optionalField"), "Explicit null must remain distinct from an absent key")
            assertTrue(cache["optionalField"] === JSONObject.NULL)
            assertFalse(cache.values.any { it == null }, "Delivered config must contain no null values")
        }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "{}",
            "{\"sr_privacy_config\":null}",
            "{\"sr_privacy_config\":{\"futureField\":null,\"rules\":[null,{\"optional\":null}]}}",
        ],
    )
    fun `remote delivery and file cache retain absent explicit null and nested null policies`(sectionJson: String) =
        runTest {
            fun client(response: HttpClient.Response): RemoteConfigClientImpl {
                val httpClient = mockk<HttpClient>()
                every { httpClient.request(any()) } returns response
                return RemoteConfigClientImpl(
                    apiKey = "test-key",
                    serverZone = ServerZone.US,
                    coroutineScope = testScope,
                    networkIODispatcher = testDispatcher,
                    storageIODispatcher = testDispatcher,
                    remoteConfigStorage = FileRemoteConfigStorage(temporaryDirectory, "test-key", "standalone", silentLogger),
                    httpClient = httpClient,
                    logger = silentLogger,
                )
            }

            fun assertPolicy(config: ConfigMap?) {
                val section = JSONObject(sectionJson)
                val delivered = requireNotNull(config)
                assertEquals(section.has("sr_privacy_config"), delivered.containsKey("sr_privacy_config"))
                if (!section.has("sr_privacy_config")) return
                if (section.isNull("sr_privacy_config")) {
                    assertTrue(delivered["sr_privacy_config"] === JSONObject.NULL)
                } else {
                    val policy = delivered["sr_privacy_config"] as Map<*, *>
                    assertTrue(policy.containsKey("futureField"))
                    assertNull(policy["futureField"])
                    val rules = policy["rules"] as List<*>
                    assertNull(rules.first())
                    val nestedRule = rules[1] as Map<*, *>
                    assertTrue(nestedRule.containsKey("optional"))
                    assertNull(nestedRule["optional"])
                }
            }

            val remote = mutableListOf<Pair<ConfigMap?, Source>>()
            client(HttpClient.Response(200, """{"configs":{"sessionReplay":$sectionJson}}"""))
                .subscribeAndRetain(Key.Custom("sessionReplay")) { config, source, _ -> remote.add(config to source) }
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(listOf(Source.REMOTE), remote.map { it.second })
            assertPolicy(remote.single().first)

            // Construct a fresh client/storage instance and fail its fetch: only the actual disk cache can answer.
            val cached = mutableListOf<Pair<ConfigMap?, Source>>()
            client(HttpClient.Response(500, null, isTransportError = true))
                .subscribeAndRetain(Key.Custom("sessionReplay")) { config, source, _ -> cached.add(config to source) }
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(listOf(Source.CACHE), cached.map { it.second })
            assertPolicy(cached.single().first)
        }

    @Test
    fun `Key sealed class instances have correct values`() {
        assertEquals("analyticsSDK.androidSDK", Key.AnalyticsSdk.value)
        assertEquals("diagnostics.androidSDK", Key.Diagnostics.value)
        assertEquals("sessionReplay.sr_android_privacy_config", Key.SessionReplayPrivacyConfig.value)
        assertEquals("sessionReplay.sr_android_sampling_config", Key.SessionReplaySamplingConfig.value)
        assertEquals("experiment.androidSDK", Key.Custom("experiment.androidSDK").value)
    }

    // endregion Dot-Path and Key Alignment

    // region Migration and Dynamic Fetch Keys

    @Test
    fun `old-format cache ignored and no cache delivery when offline with WaitForRemote`() =
        runTest {
            // Simulates an upgrade scenario: old cache has flat dotted keys,
            // fetch fails (offline). The stale blob is ignored on read so no stale
            // CACHE delivery occurs; WaitForRemote times out with null fallback.
            val mockHttpClient = mockk<HttpClient>()
            every { mockHttpClient.request(any()) } returns
                HttpClient.Response(
                    statusCode = 500,
                    body = "",
                    headers = emptyMap(),
                    statusMessage = "Internal Server Error",
                )
            val client =
                RemoteConfigClientImpl(
                    apiKey = "test-key",
                    serverZone = ServerZone.US,
                    coroutineScope = testScope,
                    networkIODispatcher = testDispatcher,
                    storageIODispatcher = testDispatcher,
                    storage = storage,
                    httpClient = mockHttpClient,
                    logger = silentLogger,
                )

            // Old flat format
            storage.write(
                Storage.Constants.REMOTE_CONFIG,
                """
                {
                    "sessionReplay.sr_android_privacy_config": {
                        "defaultMaskLevel": "strict"
                    },
                    "sessionReplay.sr_android_sampling_config": {
                        "sample_rate": 0.5,
                        "capture_enabled": true
                    },
                    "diagnostics.androidSDK": {
                        "enabled": true
                    }
                }
                """.trimIndent(),
            )
            storage.write(Storage.Constants.REMOTE_CONFIG_TIMESTAMP, "1234567890")

            val privacyResults = mutableListOf<Triple<ConfigMap?, Source, Long?>>()
            val diagnosticsResults = mutableListOf<Triple<ConfigMap?, Source, Long?>>()

            client.subscribeAndRetain(
                key = SessionReplayPrivacyConfig,
                deliveryMode = RemoteConfigClient.DeliveryMode.WaitForRemote(timeoutMs = 100L),
            ) { config, source, timestamp ->
                privacyResults.add(Triple(config, source, timestamp))
            }

            client.subscribeAndRetain(
                key = Diagnostics,
                deliveryMode = RemoteConfigClient.DeliveryMode.All,
            ) { config, source, timestamp ->
                diagnosticsResults.add(Triple(config, source, timestamp))
            }

            testDispatcher.scheduler.advanceUntilIdle()

            // Privacy: WaitForRemote — fetch failure delivers null REMOTE (no stale CACHE)
            assertFalse(
                privacyResults.any { it.second == Source.CACHE },
                "Old-format stale blob must not produce a CACHE delivery for WaitForRemote",
            )
            assertTrue(
                privacyResults.all { it.first == null && it.second == Source.REMOTE },
                "All deliveries on fetch failure must be null REMOTE, got: $privacyResults",
            )

            // Diagnostics: All mode — old-format blob discarded (no CACHE), null REMOTE from failure
            assertFalse(
                diagnosticsResults.any { it.second == Source.CACHE },
                "All subscriber must not receive stale old-format blob as CACHE",
            )
            assertTrue(
                diagnosticsResults.any { it.second == Source.REMOTE },
                "All subscriber should receive null REMOTE callback on fetch failure",
            )

            // On fetch failure storage is not re-written, and the read path no longer
            // clears the stale blob (that would race with a concurrent fetch write).
            // The old-format blob therefore remains on disk but is always ignored on
            // read — verified above by the absence of any CACHE delivery.
            val storedJson = storage.read(Storage.Constants.REMOTE_CONFIG)
            assertFalse(storedJson.isNullOrBlank(), "Stale blob is left untouched on fetch failure")
            assertTrue(
                org.json.JSONObject(storedJson).keys().asSequence().any { "." in it },
                "Stale dotted blob remains on disk, harmlessly ignored on read",
            )
        }

    // endregion Migration and Config Group

    private class FakeRemoteConfigStorage(
        var cached: CachedRemoteConfig? = null,
    ) : RemoteConfigStorage {
        var reads = 0
        val writes = mutableListOf<CachedRemoteConfig>()

        override fun read(): CachedRemoteConfig? {
            reads += 1
            return cached
        }

        override suspend fun write(value: CachedRemoteConfig) {
            writes.add(value)
            cached = value
        }
    }

    private fun createClient(remoteConfigStorage: RemoteConfigStorage): RemoteConfigClientImpl {
        val mockHttpClient = mockk<HttpClient>()
        every { mockHttpClient.request(any()) } returns
            HttpClient.Response(
                statusCode = 200,
                body = DEFAULT_API_REMOTE_CONFIG_JSON.trimIndent(),
                headers = emptyMap(),
                statusMessage = "OK",
            )
        return RemoteConfigClientImpl(
            apiKey = "test-key",
            serverZone = ServerZone.US,
            coroutineScope = testScope,
            networkIODispatcher = testDispatcher,
            storageIODispatcher = testDispatcher,
            remoteConfigStorage = remoteConfigStorage,
            httpClient = mockHttpClient,
            logger = silentLogger,
        )
    }

    @Test
    fun `preloaded cache is delivered to later subscribers without another read`() =
        runTest {
            val fakeStorage =
                FakeRemoteConfigStorage(
                    CachedRemoteConfig(DEFAULT_STORED_REMOTE_CONFIG_JSON.trimIndent(), 1234567890L),
                )
            val client = createClient(fakeStorage)
            val first = mutableListOf<Source>()
            val second = mutableListOf<Source>()

            client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, source, _ -> first.add(source) }
            testDispatcher.scheduler.advanceUntilIdle()
            client.subscribeAndRetain(SessionReplaySamplingConfig) { _, source, _ -> second.add(source) }
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(Source.CACHE, first.first())
            assertEquals(Source.CACHE, second.first())
            assertEquals(1, fakeStorage.reads)
        }

    @Test
    fun `fetch persists through remote config storage and refreshes the in-memory cache`() =
        runTest {
            val fakeStorage = FakeRemoteConfigStorage()
            val client = createClient(fakeStorage)

            client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, _, _ -> }
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(1, fakeStorage.writes.size)
            assertTrue(fakeStorage.writes.single().timestamp > 0L)

            // A later subscriber gets the fetched config as cache, not the empty preload.
            val later = mutableListOf<Pair<ConfigMap?, Source>>()
            client.subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, _ -> later.add(config to source) }
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(Source.CACHE, later.first().second)
            assertNotNull(later.first().first)
        }

    companion object {
        private const val DEFAULT_API_REMOTE_CONFIG_JSON =
            """
            {  
                "configs": {  
                    "sessionReplay": {  
                        "sr_android_privacy_config": {  
                            "maskSelector": [],  
                            "blockSelector": [],  
                            "unmaskSelector": [],  
                            "defaultMaskLevel": "medium"  
                        },  
                        "sr_android_sampling_config": {  
                            "sample_rate": 1.00,  
                            "capture_enabled": true  
                        }  
                    }
                }  
            }
            """
        private const val DEFAULT_STORED_REMOTE_CONFIG_JSON =
            """
            {
                "sessionReplay": {
                    "sr_android_privacy_config": {
                        "defaultMaskLevel": "medium"
                    },
                    "sr_android_sampling_config": {
                        "sample_rate": 1.0,
                        "capture_enabled": true
                    }
                }
            }
            """
    }

    // region Retry / Backoff

    private fun response(
        statusCode: Int,
        body: String = "",
    ) = HttpClient.Response(
        statusCode = statusCode,
        body = body,
        headers = emptyMap(),
        statusMessage = "status $statusCode",
    )

    private fun successResponse() = response(200, DEFAULT_API_REMOTE_CONFIG_JSON.trimIndent())

    private fun createRetryClient(
        httpClient: HttpClient,
        scope: CoroutineScope = testScope,
        time: Time = Time(),
    ) = RemoteConfigClientImpl(
        apiKey = "test-key",
        serverZone = ServerZone.US,
        coroutineScope = scope,
        networkIODispatcher = testDispatcher,
        storageIODispatcher = testDispatcher,
        remoteConfigStorage = StorageBackedRemoteConfigStorage(storage),
        httpClient = httpClient,
        logger = silentLogger,
        time = time,
    )

    private fun httpClientReturning(vararg responses: HttpClient.Response): HttpClient {
        val http = mockk<HttpClient>()
        every { http.request(any()) } returnsMany responses.toList()
        return http
    }

    /** Subscribes and drains virtual time; returns what the subscriber received. */
    private fun RemoteConfigClient.collectDeliveries(): List<Triple<ConfigMap?, Source, Long?>> {
        val results = mutableListOf<Triple<ConfigMap?, Source, Long?>>()
        subscribeAndRetain(SessionReplayPrivacyConfig) { config, source, timestamp ->
            results.add(Triple(config, source, timestamp))
        }
        testDispatcher.scheduler.advanceUntilIdle()
        return results
    }

    @Test
    fun `5xx then 200 succeeds after one retry`() {
        val http = httpClientReturning(response(503), successResponse())
        val results = createRetryClient(http).collectDeliveries()

        verify(exactly = 2) { http.request(any()) }
        val (config, source, timestamp) = results.single()
        assertEquals(Source.REMOTE, source)
        assertNotNull(timestamp)
        assertEquals("medium", config!!["defaultMaskLevel"])
    }

    @Test
    fun `429 is retried`() {
        val http = httpClientReturning(response(429), successResponse())
        val results = createRetryClient(http).collectDeliveries()

        verify(exactly = 2) { http.request(any()) }
        assertNotNull(results.single().third)
    }

    @Test
    fun `non-retryable client errors are not retried`() {
        listOf(401, 403, 404).forEach { status ->
            val http = httpClientReturning(response(status), successResponse())
            val results = createRetryClient(http).collectDeliveries()

            verify(exactly = 1) { http.request(any()) }
            val (config, source, timestamp) = results.single()
            assertNull(config, "status $status")
            assertEquals(Source.REMOTE, source, "status $status")
            assertNull(timestamp, "status $status")
        }
    }

    @Test
    fun `gives up after MAX_RETRIES retries and delivers failure`() {
        val http = httpClientReturning(response(500))
        val results = createRetryClient(http).collectDeliveries()

        verify(exactly = 1 + RemoteConfigClientImpl.MAX_RETRIES) { http.request(any()) }
        val (config, source, timestamp) = results.single()
        assertNull(config)
        assertEquals(Source.REMOTE, source)
        assertNull(timestamp)
    }

    @Test
    fun `transport exception is not retried`() {
        val http = mockk<HttpClient>()
        every { http.request(any()) } throws java.io.IOException("boom")
        val results = createRetryClient(http).collectDeliveries()

        verify(exactly = 1) { http.request(any()) }
        assertNull(results.single().third)
    }

    @Test
    fun `transport failure responses are not retried`() {
        listOf(500, 408).forEach { status ->
            val transportFailure =
                HttpClient.Response(status, null, emptyMap(), "Request failed", isTransportError = true)
            val http = httpClientReturning(transportFailure, successResponse())
            val results = createRetryClient(http).collectDeliveries()

            verify(exactly = 1) { http.request(any()) }
            assertNull(results.single().third, "status $status")
        }
    }

    @Test
    fun `200 without configs is retried`() {
        val http = httpClientReturning(response(200, """{"other": 1}"""), successResponse())
        val results = createRetryClient(http).collectDeliveries()

        verify(exactly = 2) { http.request(any()) }
        assertNotNull(results.single().third)
    }

    @Test
    fun `retries stop when the scope is cancelled during backoff`() {
        val http = httpClientReturning(response(500))
        val scope = CoroutineScope(testDispatcher)
        val client = createRetryClient(http, scope)
        client.subscribeAndRetain(SessionReplayPrivacyConfig) { _, _, _ -> }

        // First attempt runs, then the client is waiting out its first backoff.
        testDispatcher.scheduler.runCurrent()
        verify(exactly = 1) { http.request(any()) }
        scope.cancel()
        testDispatcher.scheduler.advanceUntilIdle()

        verify(exactly = 1) { http.request(any()) }
    }

    // endregion Retry / Backoff
}
