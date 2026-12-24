package one.meshcore.android

import one.meshcore.model.Uuid
import one.meshcore.settings.DebugLogBuffer
import one.meshcore.settings.DebugLogEntryDto
import one.meshcore.settings.DebugLogLevel
import one.meshcore.settings.DebugLogSource
import one.meshcore.settings.LogRedaction
import one.meshcore.settings.PersistentLogger
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.ExperimentalUuidApi

object CrashLogRecorder {
    private const val CATEGORY = "Crash"
    private const val MAX_TRACE_CHARS = 6_000
    private const val MAX_CRASH_ENTRIES = 5
    private const val JSON_OVERHEAD_RESERVE_BYTES = 512
    internal const val MAX_PENDING_FILE_BYTES = 32 * 1024
    internal const val PENDING_CRASH_FILE_NAME = "pending-crash.jsonl"
    internal const val COLLECTION_MARKER_FILE_NAME = "debug-log-enabled"

    private val installed = AtomicBoolean(false)

    @Volatile
    private var appFilesDirProvider: (() -> File)? = null

    fun install(filesDir: File) {
        install { filesDir }
    }

    fun install(filesDirProvider: () -> File) {
        appFilesDirProvider = filesDirProvider
        if (!installed.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                runCatching { record(thread, error) }
            } finally {
                previous?.uncaughtException(thread, error)
            }
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    internal fun record(thread: Thread, error: Throwable, filesDir: File? = appFilesDirProvider?.invoke()) {
        val dir = filesDir ?: return
        val rawMessage = "Uncaught on ${thread.name}: ${error.stackTraceToString().take(MAX_TRACE_CHARS)}"
        val message = LogRedaction.redactText(rawMessage)
        val line = buildBoundedCrashLine(
            id = Uuid.normalized(kotlin.uuid.Uuid.random().toString()).toString(),
            timestamp = System.currentTimeMillis(),
            message = message,
            maxBytes = MAX_PENDING_FILE_BYTES,
        )
        dir.mkdirs()
        val file = pendingCrashFile(dir)
        val nextLine = line + "\n"
        val existingLines = if (file.exists()) {
            runCatching { file.readLines() }.getOrDefault(emptyList()).filter { it.isNotBlank() }
        } else {
            emptyList()
        }
        val combined = (existingLines.map { it + "\n" } + nextLine).takeLast(MAX_CRASH_ENTRIES).toMutableList()
        var totalBytes = combined.sumOf { it.toByteArray(Charsets.UTF_8).size }
        while (combined.size > 1 && totalBytes > MAX_PENDING_FILE_BYTES) {
            val dropped = combined.removeAt(0)
            totalBytes -= dropped.toByteArray(Charsets.UTF_8).size
        }
        file.writeText(combined.joinToString(separator = ""))
    }

    private fun buildBoundedCrashLine(id: String, timestamp: Long, message: String, maxBytes: Int): String {
        var boundedMessage = message
        val budget = (maxBytes - 1).coerceAtLeast(JSON_OVERHEAD_RESERVE_BYTES)
        while (true) {
            val encoded = JSONObject()
                .put("id", id)
                .put("timestamp", timestamp)
                .put("level", DebugLogLevel.FAULT.raw)
                .put("subsystem", PersistentLogger.DEFAULT_SUBSYSTEM)
                .put("category", CATEGORY)
                .put("message", boundedMessage)
                .toString()
            if (encoded.toByteArray(Charsets.UTF_8).size <= budget || boundedMessage.isEmpty()) {
                return encoded
            }
            val nextLen = (boundedMessage.length / 2).coerceAtMost(boundedMessage.length - 1)
            boundedMessage = boundedMessage.take(nextLen)
        }
    }

    suspend fun ingestPendingCrashLogs(filesDir: File) {
        val file = pendingCrashFile(filesDir)
        if (!file.exists()) return
        if (!DebugLogBuffer.isCollectionEnabled()) {
            return
        }
        val entries = readPendingCrashLogs(filesDir)
        deletePendingCrashFile(filesDir)
        entries.forEach { entry ->
            DebugLogBuffer.record(entry)
        }
    }

    fun readPendingCrashLogs(filesDir: File): List<DebugLogEntryDto> {
        val file = pendingCrashFile(filesDir)
        if (!file.exists()) return emptyList()
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        return lines.mapNotNull { raw ->
            if (raw.isBlank()) null else runCatching { parseEntry(raw) }.getOrNull()
        }
    }

    fun hasPendingCrashLogs(filesDir: File): Boolean = readPendingCrashLogs(filesDir).isNotEmpty()

    fun deletePendingCrashFile(filesDir: File) {
        runCatching {
            val file = pendingCrashFile(filesDir)
            if (file.exists()) file.delete()
        }
    }

    fun isCollectionMarkerPresent(filesDir: File): Boolean =
        runCatching { collectionMarkerFile(filesDir).exists() }.getOrDefault(false)

    fun syncCollectionMarker(filesDir: File, enabled: Boolean) {
        runCatching {
            val marker = collectionMarkerFile(filesDir)
            if (enabled) {
                filesDir.mkdirs()
                if (!marker.exists()) marker.createNewFile()
            } else if (marker.exists()) {
                marker.delete()
            }
        }
    }

    internal fun collectionMarkerFile(filesDir: File): File = File(filesDir, COLLECTION_MARKER_FILE_NAME)

    internal fun pendingCrashFile(filesDir: File): File = File(filesDir, PENDING_CRASH_FILE_NAME)

    private fun parseEntry(raw: String): DebugLogEntryDto {
        val json = JSONObject(raw)
        val levelRaw = json.optInt("level", DebugLogLevel.FAULT.raw)
        val level = DebugLogLevel.entries.firstOrNull { it.raw == levelRaw } ?: DebugLogLevel.FAULT
        return DebugLogEntryDto.of(
            id = Uuid.normalized(json.getString("id")),
            timestamp = json.getLong("timestamp"),
            level = level,
            source = DebugLogSource(
                subsystem = json.optString("subsystem", PersistentLogger.DEFAULT_SUBSYSTEM),
                category = json.optString("category", CATEGORY),
            ),
            message = json.getString("message"),
        )
    }
}
