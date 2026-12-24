package one.meshcore.android

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.result.ActivityResultLauncher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.android.di.AndroidDocumentRelays
import one.meshcore.backup.AppBackupError
import one.meshcore.backup.BackupExportClock
import one.meshcore.backup.SavedBackupDocument
import one.meshcore.backup.StagedBackup
import one.meshcore.backup.backupExportTimestamp
import one.meshcore.backup.readTextDocument
import one.meshcore.backup.suggestedBackupFilename
import one.meshcore.rust.backup.RustBackupCoordinatorProvider
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Calendar
import java.util.UUID
import one.meshcore.core.resources.R as CoreR

internal class AndroidDocumentStreams(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher,
    private val contentResolver: ContentResolver = context.applicationContext.contentResolver,
) {
    private val appContext: Context = context.applicationContext

    internal fun backupFilenameSuggestion(): String {
        val calendar = Calendar.getInstance()
        val clock = BackupExportClock(
            year = calendar.get(Calendar.YEAR),
            month = calendar.get(Calendar.MONTH) + 1,
            dayOfMonth = calendar.get(Calendar.DAY_OF_MONTH),
            hour = calendar.get(Calendar.HOUR_OF_DAY),
            minute = calendar.get(Calendar.MINUTE),
            second = calendar.get(Calendar.SECOND),
        )
        return suggestedBackupFilename(
            timestamp = backupExportTimestamp(clock),
            template = appContext.getString(CoreR.string.settings_backup_export_default_filename),
        )
    }

    private fun savedBackupFilename(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && column >= 0) cursor.getString(column)?.takeIf { it.isNotBlank() } else null
        }
    } catch (error: CancellationException) {
        throw error
    } catch (_: RuntimeException) {
        null
    }

    @Suppress("TooGenericExceptionCaught")
    internal suspend fun <T> stageBackupFromSafUri(
        uri: Uri,
        stagingDirProvider: () -> File,
        stageBorrowedFd: suspend (Int) -> T,
        stagePath: suspend (String) -> T,
    ): T = withContext(ioDispatcher) {
        val pfd = try {
            contentResolver.openFileDescriptor(uri, "r")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (pfd != null) {
            pfd.use { descriptor ->
                currentCoroutineContext().ensureActive()
                stageBorrowedFd(descriptor.fd)
            }
        } else {
            val stagingDir = stagingDirProvider()
            stagingDir.mkdirs()
            val tempFile = File(stagingDir, "saf-import-${UUID.randomUUID()}.mc1backup.tmp")
            try {
                try {
                    withTimeout(SAF_STREAM_READ_TIMEOUT_MS) {
                        contentResolver.openInputStream(uri)?.use { input ->
                            tempFile.outputStream().use { output ->
                                withCancellableStream(input) { stream ->
                                    copyWithByteCap(stream, output, MAX_SAF_FALLBACK_BACKUP_BYTES)
                                }
                            }
                        } ?: error("Could not read backup file")
                    }
                } catch (error: TimeoutCancellationException) {
                    throw AppBackupError.InvalidFile(
                        "Timed out reading backup file: ${error.message ?: "timeout"}",
                    ).apply { initCause(error) }
                }
                currentCoroutineContext().ensureActive()
                stagePath(tempFile.absolutePath)
            } finally {
                tempFile.delete()
            }
        }
    }

    internal suspend fun exportBackupToSafUri(
        uri: Uri,
        stagingDirProvider: () -> File,
        exportToPath: suspend (String) -> Unit,
    ): SavedBackupDocument = withContext(ioDispatcher) {
        val stagingDir = stagingDirProvider()
        stagingDir.mkdirs()
        val tempFile = File(stagingDir, "saf-export-${UUID.randomUUID()}.mc1backup.tmp")
        var completed = false
        try {
            exportToPath(tempFile.absolutePath)
            currentCoroutineContext().ensureActive()
            val byteCount = tempFile.length().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            contentResolver.openOutputStream(uri)?.use { output ->
                withCancellableStream(output) { stream ->
                    tempFile.inputStream().use { input ->
                        val buf = ByteArray(EXPORT_COPY_BUFFER_BYTES)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            stream.write(buf, 0, read)
                        }
                    }
                }
            } ?: error("Could not write backup file")
            val filename = savedBackupFilename(uri) ?: backupFilenameSuggestion()
            completed = true
            SavedBackupDocument(filename = filename, byteCount = byteCount)
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            throw error
        } finally {
            tempFile.delete()
            if (!completed) {
                withContext(NonCancellable + ioDispatcher) {
                    runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
                }
            }
        }
    }

    internal suspend fun readNodeConfigJsonText(uri: Uri): String = withContext(ioDispatcher) {
        contentResolver.openInputStream(uri)?.use { stream ->
            withCancellableStream(stream) { input ->
                readTextDocument(
                    read = { buffer -> input.read(buffer) },
                    maxBytes = MAX_NODE_CONFIG_JSON_BYTES,
                )
            }
        }
    } ?: error("Could not read config file")

    private suspend fun <T : Closeable, R> withCancellableStream(stream: T, operation: (T) -> R): R =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cause ->
                try {
                    stream.close()
                } catch (failure: IOException) {
                    if (failure !== cause) cause?.addSuppressed(failure)
                }
            }
            continuation.resumeWith(
                runCatching {
                    continuation.context.ensureActive()
                    operation(stream)
                },
            )
        }

    private fun copyWithByteCap(input: InputStream, output: OutputStream, maxBytes: Long) {
        val buf = ByteArray(EXPORT_COPY_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                throw AppBackupError.FileTooLarge(
                    actualBytes = total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    maxBytes = maxBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                )
            }
            output.write(buf, 0, read)
        }
    }

    internal companion object {
        const val EXPORT_COPY_BUFFER_BYTES = 32 * 1024
        const val MAX_NODE_CONFIG_JSON_BYTES = 2 * 1024 * 1024
        const val MAX_SAF_FALLBACK_BACKUP_BYTES = 50L * 1024L * 1024L
        const val SAF_STREAM_READ_TIMEOUT_MS = 60_000L
    }
}

