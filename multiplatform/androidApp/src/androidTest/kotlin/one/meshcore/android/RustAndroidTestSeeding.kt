package one.meshcore.android

import android.database.sqlite.SQLiteDatabase
import one.meshcore.android.di.AndroidAppGraph
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.MessageDto
import one.meshcore.testing.backup.writeCompressedBackupFixture
import java.io.File
import java.util.UUID

internal suspend fun AndroidAppGraph.seedRustStore(
    devices: List<DeviceDto> = emptyList(),
    contacts: List<ContactDto> = emptyList(),
    channels: List<ChannelDto> = emptyList(),
    messages: List<MessageDto> = emptyList(),
) {
    rustRuntimeController.stagingDir.mkdirs()
    val archive = File.createTempFile("rust-seed-", ".mc1backup", rustRuntimeController.stagingDir)
    try {
        archive.writeCompressedBackupFixture(
            devices = devices,
            contacts = contacts,
            channels = channels,
            messages = messages,
        )
        val coordinator = rustRuntimeController.awaitBackupCoordinator()
        val staged = coordinator.stageHandleFromPath(archive.absolutePath)
        coordinator.commitHandle(staged, localUserDefaults = null)
    } finally {
        archive.delete()
    }
}

internal fun AndroidAppGraph.rustSqliteFile(): File =
    File(File(appContext.noBackupFilesDir, "mc1-rust"), "db/mc1.sqlite")

internal suspend fun <T> AndroidAppGraph.withRustSqliteSnapshot(
    defaultIfMissing: () -> T,
    block: (SQLiteDatabase) -> T,
): T {
    val host = rustRuntimeController.awaitHost()
    val tempDir = File(appContext.cacheDir, "rust-sqlite-snapshot-${UUID.randomUUID()}").apply { mkdirs() }
    return try {
        val copyDb = File(tempDir, "mc1.sqlite")
        val copied = host.runBlockingWrite {
            val liveDb = rustSqliteFile()
            if (!liveDb.exists()) {
                false
            } else {
                liveDb.copyTo(copyDb, overwrite = true)
                val liveWal = File("${liveDb.absolutePath}-wal")
                if (liveWal.exists()) {
                    liveWal.copyTo(File("${copyDb.absolutePath}-wal"), overwrite = true)
                }
                true
            }
        }
        if (!copied) {
            defaultIfMissing()
        } else {
            SQLiteDatabase.openDatabase(copyDb.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use(block)
        }
    } finally {
        tempDir.deleteRecursively()
    }
}

internal suspend fun AndroidAppGraph.queryRustTableCount(table: String): Int =
    withRustSqliteSnapshot(defaultIfMissing = { 0 }) { db ->
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }
