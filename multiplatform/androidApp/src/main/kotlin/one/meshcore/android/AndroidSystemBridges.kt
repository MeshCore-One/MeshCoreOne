package one.meshcore.android

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import one.meshcore.core.resources.R as CoreR

internal fun demoFixtureActivation(enabled: Flow<Boolean>, screenshot: Flow<Boolean>): Flow<Boolean> =
    combine(enabled, screenshot) { demo, capture -> demo || capture }.distinctUntilChanged()

internal class AndroidSystemBridges(
    private val activity: ComponentActivity,
    private val ioDispatcher: CoroutineDispatcher,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : AndroidSystemSettings by AndroidSystemSettingsLinks(activity) {
    private fun clipboardManager(): ClipboardManager =
        activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    fun readClipboardText(): String? =
        clipboardManager().primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()

    fun copyToClipboard(text: String, isSensitive: Boolean = false) {
        val clip = ClipData.newPlainText(CLIP_LABEL, text)
        if (isSensitive) {
            val sensitiveKey = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ClipDescription.EXTRA_IS_SENSITIVE
            } else {
                EXTRA_IS_SENSITIVE_COMPAT
            }
            clip.description.extras = PersistableBundle().apply {
                putBoolean(sensitiveKey, true)
            }
        }
        clipboardManager().setPrimaryClip(clip)
        performConfirmHaptic()
    }

    fun shareText(text: String, subject: String? = null) {
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            if (!subject.isNullOrBlank()) {
                putExtra(Intent.EXTRA_SUBJECT, subject)
            }
        }
        runCatching { activity.startActivity(Intent.createChooser(share, null)) }
    }

    fun shareDebugLogFile(text: String) {
        writeAndShareCacheFile(
            directoryName = DEBUG_LOG_CACHE_DIR,
            fileName = "MeshCore-One-Debug-${localExportTimestamp()}.txt",
            mimeType = "text/plain",
        ) { it.writeText(text) }
    }

    fun shareImageBytes(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val mime = sniffImageMime(bytes) ?: "image/png"
        val ext = imageExtension(mime, bytes)
        writeAndShareCacheFile(IMAGE_CACHE_DIR, "share.$ext", mime) { it.writeBytes(bytes) }
    }

    suspend fun shareNodeConfigJson(json: String, filename: String): Boolean {
        val safeName = sanitizeExportFileName(filename, fallback = "meshcore_config.json")
        return writeAndShareCacheFileSync(NODE_CONFIG_CACHE_DIR, safeName, JSON_MIME_TYPE) { it.writeText(json) }
    }

    fun performScanHaptic() = performConfirmHaptic()

    private fun performConfirmHaptic() {
        val feedback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        activity.window.decorView.performHapticFeedback(feedback)
    }

    private fun writeAndShareCacheFile(
        directoryName: String,
        fileName: String,
        mimeType: String,
        write: (File) -> Unit,
    ) {
        activity.lifecycleScope.launch {
            writeAndShareCacheFileSync(directoryName, fileName, mimeType, write)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun writeAndShareCacheFileSync(
        directoryName: String,
        fileName: String,
        mimeType: String,
        write: (File) -> Unit,
    ): Boolean {
        var stagedFile: File? = null
        var launched = false
        return try {
            val file = withContext(ioDispatcher) {
                writeSafeCacheExportFile(
                    cacheRoot = activity.cacheDir,
                    directoryName = directoryName,
                    fileName = fileName,
                    write = write,
                )
            }
            stagedFile = file
            if (activity.isDestroyed) return false
            launched = withContext(mainDispatcher) {
                if (activity.isDestroyed) false else activity.shareCacheFile(file, mimeType)
            }
            if (!launched) {
                showExportErrorToast()
            }
            launched
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            showExportErrorToast()
            false
        } finally {
            if (!launched) {
                stagedFile?.let { file ->
                    withContext(NonCancellable + ioDispatcher) {
                        runCatching { file.delete() }
                    }
                }
            }
        }
    }

    private suspend fun showExportErrorToast() {
        withContext(mainDispatcher) {
            if (!activity.isDestroyed) {
                Toast.makeText(
                    activity,
                    activity.getString(CoreR.string.settings_diagnostics_error_export_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    companion object {
        private const val EXTRA_IS_SENSITIVE_COMPAT = "android.content.extra.IS_SENSITIVE"
        const val CLIP_LABEL = "MeshCore One"
        const val BACKUP_MIME_TYPE = "application/octet-stream"
        const val NODE_CONFIG_CACHE_DIR = "node-config"
        const val JSON_MIME_TYPE = "application/json"
        const val IMAGE_CACHE_DIR = "chat-images"
        const val DEBUG_LOG_CACHE_DIR = "debug-logs"
        private const val EXPORT_CACHE_MAX_AGE_MILLIS = 24L * 60L * 60L * 1000L
        internal const val NODE_CONFIG_CACHE_MAX_AGE_MILLIS = 5L * 60L * 1000L

        fun scrubSensitiveExportCaches(context: Context) {
            listOf(NODE_CONFIG_CACHE_DIR, DEBUG_LOG_CACHE_DIR, IMAGE_CACHE_DIR).forEach { dirName ->
                runCatching {
                    val dir = File(context.cacheDir, dirName)
                    if (dir.isDirectory) dir.deleteRecursively()
                }
            }
        }

        fun scrubExpiredExportCaches(
            context: Context,
            nowMillis: Long = System.currentTimeMillis(),
            maxAgeMillis: Long = EXPORT_CACHE_MAX_AGE_MILLIS,
        ) {
            listOf(NODE_CONFIG_CACHE_DIR, DEBUG_LOG_CACHE_DIR, IMAGE_CACHE_DIR).forEach { dirName ->
                val ttlMillis = if (dirName == NODE_CONFIG_CACHE_DIR) {
                    minOf(maxAgeMillis, NODE_CONFIG_CACHE_MAX_AGE_MILLIS)
                } else {
                    maxAgeMillis
                }
                val cutoffMillis = nowMillis - ttlMillis
                runCatching {
                    val dir = File(context.cacheDir, dirName)
                    if (!dir.isDirectory) return@runCatching
                    dir.listFiles()?.forEach { entry ->
                        if (entry.lastModified() < cutoffMillis) {
                            entry.deleteRecursively()
                        }
                    }
                }
            }
        }
    }
}

internal fun sanitizeExportFileName(filename: String, fallback: String): String {
    val leaf = File(filename.trim()).name
    if (leaf.isBlank() || leaf == "." || leaf == "..") return fallback
    return leaf
}

internal fun writeSafeCacheExportFile(
    cacheRoot: File,
    directoryName: String,
    fileName: String,
    write: (File) -> Unit,
): File {
    val directory = File(cacheRoot, directoryName).apply { mkdirs() }.canonicalFile
    val safeName = sanitizeExportFileName(fileName, fallback = "export.dat")
    val target = File(directory, safeName).canonicalFile
    check(target.parentFile == directory) { "Unsafe export path" }
    directory.listFiles()?.forEach { stale -> if (stale != target) stale.delete() }
    val tempFile = File.createTempFile("export-", ".tmp", directory)
    try {
        write(tempFile)
        if (target.exists()) target.delete()
        check(tempFile.renameTo(target)) { "Failed to stage export file" }
    } finally {
        if (tempFile.exists() && tempFile != target) tempFile.delete()
    }
    return target
}

internal fun sniffImageMime(bytes: ByteArray): String? {
    if (bytes.size >= GIF_HEADER.size && bytes.copyOf(GIF_HEADER.size).contentEquals(GIF_HEADER)) return "image/gif"
    if (bytes.size >= PNG_HEADER.size && bytes.copyOf(PNG_HEADER.size).contentEquals(PNG_HEADER)) return "image/png"
    if (bytes.size >= JPEG_HEADER.size && bytes.copyOf(JPEG_HEADER.size).contentEquals(JPEG_HEADER)) return "image/jpeg"
    if (bytes.size >= WEBP_HEADER_MIN &&
        bytes.copyOf(RIFF_HEADER.size).contentEquals(RIFF_HEADER) &&
        bytes.copyOfRange(WEBP_FOURCC_OFFSET, WEBP_FOURCC_OFFSET + WEBP_FOURCC.size).contentEquals(WEBP_FOURCC)
    ) {
        return "image/webp"
    }
    return null
}

internal fun imageExtension(mime: String, bytes: ByteArray): String = when {
    mime.contains("png") -> "png"
    mime.contains("gif") -> "gif"
    mime.contains("webp") -> "webp"
    mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
    else -> when (sniffImageMime(bytes)) {
        "image/png" -> "png"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        else -> "jpg"
    }
}

private val GIF_HEADER = byteArrayOf(0x47, 0x49, 0x46)
private val PNG_HEADER = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
private val JPEG_HEADER = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
private val RIFF_HEADER = byteArrayOf(0x52, 0x49, 0x46, 0x46)
private val WEBP_FOURCC = byteArrayOf(0x57, 0x45, 0x42, 0x50)
private const val WEBP_FOURCC_OFFSET = 8
private const val WEBP_HEADER_MIN = 12
