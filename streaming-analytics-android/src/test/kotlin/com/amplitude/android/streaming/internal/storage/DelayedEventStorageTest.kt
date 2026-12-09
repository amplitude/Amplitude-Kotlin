package com.amplitude.android.streaming.internal.storage

import android.content.Context
import com.amplitude.android.Configuration
import com.amplitude.android.streaming.internal.DelayedEvent
import com.amplitude.common.Logger
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.io.File
import java.util.UUID
import kotlin.io.path.createTempDirectory

@OptIn(ExperimentalCoroutinesApi::class)
class DelayedEventStorageTest {
    private lateinit var amplitudeDir: File
    private lateinit var context: Context

    @BeforeEach
    fun setup() {
        amplitudeDir = createTempDirectory("amplitude").toFile()
        context =
            mockk {
                every { getDir("amplitude", Context.MODE_PRIVATE) } returns amplitudeDir
                every { packageName } returns "com.example.app"
            }
    }

    @AfterEach
    fun tearDown() {
        amplitudeDir.deleteRecursively()
    }

    @Nested
    inner class WriteAndRead {
        @Test
        fun `should create the queue directory and round trip a request`() =
            runTest {
                val instanceName = uniqueInstance()
                val storage = storage(instanceName)
                val request = request("view-1")

                storage.write("0000000000000000001-abc", request)

                assertTrue(queueDir(instanceName).isDirectory)
                assertEquals(request, storage.read("0000000000000000001-abc"))
            }

        @Test
        fun `should persist when the queue directory already exists`() =
            runTest {
                val instanceName = uniqueInstance()
                queueDir(instanceName).mkdirs()
                val storage = storage(instanceName)
                val request = request("view-1")

                storage.write("key-1", request)

                assertEquals(request, storage.read("key-1"))
            }

        @Test
        fun `should replace an existing file for the same key`() =
            runTest {
                val storage = storage()
                storage.write("key-1", request("view-1", timeoutMillis = 1_000L))
                storage.write("key-1", request("view-1", timeoutMillis = 9_000L))

                assertEquals(9_000L, storage.read("key-1")?.timeoutMillis)
                assertEquals(listOf("key-1"), storage.keys())
            }

        @Test
        fun `should ignore leftover tmp files after a successful write`() =
            runTest {
                val instanceName = uniqueInstance()
                val storage = storage(instanceName)
                storage.write("key-1", request())

                File(queueDir(instanceName), "key-1-leftover.tmp").writeText("{not-json")

                assertEquals(listOf("key-1"), storage.keys())
                assertEquals(request(), storage.read("key-1"))
            }

        @Test
        fun `should remove leftover tmp files on the next write`() =
            runTest {
                val instanceName = uniqueInstance()
                val storage = storage(instanceName)
                storage.write("key-1", request())
                val leftover = File(queueDir(instanceName), "key-1-leftover.tmp")
                leftover.writeText("{not-json")

                storage.write("key-2", request("view-2"))

                assertTrue(!leftover.exists())
                assertEquals(listOf("key-1", "key-2"), storage.keys().sorted())
            }

        @Test
        fun `should ignore unknown json keys when reading`() =
            runTest {
                val instanceName = uniqueInstance()
                val storage = storage(instanceName)
                val stored = request("view-1")
                storage.write("key-1", stored)

                val file = File(queueDir(instanceName), "key-1.json")
                val parsed = delayedEventsStorageJson.parseToJsonElement(file.readText()).jsonObject
                file.writeText(
                    JsonObject(
                        parsed.toMutableMap().apply {
                            put("schemaVersion", JsonPrimitive(2))
                        },
                    ).toString(),
                )

                assertEquals(stored, storage.read("key-1"))
            }

        @Test
        fun `should distinguish a missing file from a read failure`() =
            runTest {
                val logger = mockk<Logger>(relaxed = true)
                val storage = storage(logger = logger)

                assertNull(storage.read("missing"))
            }

        @Test
        fun `should return null and log only the exception class when the file is not valid json`() =
            runTest {
                val instanceName = uniqueInstance()
                val logger = mockk<Logger>(relaxed = true)
                val storage = storage(instanceName, logger)
                storage.write("key-1", request())
                File(queueDir(instanceName), "key-1.json").writeText("""{"id":"synthetic-event-id","events":[""")

                assertNull(storage.read("key-1"))
                verify(exactly = 1) {
                    logger.error("Failed to read delayed-events queue entry key-1 (corrupt): kotlinx.serialization.json.internal.JsonDecodingException")
                }
            }

        @Test
        fun `should report retryable writes and lookups when the queue directory cannot be accessed`() =
            runTest {
                val instanceName = uniqueInstance()
                val logger = mockk<Logger>(relaxed = true)
                val parent = File(amplitudeDir, "com.example.app/$instanceName/analytics")
                parent.mkdirs()
                File(parent, "streaming-delayed-events").writeText("not-a-directory")
                val storage = storage(instanceName, logger)

                assertTrue(runCatching { storage.write("key-1", request()) }.exceptionOrNull() is QueueUnavailableException)
                assertTrue(runCatching { storage.findKey("key-1") }.exceptionOrNull() is QueueUnavailableException)

                assertTrue(runCatching { storage.keys() }.exceptionOrNull() is QueueUnavailableException)
                verify {
                    logger.error(match { it.contains("Failed to persist delayed-events queue entry key-1") })
                }
            }
    }

