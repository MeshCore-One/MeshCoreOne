package one.meshcore.pathedit

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import one.meshcore.backup.ContactDto
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.model.toLowercaseHex
import one.meshcore.prefs.PreferencesStore
import uniffi.mc1_codecs.EditablePathHop
import uniffi.mc1_ffi.insertEditableHop
import uniffi.mc1_ffi.moveEditableHop
import uniffi.mc1_ffi.normalizeEditableHop
import uniffi.mc1_ffi.normalizeEditableHops
import uniffi.mc1_ffi.parseEditableHexHops
import uniffi.mc1_ffi.removeEditableHop
import uniffi.mc1_ffi.reverseEditableHops
import uniffi.mc1_ffi.validateEditablePathSave
import uniffi.mc1_codecs.PathSaveRejection as RustPathSaveRejection
import uniffi.mc1_ffi.encodeEditablePath as ffiEncodeEditablePath

sealed interface PathSaveRejection {
    data object HopResizeRequired : PathSaveRejection

    data class TooManyHops(val maxHopCount: Int) : PathSaveRejection
}

class EncodedPath(val path: ByteArray, val length: Int)

private fun PathHop.toFfi(): EditablePathHop = EditablePathHop(
    hashBytes = hashBytes,
    publicKey = publicKey,
    resolvedName = resolvedName,
)

private fun EditablePathHop.toDomain(): PathHop = PathHop(
    hashBytes = hashBytes,
    publicKey = publicKey,
    resolvedName = resolvedName,
)

object PathEditLogic {
    fun normalizeHop(hop: PathHop, targetHashSize: Int): PathHop = normalizeEditableHop(
        hop = hop.toFfi(),
        targetHashSize = targetHashSize.coerceIn(0, UByte.MAX_VALUE.toInt()).toUByte(),
    ).toDomain()

    fun normalizeHops(hops: List<PathHop>, targetHashSize: Int): List<PathHop> = normalizeEditableHops(
        hops = hops.map { it.toFfi() },
        targetHashSize = targetHashSize.coerceIn(0, UByte.MAX_VALUE.toInt()).toUByte(),
    ).map { it.toDomain() }

    fun parseHexHops(input: String, targetHashSize: Int): List<PathHop> = parseEditableHexHops(
        input = input,
        targetHashSize = targetHashSize.coerceIn(0, UByte.MAX_VALUE.toInt()).toUByte(),
    ).map { it.toDomain() }

    fun insertHop(hops: List<PathHop>, index: Int, hop: PathHop): List<PathHop>? {
        if (index < 0) return null
        return insertEditableHop(
            hops = hops.map { it.toFfi() },
            index = index.toUInt(),
            hop = hop.toFfi(),
        )?.map { it.toDomain() }
    }

    fun removeHop(hops: List<PathHop>, index: Int): List<PathHop>? {
        if (index < 0) return null
        return removeEditableHop(
            hops = hops.map { it.toFfi() },
            index = index.toUInt(),
        )?.map { it.toDomain() }
    }

    fun moveHop(hops: List<PathHop>, from: Int, to: Int): List<PathHop>? {
        if (from < 0 || to < 0) return null
        return moveEditableHop(
            hops = hops.map { it.toFfi() },
            from = from.toUInt(),
            to = to.toUInt(),
        )?.map { it.toDomain() }
    }

    fun reverseHops(hops: List<PathHop>): List<PathHop> =
        reverseEditableHops(hops.map { it.toFfi() }).map { it.toDomain() }

    fun saveRejection(hops: List<PathHop>, targetHashSize: Int, maxHopCount: Int): PathSaveRejection? =
        validateEditablePathSave(
            hops = hops.map { it.toFfi() },
            targetHashSize = targetHashSize.coerceIn(0, UByte.MAX_VALUE.toInt()).toUByte(),
            maxHopCount = maxHopCount.coerceAtLeast(0).toUInt(),
        )?.let { rejection ->
            when (rejection) {
                RustPathSaveRejection.HopResizeRequired -> PathSaveRejection.HopResizeRequired
                is RustPathSaveRejection.TooManyHops -> PathSaveRejection.TooManyHops(rejection.maxHopCount.toInt())
            }
        }

    fun encodeEditablePath(hops: List<PathHop>, targetHashSize: Int): EncodedPath {
        val encoded = ffiEncodeEditablePath(
            hops = hops.map { it.toFfi() },
            targetHashSize = targetHashSize.coerceIn(0, UByte.MAX_VALUE.toInt()).toUByte(),
        )
        return EncodedPath(path = encoded.path, length = encoded.pathLen.toInt())
    }
}

data class PathEditState(
    val editablePath: List<PathHop> = emptyList(),
    val allContacts: List<ContactDto> = emptyList(),
    val availableRepeaters: List<ContactDto> = emptyList(),
    val availableRooms: List<ContactDto> = emptyList(),
    val discoveredNodes: List<DiscoveredNode> = emptyList(),
    val recentPublicKeys: List<ByteArray> = emptyList(),
    val insertionIntent: AddHopIntent? = null,
    val isSettingPath: Boolean = false,
    val isDiscovering: Boolean = false,
    val errorMessage: PathEditError? = null,
    val discoveryResult: PathDiscoveryResult? = null,
    val showDiscoveryResult: Boolean = false,
    val discoverySecondsRemaining: Int? = null,
) {
    val discoveredRepeaters: List<DiscoveredNode> get() = discoveredNodes.filter { it.isRepeater }

    val availableNodes: List<ContactDto> get() = availableRepeaters + availableRooms
}

fun <T> List<T>.removingAt(index: Int): List<T>? = if (index in indices) filterIndexed { i, _ -> i != index } else null

fun <T> List<T>.moved(from: Int, to: Int): List<T>? {
    if (from !in indices || to !in 0..size) return null
    val list = toMutableList()
    val item = list.removeAt(from)
    list.add(if (to > from) to - 1 else to, item)
    return list
}

@Inject
@SingleIn(AppScope::class)
class RecentHopsStore(private val preferences: PreferencesStore) {
    suspend fun load(radioID: Uuid): List<ByteArray> {
        val stored = preferences.getString(storageKey(radioID)) ?: return emptyList()
        return stored.split(SEPARATOR)
            .filter { it.isNotEmpty() }
            .mapNotNull { decodeHex(it) }
    }

    suspend fun record(pubkey: ByteArray, current: List<ByteArray>, radioID: Uuid): List<ByteArray> {
        val updated = (listOf(pubkey) + current.filterNot { it.contentEquals(pubkey) }).take(LIMIT)
        preferences.putString(
            storageKey(radioID),
            updated.joinToString(SEPARATOR) { it.toLowercaseHex() },
        )
        return updated
    }

    suspend fun clear(radioID: Uuid) {
        preferences.remove(storageKey(radioID))
    }

    companion object {
        const val LIMIT = 8

        // Frozen storage-key prefix; renaming it orphans saved recents.
        const val KEY_PREFIX = "pathEdit.recentPublicKeys."

        private const val SEPARATOR = ","

        fun storageKey(radioID: Uuid): String = "$KEY_PREFIX${radioID.value}"
    }
}
