package com.amplitude.android.streaming.internal.storage

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.amplitude.android.Configuration
import com.amplitude.android.streaming.internal.StreamingDiGraph
import com.amplitude.android.streaming.internal.util.DiGraph.Companion.weak
import com.amplitude.android.streaming.internal.util.lazySuspend
import com.amplitude.common.Logger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

private const val STORAGE_DIR_NAME = "amplitude"
private const val DELAYED_EVENTS_PATH = "analytics/streaming-delayed-events"

internal val StreamingDiGraph.delayedEventStorage: DelayedEventStorage by weak {
    DelayedEventStorage(
        context = context,
        configuration = configuration,
        logger = logger,
        ioDispatcher = ioDispatcher,
        maxStorageBytes = maxStorageBytes,
    )
}

/**
 * Persists delayed-events request payloads as JSON files until they can be uploaded.
 *
 * Filesystem and parse failures are logged and contained so they do not reach the host app.
 * The queue directory is capped at [maxStorageBytes]; oldest entries are dropped to stay under it.
 */
internal class DelayedEventStorage(
    private val context: Context,
    private val configuration: Configuration,
    private val logger: Logger,
    private val ioDispatcher: CoroutineDispatcher,
    private val maxStorageBytes: Long,
    private val fileExists: (File) -> Boolean = ::queueFileExists,
) {
    private val mutex = Mutex()
    private val directory =
        lazySuspend {
            withContext(ioDispatcher) {
                File(
                    context.getDir(STORAGE_DIR_NAME, Context.MODE_PRIVATE),
                    "${context.packageName}/${configuration.instanceName}/$DELAYED_EVENTS_PATH",
                )
            }
        }

    /** False means an oversized payload was dropped; retryable I/O failures throw [QueueUnavailableException]. */
    suspend fun write(
        key: String,
        request: DelayedEventsRequestEntity,
    ): Boolean =
        runStorage("Failed to persist delayed-events queue entry $key") {
            val directory = directory()
            // mkdirs() also returns false when a concurrent write already created the directory.
            if (!directory.mkdirs() && !directory.isDirectory) {
                error("Failed to create delayed-events queue directory")
            }
            removeStaleTemporaryFiles(directory)
            val destination = File(directory, "$key.json")
            val temporary = File(directory, "$key-${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(temporary).use { output ->
                    val byteArray =
                        delayedEventsStorageJson.encodeToString(request).toByteArray(Charsets.UTF_8)
                    output.write(byteArray)
                    output.fd.sync()
                }
                val incomingBytes = temporary.length()
                if (incomingBytes > maxStorageBytes) {
                    logger.error(
                        "Dropping delayed-events queue entry ${destination.nameWithoutExtension}: " +
                            "payload is $incomingBytes bytes, bound is $maxStorageBytes",
                    )
                    return@runStorage false
                }
                // Commit before eviction so a failed rename cannot drop existing queue files.
                if (!temporary.renameTo(destination)) {
                    error("Failed to commit delayed-events queue entry")
                }
                makeRoom(directory, destination)
                true
            } finally {
                temporary.delete()
            }
        }

    /** Null means absent or corrupt; temporary I/O failures throw [QueueUnavailableException]. */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun read(key: String): DelayedEventsRequestEntity? = withContext(ioDispatcher) {
        mutex.withLock {
            val file = File(directory(), "$key.json")
            try {
                file.inputStream().use { stream ->
                    delayedEventsStorageJson.decodeFromStream<DelayedEventsRequestEntity>(stream)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: FileNotFoundException) {
                if (runCatching { !fileExists(file) }.getOrDefault(false)) null else throw QueueUnavailableException()
            } catch (error: SerializationException) {
                logger.error("Failed to read delayed-events queue entry $key (corrupt): ${error::class.java.name}")
                null
            } catch (error: Exception) {
                logger.error("Failed to read delayed-events queue entry $key: ${error.message}")
                throw QueueUnavailableException()
            }
        }
    }

    suspend fun findKey(idKey: String): String? =
        runStorage("Failed to look up delayed-events queue entry $idKey") {
            val matches =
                jsonFiles().filter { file ->
                    file.name.endsWith("-$idKey.json")
                }
            val oldest = matches.minByOrNull { it.name } ?: return@runStorage null
            for (extra in matches) {
                if (extra == oldest) continue
                if (!extra.delete()) {
                    logger.error(
                        "Failed to remove duplicate delayed-events queue entry ${extra.name}",
                    )
                }
            }
            oldest.nameWithoutExtension
        }

    suspend fun keys(): List<String> =
        runStorage("Failed to list delayed-events queue entries") {
            jsonFiles().map { it.nameWithoutExtension }
        }

    suspend fun delete(key: String): Boolean =
        runCatchingStorage("Failed to remove delayed-events queue entry $key") {
            val file = File(directory(), "$key.json")
            if (!file.delete() && fileExists(file)) {
                error("Failed to remove delayed-events queue entry ${file.name}")
            }
            true
        } ?: false

    private suspend fun jsonFiles(): List<File> {
        val directory = directory()
        val files = directory.listFiles { candidate -> candidate.extension == "json" }
        if (files != null) return files.toList()
        if (!fileExists(directory)) return emptyList()
        error("Failed to list delayed-events queue directory")
    }

    private fun removeStaleTemporaryFiles(directory: File) {
        directory
            .listFiles { candidate ->
                candidate.extension == "tmp"
            }
            .orEmpty()
            .forEach { leftover ->
                if (!leftover.delete()) {
                    logger.error("Failed to remove leftover delayed-events temp file ${leftover.name}")
                }
            }
    }

    /**
     * Drops oldest committed entries, other than [destination], until the queue is within
     * [maxStorageBytes]. [destination] must already be the committed payload.
     */
    private fun makeRoom(
        directory: File,
        destination: File,
    ) {
        val retained =
            directory
                .listFiles { candidate ->
                    candidate != destination && candidate.extension == "json"
                }
                .orEmpty()
                .sortedBy { it.name }
                .toMutableList()
        var used = retained.sumOf { it.length() } + destination.length()
        while (used > maxStorageBytes && retained.isNotEmpty()) {
            val oldest = retained.removeAt(0)
            val size = oldest.length()
            val key = oldest.nameWithoutExtension
            // delete() also returns false when a concurrent writer already removed the file.
            if (!oldest.delete() && oldest.exists()) {
                logger.error(
                    "Failed to remove delayed-events queue entry $key to stay under disk bound",
                )
                return
            }
            logger.error(
                "Dropping delayed-events queue entry $key to stay under $maxStorageBytes-byte disk bound",
            )
            used -= size
        }
    }

    private suspend fun <T> runCatchingStorage(message: String, block: suspend () -> T): T? =
        try {
            runStorage(message, block)
        } catch (_: QueueUnavailableException) {
            null
        }

    private suspend fun <T> runStorage(
        message: String,
        block: suspend () -> T,
    ): T =
        withContext(ioDispatcher) {
            mutex.withLock {
                try {
                    block()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    logger.error("$message: ${error.message}")
                    throw QueueUnavailableException()
                }
            }
        }
}

internal val delayedEventsStorageJson =
    Json {
        encodeDefaults = false
        explicitNulls = false
        ignoreUnknownKeys = true
    }

/** File.exists() hides permission errors as false; stat reports confirmed absence on API 21+. */
internal fun queueFileExists(file: File): Boolean =
    try {
        Os.stat(file.path)
        true
    } catch (error: ErrnoException) {
        if (error.errno != OsConstants.ENOENT) throw error
        false
    }