    @Nested
    inner class DiskBound {
        @Test
        fun `should drop the oldest entries when a write would exceed the disk bound`() =
            runTest {
                val instanceName = uniqueInstance()
                val logger = mockk<Logger>(relaxed = true)
                val measuring = storage(instanceName, logger)
                measuring.write("0000000000000000001-aaa", request("view-1"))
                val size =
                    File(queueDir(instanceName), "0000000000000000001-aaa.json").length()
                val storage = storage(instanceName, logger, maxStorageBytes = size * 2 + 32)

                storage.write("0000000000000000002-bbb", request("view-2"))
                storage.write("0000000000000000003-ccc", request("view-3"))

                assertEquals(
                    listOf("0000000000000000002-bbb", "0000000000000000003-ccc"),
                    storage.keys().sorted(),
                )
                verify {
                    logger.error(
                        match {
                            it.contains("Dropping delayed-events queue entry 0000000000000000001-aaa") &&
                                it.contains("disk bound")
                        },
                    )
                }
            }

        @Test
        fun `should skip a write whose payload is larger than the disk bound`() =
            runTest {
                val instanceName = uniqueInstance()
                val logger = mockk<Logger>(relaxed = true)
                val storage = storage(instanceName, logger)
                storage.write("key-1", request("view-1"))
                val bounded = storage(instanceName, logger, maxStorageBytes = 10)

                assertEquals(false, bounded.write("key-2", request("view-2")))

                assertEquals(listOf("key-1"), bounded.keys())
                verify {
                    logger.error(
                        match {
                            it.contains("Dropping delayed-events queue entry key-2") &&
                                it.contains("payload is")
                        },
                    )
                }
            }

        @Test
        fun `should replace an existing entry without dropping others under the bound`() =
            runTest {
                val instanceName = uniqueInstance()
                val measuring = storage(instanceName)
                measuring.write("0000000000000000001-aaa", request("view-1"))
                val size =
                    File(queueDir(instanceName), "0000000000000000001-aaa.json").length()
                val storage = storage(instanceName, maxStorageBytes = size * 2 + 32)
                storage.write("0000000000000000002-bbb", request("view-2", timeoutMillis = 1_000L))

                storage.write("0000000000000000002-bbb", request("view-2", timeoutMillis = 9_000L))

                assertEquals(
                    listOf("0000000000000000001-aaa", "0000000000000000002-bbb"),
                    storage.keys().sorted(),
                )
                assertEquals(9_000L, storage.read("0000000000000000002-bbb")?.timeoutMillis)
            }

        @Test
        fun `should persist concurrent writes that would evict the same oldest entry`() =
            runTest {
                val instanceName = uniqueInstance()
                val measuring = storage(instanceName)
                measuring.write("0000000000000000001-aaa", request("view-1"))
                val size =
                    File(queueDir(instanceName), "0000000000000000001-aaa.json").length()
                measuring.write("0000000000000000002-bbb", request("view-2"))
                val storage =
                    storage(
                        instanceName,
                        ioDispatcher = Dispatchers.IO,
                        maxStorageBytes = size * 2 + 32,
                    )

                coroutineScope {
                    launch { storage.write("0000000000000000003-ccc", request("view-3")) }
                    launch { storage.write("0000000000000000004-ddd", request("view-4")) }
                }

                assertEquals(
                    listOf("0000000000000000003-ccc", "0000000000000000004-ddd"),
                    storage.keys().sorted(),
                )
            }
    }

