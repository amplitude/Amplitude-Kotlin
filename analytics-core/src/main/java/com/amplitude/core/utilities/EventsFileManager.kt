package com.amplitude.core.utilities

import com.amplitude.common.Logger
import com.amplitude.id.utilities.KeyValueStore
import com.amplitude.id.utilities.createDirectory
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.UnsupportedEncodingException
import java.util.Collections
import java.util.Random
import java.util.concurrent.ConcurrentHashMap

public class EventsFileManager(
    private val directory: File,
    private val storageKey: String,
    private val kvs: KeyValueStore,
    private val logger: Logger,
    private val diagnostics: Diagnostics,
) {
    private val fileIndexKey = "amplitude.events.file.index.$storageKey"
    private val storageVersionKey = "amplitude.events.file.version.$storageKey"
    private val filePathSet: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val curFile: MutableMap<String, File> = ConcurrentHashMap<String, File>()
    private val eventFileNamePattern = Regex("${Regex.escape(storageKey)}-[0-9]+(?:-[0-9]+)*(?:\\.tmp)?")

    public companion object {
        public const val MAX_FILE_SIZE: Int = 975_000 // 975KB
        private const val DELIMITER_CHAR: Char = '\u0000' // null character as delimiter
        public const val DELIMITER: String = DELIMITER_CHAR.toString()
        public val writeMutexMap: ConcurrentHashMap<String, Mutex> = ConcurrentHashMap<String, Mutex>()
        public val readMutexMap: ConcurrentHashMap<String, Mutex> = ConcurrentHashMap<String, Mutex>()

        private const val FILE_NAME_DESIRED_PADDED_LENGTH = 10
    }

    private val writeMutex = writeMutexMap.getOrPut(storageKey) { Mutex() }
    private val readMutex = readMutexMap.getOrPut(storageKey) { Mutex() }

    init {
        guardDirectory()
        runBlocking {
            handleV1Files()
        }
    }

    /**
     * closes existing file, if at capacity
     * opens a new file, if current file is full or uncreated
     * stores the event
     */
    public suspend fun storeEvent(event: String): Unit =
        writeMutex.withLock {
            if (!guardDirectory()) {
                return@withLock
            }
            var file = currentFile()
            if (!createFileIfNeeded(file)) return@withLock

            // check if file is at capacity
            while (file.length() > MAX_FILE_SIZE) {
                finish(file)
                // update index
                file = currentFile()
                if (!createFileIfNeeded(file)) return@withLock
            }
            val contents = event.replace(DELIMITER, "") + DELIMITER
            writeToFile(contents.toByteArray(), file, true)
        }

    private fun incrementFileIndex(): Boolean {
        val index = kvs.getLong(fileIndexKey, 0)
        return kvs.putLong(fileIndexKey, index + 1)
    }

    /**
     * Lists this storage's files, applying [matches] to the file name.
     * Returns an empty array if the directory can't be enumerated.
     */
    private fun listStorageFiles(matches: (name: String) -> Boolean = { true }): Array<File> =
        directory.listFiles { _, name -> matchesStorageFile(name, matches) } ?: emptyArray()

    /**
     * True if [name] has this storage's event-file format and satisfies [matches].
     * Accepts numeric indices, split and collision suffixes, and an optional `.tmp` extension.
     *
     * [name] is nullable because the platform can hand a null entry to the
     * [java.io.FilenameFilter] callback on some devices/filesystems (SDK-176).
     */
    internal fun matchesStorageFile(
        name: String?,
        matches: (name: String) -> Boolean,
    ): Boolean = name != null && eventFileNamePattern.matches(name) && matches(name)

    /**
     * Returns a sorted list of file paths that are not yet uploaded
     */
    public fun read(): List<String> {
        // we need to filter out .temp file, since it's operating on the writing thread
        val fileList = listStorageFiles { !it.endsWith(".tmp") }

        return fileList
            .map { file ->
                val name = file.name.removePrefix("$storageKey-")

                // we're padding file name with 0s to ensure they are sorted in the correct order,
                // even for file names with varying lengths and split files (e.g. "1-1", "2",  "21")
                val dashIndex = name.indexOf('-')
                val sortKey =
                    if (dashIndex >= 0) {
                        name.substring(0, dashIndex)
                            .padStart(FILE_NAME_DESIRED_PADDED_LENGTH, '0') + name.substring(dashIndex)
                    } else {
                        name.padStart(FILE_NAME_DESIRED_PADDED_LENGTH, '0')
                    }
                sortKey to file.absolutePath
            }
            .sortedBy { it.first }
            .map { it.second }
    }

    public fun remove(filePath: String): Boolean {
        filePathSet.remove(filePath)
        return try {
            File(filePath).delete().also { removed ->
                if (!removed) diagnostics.addErrorLog("Failed to delete event file")
            }
        } catch (e: Exception) {
            diagnostics.addErrorLog("Failed to delete event file: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }

    /**
     * closes current file, and increase the index
     * so next write go to a new file
     */
    public suspend fun rollover(): Unit =
        writeMutex.withLock {
            val file = currentFile()
            if (file.exists() && file.length() > 0) {
                finish(file)
            }
        }

    /**
     * Split one file to two smaller file
     * This is used to handle payload too large error response
     */
    public fun splitFile(
        filePath: String,
        events: JSONArray,
    ) {
        val originalFile = File(filePath)
        if (!originalFile.exists()) {
            return
        }
        val fileName = originalFile.name
        val firstHalfFile = File(directory, "$fileName-1.tmp")
        val secondHalfFile = File(directory, "$fileName-2.tmp")
        val splitStrings = events.split()
        writeEventsToSplitFile(splitStrings.first, firstHalfFile)
        writeEventsToSplitFile(splitStrings.second, secondHalfFile)
        this.remove(filePath)
    }

    /**
     * Reads an event file and returns its contents as a JSON array string.
     *
     * Reads in chunks and validates one event at a time, never holding more than a single
     * parsed event. Event files can be up to [MAX_FILE_SIZE] (~975KB); loading the whole file
     * and materializing every event as a [JSONObject] costs roughly 7x the file's text
     * (measured ~6.9MB for a 975KB file), which was the largest allocation in the upload path
     * and adds pressure on memory-constrained devices.
     *
     * File format: events are separated by a null character ([DELIMITER]).
     * Legacy files (pre-delimiter format) are detected and handled via [handleLegacyFormat].
     */
    public suspend fun getEventString(filePath: String): String =
        readMutex.withLock {
            // Prevent duplicate reads - if this file was already read, skip it
            if (filePathSet.contains(filePath)) {
                filePathSet.remove(filePath)
                return@withLock ""
            }
            filePathSet.add(filePath)

            val file = File(filePath)
            if (!file.exists()) {
                return@withLock ""
            }

            // Read in chunks to avoid loading the entire file at once
            val content =
                file.bufferedReader().use { reader ->
                    val events = StringBuilder("[")
                    val buffer = StringBuilder()
                    val chunk = CharArray(8192) // 8 KB chunk size
                    var bytesRead: Int
                    var hasDelimiter = false

                    while (reader.read(chunk).also { bytesRead = it } != -1) {
                        for (i in 0 until bytesRead) {
                            if (chunk[i] == DELIMITER_CHAR) {
                                // Delimiter found - validate the buffered event and reset
                                hasDelimiter = true
                                if (buffer.isNotEmpty()) {
                                    appendEventIfParseable(buffer.toString(), events)
                                    buffer.clear()
                                }
                            } else {
                                buffer.append(chunk[i])
                            }
                        }
                    }

                    // After reading the full file, handle any remaining content in the buffer
                    if (buffer.isNotEmpty()) {
                        val remaining = buffer.toString()
                        if (!hasDelimiter) {
                            // No delimiters found anywhere - this is a legacy format file
                            return@use handleLegacyFormat(remaining, filePath)
                        }
                        // Content after the last delimiter (unexpected but handled gracefully)
                        appendEventIfParseable(remaining, events)
                    }

                    // length > 1 means at least one event was appended after the opening bracket
                    if (events.length > 1) events.append(']').toString() else ""
                }

            if (content.isEmpty()) {
                // Nothing here can ever be uploaded, so the caller skips this file without
                // cleaning it up. Drop it now — otherwise every flush re-parses it and re-reports
                // each unparseable event to diagnostics, which nothing clears until an upload
                // succeeds.
                logger.debug("No parseable events in $filePath, dropping file.")
                remove(filePath)
            }
            return@withLock content
        }

    /**
     * Appends a parseable event as normalized JSON, reporting parse failures as malformed.
     * Normalizing prevents leniently accepted input or trailing text from corrupting the array.
     */
    private fun appendEventIfParseable(
        eventString: String,
        events: StringBuilder,
    ) {
        val event =
            try {
                JSONObject(eventString)
            } catch (e: JSONException) {
                diagnostics.addMalformedEvent(eventString)
                logger.error("Failed to parse event (${eventString.length} chars): ${e.javaClass.simpleName}")
                return
            }
        if (events.length > 1) {
            events.append(',')
        }
        events.append(event.toString())
    }

    /**
     * Parses a legacy event file that uses the old JSON array format (no null delimiters).
     * Kept for backward compatibility with files written by older SDK versions.
     */
    private fun handleLegacyFormat(
        content: String,
        filePath: String,
    ): String {
        val normalizedContent = "[${content.trimStart('[', ',').trimEnd(']', ',')}]"
        return try {
            val jsonArray = JSONArray(normalizedContent)
            jsonArray.toString()
        } catch (e: JSONException) {
            diagnostics.addMalformedEvent(normalizedContent)
            logger.error(
                "Failed to parse events (${normalizedContent.length} chars), dropping file: $filePath, " +
                    "error: ${e.javaClass.simpleName}",
            )
            this.remove(filePath)
            normalizedContent
        }
    }

    public fun release(filePath: String) {
        filePathSet.remove(filePath)
    }

    public fun cleanupMetadata() {
        kvs.deleteKey(fileIndexKey)
        kvs.deleteKey(storageVersionKey)
    }

    private fun finish(file: File?) {
        rename(file ?: return)
        incrementFileIndex()
        reset()
    }

    private fun rename(file: File) {
        if (!file.exists() || !file.name.endsWith(".tmp")) {
            // Only unfinished event files need renaming.
            return
        }
        val fileNameWithoutExtension = file.name.removeSuffix(".tmp")
        val finishedFile = File(directory, fileNameWithoutExtension)
        if (finishedFile.exists()) {
            logger.debug("File already exists: $finishedFile, handle gracefully.")
            // if the file already exists, race condition detected and  rename the current file to a new name to avoid collision
            val newName = "$fileNameWithoutExtension-${System.currentTimeMillis()}-${Random().nextInt(1000)}"
            file.renameTo(File(directory, newName))
            return
        } else {
            file.renameTo(finishedFile)
        }
    }

    // return the current tmp file
    private fun currentFile(): File {
        val file =
            curFile[storageKey] ?: run {
                // check leftover tmp file
                val fileList = listStorageFiles { it.endsWith(".tmp") }

                fileList.getOrNull(0)
            }
        val index = kvs.getLong(fileIndexKey, 0)
        curFile[storageKey] = file ?: File(directory, "$storageKey-$index.tmp")
        return curFile[storageKey]!!
    }

    // write to underlying file
    private fun writeToFile(
        content: ByteArray,
        file: File,
        append: Boolean = true,
    ) {
        try {
            FileOutputStream(file, append).use {
                it.write(content)
                it.flush()
            }
        } catch (e: FileNotFoundException) {
            diagnostics.addErrorLog(("Error writing to file: ${e.message}"))
            logger.error("File not found: ${file.path}")
        } catch (e: IOException) {
            diagnostics.addErrorLog(("Error writing to file: ${e.message}"))
            logger.error("Failed to write to file: ${file.path}")
        } catch (e: SecurityException) {
            diagnostics.addErrorLog(("Error writing to file: ${e.message}"))
            logger.error("Security exception when saving event: ${e.message}")
        } catch (e: Exception) {
            diagnostics.addErrorLog(("Error writing to file: ${e.message}"))
            logger.error("Failed to write to file: ${file.path}")
        }
    }

    private fun writeEventsToSplitFile(
        events: List<JSONObject>,
        file: File,
        append: Boolean = true,
    ) {
        try {
            val contents =
                events.joinToString(separator = DELIMITER, postfix = DELIMITER) {
                    it.toString().replace(
                        DELIMITER,
                        "",
                    )
                }
            file.createNewFile()
            writeToFile(contents.toByteArray(), file, append)
            rename(file)
        } catch (e: IOException) {
            diagnostics.addErrorLog("Failed to create or write to split file: ${e.message}")
            logger.error("Failed to create or write to split file: ${file.path}")
        } catch (e: UnsupportedEncodingException) {
            diagnostics.addErrorLog("Failed to encode event: ${e.message}")
            logger.error("Failed to encode event: ${e.message}")
        } catch (e: Exception) {
            diagnostics.addErrorLog("Failed to write to split file: ${e.message}")
            logger.error("Failed to write to split file: ${file.path} for error: ${e.message}")
        }
    }

    private fun createFileIfNeeded(file: File): Boolean {
        if (file.exists()) return true
        return try {
            file.createNewFile()
            true
        } catch (e: IOException) {
            diagnostics.addErrorLog("Failed to create new storage file: ${e.message}")
            logger.error("Failed to create new storage file: ${file.path}")
            false
        }
    }

    private fun reset() {
        curFile.remove(storageKey)
    }

    /**
     * Migrate V1 files to V2 format
     */
    private suspend fun handleV1Files() =
        writeMutex.withLock {
            if (kvs.getLong(storageVersionKey, 1L) > 1L) {
                return@withLock
            }
            val unFinishedFiles = listStorageFiles()
            var migrationComplete = true
            unFinishedFiles.forEach {
                val content =
                    try {
                        it.readText()
                    } catch (e: FileNotFoundException) {
                        // A missing file needs no migration; an existing but unreadable one
                        // must remain eligible for retry on the next initialization.
                        if (it.exists()) {
                            migrationComplete = false
                            logger.warn("Failed to read event file during migration: ${it.name}: ${e.message}")
                        }
                        return@forEach
                    } catch (e: IOException) {
                        migrationComplete = false
                        logger.warn("Failed to read event file during migration: ${it.name}: ${e.message}")
                        return@forEach
                    } catch (e: SecurityException) {
                        migrationComplete = false
                        logger.warn("Failed to read event file during migration: ${it.name}: ${e.message}")
                        return@forEach
                    }
                // V2 files can have an incomplete final write; an earlier delimiter still identifies the format.
                if (!content.contains(DELIMITER_CHAR)) {
                    // handle earlier versions
                    val normalizedContent = "[${content.trimStart('[', ',').trimEnd(']', ',')}]"
                    runCatchingCancellable {
                        val jsonArray = JSONArray(normalizedContent)
                        val list = jsonArray.toJSONObjectList()
                        writeEventsToSplitFile(list, it, false)
                        if (it.extension == "tmp") {
                            finish(it)
                        }
                    }.onFailure { e ->
                        if (e is JSONException) {
                            logger.error(
                                "Failed to parse events (${normalizedContent.length} chars), dropping file: ${it.path}, " +
                                    "error: ${e.javaClass.simpleName}",
                            )
                            this.remove(it.path)
                        } else {
                            throw e
                        }
                    }
                }
            }
            if (migrationComplete) kvs.putLong(storageVersionKey, 2)
        }

    private fun guardDirectory(): Boolean {
        try {
            createDirectory(directory)
            return true
        } catch (e: IOException) {
            diagnostics.addErrorLog("Failed to create directory: ${e.message}")
            logger.error("Failed to create directory for events storage: ${directory.path}")
            return false
        }
    }
}
