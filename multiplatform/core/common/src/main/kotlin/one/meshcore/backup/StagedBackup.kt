package one.meshcore.backup

interface StagedBackup : AutoCloseable {
    val preview: BackupImportPreview

    fun cancel()

    override fun close() = cancel()
}

data class SavedBackupDocument(val filename: String, val byteCount: Int)
