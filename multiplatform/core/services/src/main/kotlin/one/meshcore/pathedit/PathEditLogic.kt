package one.meshcore.pathedit

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import one.meshcore.backup.ContactDto
import one.meshcore.chat.pathdetail.PathEncoding
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.model.prefixBytes
import one.meshcore.model.toLowercaseHex
import one.meshcore.prefs.PreferencesStore

sealed interface PathSaveRejection {
    data object HopResizeRequired : PathSaveRejection

    data class TooManyHops(val maxHopCount: Int) : PathSaveRejection
}

class EncodedPath(val path: ByteArray, val length: Int)

object PathEditLogic {
    private const val MIN_HASH_SIZE = 1
    private const val MAX_HASH_SIZE = 3

    fun normalizeHop(hop: PathHop, targetHashSize: Int): PathHop {
        require(targetHashSize in MIN_HASH_SIZE..MAX_HASH_SIZE) { "targetHashSize must be 1, 2, or 3" }
        val publicKey = hop.publicKey
        return when {
            publicKey != null ->
                PathHop(publicKey.prefixBytes(targetHashSize), publicKey, hop.resolvedName)
            hop.hashBytes.size > targetHashSize ->
                PathHop(hop.hashBytes.prefixBytes(targetHashSize), null, hop.resolvedName)
            else -> hop
        }
    }

    fun saveRejection(hops: List<PathHop>, targetHashSize: Int, maxHopCount: Int): PathSaveRejection? {
        require(targetHashSize in MIN_HASH_SIZE..MAX_HASH_SIZE) { "targetHashSize must be 1, 2, or 3" }
        val hopNeedsResize = hops.any { it.publicKey == null && it.hashBytes.size < targetHashSize }
        return when {
            hopNeedsResize -> PathSaveRejection.HopResizeRequired
            hops.size > maxHopCount -> PathSaveRejection.TooManyHops(maxHopCount)
            else -> null
        }
    }

    fun encodeEditablePath(hops: List<PathHop>, targetHashSize: Int): EncodedPath {
        require(targetHashSize in MIN_HASH_SIZE..MAX_HASH_SIZE) { "targetHashSize must be 1, 2, or 3" }
        val path = hops.flatMap { hop ->
            (hop.publicKey ?: hop.hashBytes).prefixBytes(targetHashSize).asList()
        }.toByteArray()
        val length = PathEncoding.encodePathLen(hashSize = targetHashSize, hopCount = hops.size)
        return EncodedPath(path = path, length = length)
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