internal class MainActivityDocuments(
    context: Context,
    private val relays: AndroidDocumentRelays,
    ioDispatcher: CoroutineDispatcher,
    contentResolver: ContentResolver = context.applicationContext.contentResolver,
    private val createBackupDocument: ActivityResultLauncher<String>,
    private val openBackupDocument: ActivityResultLauncher<Array<String>>,
    private val openNodeConfigDocument: ActivityResultLauncher<Array<String>>,
    internal val streams: AndroidDocumentStreams = AndroidDocumentStreams(context, ioDispatcher, contentResolver),
    private val stagingDirProvider: () -> File = {
        File(File(context.applicationContext.noBackupFilesDir, "mc1-rust"), "staging")
    },
    private val backupCoordinatorProvider: RustBackupCoordinatorProvider? = null,
) {
    internal suspend fun saveBackupDocument(exportToPath: suspend (String) -> Unit): SavedBackupDocument? {
        val leftover = relays.backupCreateWaiter.takeLeftover()
        val suggested = streams.backupFilenameSuggestion()
        val uri = leftover ?: run {
            createBackupDocument.launch(suggested)
            relays.backupCreateWaiter.awaitPick()
        } ?: return null
        return streams.exportBackupToSafUri(uri, stagingDirProvider, exportToPath)
    }

    internal suspend fun pickStagedBackup(): StagedBackup? {
        val leftover = relays.backupPickWaiter.takeLeftover()
        val uri = leftover ?: run {
            openBackupDocument.launch(
                arrayOf("*/*", AndroidSystemBridges.BACKUP_MIME_TYPE, "application/octet-stream"),
            )
            relays.backupPickWaiter.awaitPick()
        } ?: return null
        val coordinator = checkNotNull(backupCoordinatorProvider) { "RustBackupCoordinatorProvider not wired" }
            .awaitBackupCoordinator()
        return streams.stageBackupFromSafUri(
            uri = uri,
            stagingDirProvider = stagingDirProvider,
            stageBorrowedFd = coordinator::stageHandleFromBorrowedFd,
            stagePath = coordinator::stageHandleFromPath,
        )
    }

    internal suspend fun pickNodeConfigJsonText(): String? {
        val uri = relays.nodeConfigPickWaiter.pick {
            openNodeConfigDocument.launch(arrayOf(AndroidSystemBridges.JSON_MIME_TYPE, "application/*", "*/*"))
        } ?: return null
        return streams.readNodeConfigJsonText(uri)
    }

    internal suspend fun readNodeConfigJsonText(uri: Uri): String = streams.readNodeConfigJsonText(uri)
}
