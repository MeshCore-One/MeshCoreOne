package one.meshcore.backup

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import one.meshcore.model.Uuid

sealed class AppBackupError(message: String) : Exception(message) {
    class InvalidFile(cause: String) : AppBackupError("Backup file is invalid or could not be read: $cause")

    class FileTooLarge(val actualBytes: Int, val maxBytes: Int) :
        AppBackupError("Backup file is $actualBytes bytes; limit is $maxBytes bytes")

    class DecompressedTooLarge(val maxBytes: Int) :
        AppBackupError("Backup expands past the safe size limit ($maxBytes bytes uncompressed)")

    class UnsupportedVersion(val found: Int, val maxSupported: Int) :
        AppBackupError("Backup format version $found exceeds the supported version $maxSupported")

    class CorruptedManifest : AppBackupError("Backup manifest counts do not match the envelope contents")

    class DiskFull : AppBackupError("Not enough storage space is available on this device.")

    class DeviceLocked : AppBackupError("Unlock the device before exporting or importing a backup.")

    class RadioErasePending :
        AppBackupError("Finish erasing the pending radio before exporting or importing a backup.")

    class RadioConnected : AppBackupError("Cannot import a backup while a radio is connected")
}

data class BackupExportClock(
    val year: Int,
    val month: Int,
    val dayOfMonth: Int,
    val hour: Int,
    val minute: Int,
    val second: Int,
)

data class BackupExportSuccessSummary(val filename: String, val byteCount: Int, val preview: BackupImportPreview)

data class BackupImportPreview(
    val version: Int,
    val exportDateEpochSeconds: Double,
    val appVersion: String,
    val appBuild: String,
    val deviceCount: Int,
    val contactCount: Int,
    val channelCount: Int,
    val messageCount: Int,
    val messageRepeatCount: Int,
    val reactionCount: Int,
    val roomMessageCount: Int,
    val remoteNodeSessionCount: Int,
    val savedTracePathCount: Int,
    val blockedChannelSenderCount: Int,
    val nodeStatusSnapshotCount: Int,
    val discoveredNodeCount: Int,
    val manifestValid: Boolean,
)

// Re-read connection state at commit time; auto-reconnect during preview races sync writes.
fun canCommitBackupImport(manifestValid: Boolean, isRadioConnected: Boolean): Boolean =
    manifestValid && !isRadioConnected

const val MAX_BACKUP_UNCOMPRESSED_BYTES: Int = 512 * 1_048_576
const val MAX_BACKUP_COMPRESSED_BYTES: Int = 50 * 1_048_576
const val BOUNDED_READ_CHUNK_BYTES: Int = 8 * 1024

fun readBounded(read: (ByteArray) -> Int, maxBytes: Int, chunkSize: Int = BOUNDED_READ_CHUNK_BYTES): ByteArray {
    require(maxBytes >= 0) { "maxBytes" }
    require(chunkSize > 0) { "chunkSize" }
    val chunk = ByteArray(chunkSize)
    var storage = ByteArray(0)
    var total = 0
    while (true) {
        val count = read(chunk)
        if (count <= 0) break
        check(count <= chunk.size) { "reader returned $count for a ${chunk.size}-byte buffer" }
        if (count > maxBytes - total) {
            val reached = if (count > Int.MAX_VALUE - total) Int.MAX_VALUE else total + count
            throw AppBackupError.FileTooLarge(actualBytes = reached, maxBytes = maxBytes)
        }
        if (total + count > storage.size) {
            storage = storage.copyOf(nextStorageSize(storage.size, total + count))
        }
        chunk.copyInto(storage, destinationOffset = total, endIndex = count)
        total += count
    }
    return storage.copyOf(total)
}

fun readTextDocument(
    read: (ByteArray) -> Int,
    maxBytes: Int = MAX_BACKUP_COMPRESSED_BYTES,
    chunkSize: Int = BOUNDED_READ_CHUNK_BYTES,
): String = readBounded(read, maxBytes, chunkSize).decodeToString(throwOnInvalidSequence = true)

private fun nextStorageSize(current: Int, needed: Int): Int {
    var size = if (current == 0) BOUNDED_READ_CHUNK_BYTES else current
    while (size < needed) {
        size = if (size > Int.MAX_VALUE / 2) needed else size * 2
    }
    return size
}

// Backup export strips Bluetooth, but Rust still decodes both variants.
sealed interface ConnectionMethod {
    data class WiFi(val host: String, val port: Int, val displayName: String?) : ConnectionMethod

    data class Bluetooth(val peripheralUuid: Uuid, val displayName: String?) : ConnectionMethod
}

@Serializable
data class RegionSelection(
    val countryCode: String,
    val administrativeAreaCode: String? = null,
    val countyKey: String? = null,
    val source: RegionSource,
) {
    companion object {
        fun afterChoosingCountry(newCountry: String, current: RegionSelection?): RegionSelection? {
            if (current != null && current.countryCode == newCountry) return null
            return RegionSelection(countryCode = newCountry, source = RegionSource.MANUAL)
        }

        fun afterChoosingSubdivision(newSubdivision: String, current: RegionSelection?): RegionSelection? {
            if (current == null) return null
            if (current.administrativeAreaCode == newSubdivision) return null
            return RegionSelection(
                countryCode = current.countryCode,
                administrativeAreaCode = newSubdivision,
                source = RegionSource.MANUAL,
            )
        }
    }
}

// Serialized names are the backup wire format; do not change them.
@Serializable
enum class RegionSource {
    @SerialName("location")
    LOCATION,

    @SerialName("manual")
    MANUAL,
}