    @Nested
    inner class Keys {
        @Test
        fun `should return no keys when the directory is empty`() =
            runTest {
                val storage = storage()
                assertEquals(emptyList<String>(), storage.keys())
            }

        @Test
        fun `should return every stored key`() =
            runTest {
                val storage = storage()
                storage.write("0000000000000000002-bbb", request("view-2"))
                storage.write("0000000000000000001-aaa", request("view-1"))
                storage.write("0000000000000000003-ccc", request("view-3"))

                assertEquals(
                    listOf(
                        "0000000000000000001-aaa",
                        "0000000000000000002-bbb",
                        "0000000000000000003-ccc",
                    ),
                    storage.keys().sorted(),
                )
            }

        @Test
        fun `should isolate files by instance name`() =
            runTest {
                val first = uniqueInstance()
                val second = uniqueInstance()
                storage(first).write("key-1", request("view-1"))
                storage(second).write("key-2", request("view-2"))

                assertEquals(listOf("key-1"), storage(first).keys())
                assertEquals(listOf("key-2"), storage(second).keys())
            }
    }

    @Nested
    inner class FindKey {
        @Test
        fun `should return null when no filename matches the hashed id`() =
            runTest {
                val storage = storage()
                storage.write("0000000000000000001-aaa", request())
                assertNull(storage.findKey("bbb"))
            }

        @Test
        fun `should keep the oldest duplicate and delete the rest`() =
            runTest {
                val storage = storage()
                storage.write("0000000000000000001-deadbeef", request("view-1", timeoutMillis = 1_000L))
                storage.write("0000000000000000003-deadbeef", request("view-1", timeoutMillis = 3_000L))
                storage.write("0000000000000000002-deadbeef", request("view-1", timeoutMillis = 2_000L))
                storage.write("0000000000000000004-other", request("view-2"))

                assertEquals("0000000000000000001-deadbeef", storage.findKey("deadbeef"))
                assertEquals(
                    setOf("0000000000000000001-deadbeef", "0000000000000000004-other"),
                    storage.keys().toSet(),
                )
                assertEquals(1_000L, storage.read("0000000000000000001-deadbeef")?.timeoutMillis)
            }
    }

    @Nested
    inner class Delete {
        @Test
        fun `should report a failed deletion without throwing`() =
            runTest {
                val instanceName = uniqueInstance()
                val storage = storage(instanceName)
                val blocked = File(queueDir(instanceName), "blocked.json")
                blocked.mkdirs()
                File(blocked, "child").writeText("cannot delete a nonempty directory")

                assertEquals(false, storage.delete("blocked"))
                assertTrue(blocked.exists())
            }

        @Test
        fun `should remove a stored request`() =
            runTest {
                val storage = storage()
                storage.write("key-1", request())
                assertEquals(true, storage.delete("key-1"))

                assertEquals(emptyList<String>(), storage.keys())
                assertNull(storage.read("key-1"))
            }

        @Test
        fun `should no-op when the key does not exist`() =
            runTest {
                val storage = storage()
                assertEquals(true, storage.delete("missing"))
                assertEquals(emptyList<String>(), storage.keys())
            }
    }

    private fun TestScope.storage(
        instanceName: String = uniqueInstance(),
        logger: Logger = mockk(relaxed = true),
        maxStorageBytes: Long = 25L * 1024 * 1024,
        ioDispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ): DelayedEventStorage =
        DelayedEventStorage(
            fileExists = { java.nio.file.Files.exists(it.toPath()) },
            context = context,
            configuration =
                Configuration(
                    apiKey = "test-api-key",
                    context = context,
                    instanceName = instanceName,
                ),
            logger = logger,
            ioDispatcher = ioDispatcher,
            maxStorageBytes = maxStorageBytes,
        )

    private fun uniqueInstance(): String = UUID.randomUUID().toString()

    private fun queueDir(instanceName: String): File =
        File(
            amplitudeDir,
            "com.example.app/$instanceName/analytics/streaming-delayed-events",
        )

    private fun request(
        id: String = "view-1",
        timeoutMillis: Long = 5_000L,
    ): DelayedEventsRequestEntity =
        DelayedEventsRequestEntity(
            id = id,
            timeoutMillis = timeoutMillis,
            events =
                listOf(
                    DelayedEvent(
                        eventType = "video_stopped",
                        kind = DelayedEvent.Kind.DELAYED,
                        timestamp = 1L,
                        eventProperties = mutableMapOf("video_id" to "v-100"),
                    ).toEntity(),
                ),
        )
}
