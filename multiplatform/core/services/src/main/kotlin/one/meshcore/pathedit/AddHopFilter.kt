package one.meshcore.pathedit

import kotlinx.coroutines.flow.StateFlow
import one.meshcore.backup.ContactDto
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.contact.hasLocation
import one.meshcore.map.LatLng
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.model.startsWithPrefix
import one.meshcore.model.toUppercaseHex

enum class AddHopFilter {
    ALL,
    FAVORITES,
    RECENT,
    DISCOVERED,
}

enum class AddHopIntent {
    APPEND,
}

data class CodeInputResult(
    val added: List<String> = emptyList(),
    val notFound: List<String> = emptyList(),
    val alreadyInPath: List<String> = emptyList(),
    val invalidFormat: List<String> = emptyList(),
) {
    val hasErrors: Boolean
        get() = notFound.isNotEmpty() || alreadyInPath.isNotEmpty() || invalidFormat.isNotEmpty()
}

data class HopCodeBuckets(val result: CodeInputResult, val hops: List<PathHop>, val recordKeys: List<ByteArray>)

fun bucketHopCodes(entries: List<HopCodeClassification>): HopCodeBuckets {
    val added = mutableListOf<String>()
    val notFound = mutableListOf<String>()
    val alreadyInPath = mutableListOf<String>()
    val invalidFormat = mutableListOf<String>()
    val hops = mutableListOf<PathHop>()
    val recordKeys = mutableListOf<ByteArray>()
    for (entry in entries) {
        when (val status = entry.status) {
            is HopCodeStatus.WillAdd -> {
                hops += status.hop
                status.hop.publicKey?.let { recordKeys += it }
                added += entry.code
            }
            HopCodeStatus.AlreadyInPath -> alreadyInPath += entry.code
            HopCodeStatus.NotFound -> notFound += entry.code
            HopCodeStatus.InvalidFormat -> invalidFormat += entry.code
            HopCodeStatus.PathFull -> Unit
        }
    }
    return HopCodeBuckets(
        result = CodeInputResult(
            added = added,
            notFound = notFound,
            alreadyInPath = alreadyInPath,
            invalidFormat = invalidFormat,
        ),
        hops = hops,
        recordKeys = recordKeys,
    )
}

sealed interface HopCodeStatus {
    data class WillAdd(val hop: PathHop) : HopCodeStatus

    data object AlreadyInPath : HopCodeStatus

    data object NotFound : HopCodeStatus

    data object InvalidFormat : HopCodeStatus

    data object PathFull : HopCodeStatus
}

data class HopCodeClassification(val code: String, val status: HopCodeStatus) {
    val willBeAdded: Boolean get() = status is HopCodeStatus.WillAdd
}

class ResolvedNode(val publicKey: ByteArray, val name: String?)

object HopCodeParser {
    private const val HEX_RADIX = 16

    fun classify(
        input: String,
        hashSize: Int,
        existingHashes: Set<List<Byte>>,
        remainingCapacity: Int?,
        resolve: (ByteArray) -> ResolvedNode?,
    ): List<HopCodeClassification> {
        val codes = input.split(",")
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }

        val seen = mutableSetOf<String>()
        val uniqueCodes = codes.filter { seen.add(it) }

        val pathHashes = existingHashes.toMutableSet()
        var added = 0

        return uniqueCodes.map { code ->
            val hashData = parseHex(code, hashSize)
                ?: return@map HopCodeClassification(code, HopCodeStatus.InvalidFormat)
            val hashKey = hashData.toList()
            if (pathHashes.contains(hashKey)) {
                return@map HopCodeClassification(code, HopCodeStatus.AlreadyInPath)
            }
            val resolved = resolve(hashData)
                ?: return@map HopCodeClassification(code, HopCodeStatus.NotFound)
            if (remainingCapacity != null && added >= remainingCapacity) {
                return@map HopCodeClassification(code, HopCodeStatus.PathFull)
            }
            added += 1
            pathHashes.add(hashKey)
            val hop = PathHop(hashBytes = hashData, publicKey = resolved.publicKey, resolvedName = resolved.name)
            HopCodeClassification(code, HopCodeStatus.WillAdd(hop))
        }
    }

    fun parseHex(code: String, hashSize: Int): ByteArray? {
        if (code.length != hashSize * 2) return null
        if (!code.all { it.digitToIntOrNull(HEX_RADIX) != null }) return null
        val bytes = decodeHex(code) ?: return null
        return if (bytes.size == hashSize) bytes else null
    }
}

// Lowercase before stripping combining marks so Turkish İ/ı and NFC/NFD match cleanly;
// reversing the order leaves U+0307 between "i" and "stanbul".
object HopNodeMatching {
    private const val HEX_RADIX = 16

    fun isHexQuery(query: String): Boolean = query.isNotEmpty() && query.all { it.digitToIntOrNull(HEX_RADIX) != null }

    fun matches(node: PickerNode, query: String): Boolean {
        if (query.isEmpty()) return true
        val nameHit = node.displayName.containsIgnoringCaseAndDiacritics(query)
        if (isHexQuery(query)) {
            return nameHit || node.publicKeyHex.lowercase().startsWith(query.lowercase())
        }
        return nameHit
    }

    fun filtered(nodes: List<PickerNode>, query: String): List<PickerNode> {
        if (query.isEmpty()) return nodes
        return nodes.filter { matches(it, query) }
    }
}

interface HopPickerSource {
    val state: StateFlow<PathEditState>

    val hopLimit: Int?

    fun appendHop(node: PickerNode)

    fun addCodes(input: String): CodeInputResult

    fun classifyCodes(input: String): List<HopCodeClassification>

    fun currentHopCount(): Int = state.value.editablePath.size

    fun isPathFull(): Boolean = hopLimit?.let { currentHopCount() >= it } ?: false

    fun adoptHashSize(pastedCodes: String) {
        // Fixed hash width: nothing to adopt.
    }
}

object HopResolution {
    fun resolvePublicKey(
        hashBytes: ByteArray,
        contacts: List<ContactDto>,
        discovered: List<DiscoveredNode>,
    ): ByteArray? = resolveSolePrefix(
        hashBytes,
        contacts,
        discovered,
        contactValue = { it.publicKey },
        discoveredValue = { it.publicKey },
    )

    fun resolveName(hashBytes: ByteArray, contacts: List<ContactDto>, discovered: List<DiscoveredNode>): String? =
        resolveSolePrefix(
            hashBytes,
            contacts,
            discovered,
            contactValue = { it.displayName },
            discoveredValue = { it.name },
        )

    private fun <T> resolveSolePrefix(
        hashBytes: ByteArray,
        contacts: List<ContactDto>,
        discovered: List<DiscoveredNode>,
        contactValue: (ContactDto) -> T,
        discoveredValue: (DiscoveredNode) -> T,
    ): T? {
        val contactMatches = contacts.filter { it.publicKey.startsWithPrefix(hashBytes) }
        return when {
            contactMatches.size == 1 -> contactValue(contactMatches[0])
            contactMatches.isEmpty() ->
                discovered.singleOrNull { it.publicKey.startsWithPrefix(hashBytes) }?.let(discoveredValue)
            else -> null
        }
    }

    fun resolveLocation(hashBytes: ByteArray, contacts: List<ContactDto>, discovered: List<DiscoveredNode>): LatLng? {
        val contactMatch = contacts.singleOrNull { it.publicKey.startsWithPrefix(hashBytes) }?.takeIf { it.hasLocation }
        if (contactMatch != null) return LatLng(contactMatch.latitude, contactMatch.longitude)
        return discovered.singleOrNull { it.publicKey.startsWithPrefix(hashBytes) }?.location
    }

    fun createPathHop(hashBytes: ByteArray, contacts: List<ContactDto>, discovered: List<DiscoveredNode>): PathHop =
        PathHop(
            hashBytes = hashBytes,
            publicKey = resolvePublicKey(hashBytes, contacts, discovered),
            resolvedName = resolveName(hashBytes, contacts, discovered),
        )
}

sealed interface PathDiscoveryResult {
    data class Success(val hopCount: Int) : PathDiscoveryResult

    data object NoPathFound : PathDiscoveryResult

    data class Failed(val message: String) : PathDiscoveryResult

    data class Failure(val cause: Throwable) : PathDiscoveryResult
}

sealed interface PathEditError {
    data object HopResizeRequired : PathEditError

    data class TooManyHops(val maxHopCount: Int) : PathEditError

    data class SaveFailed(val message: String) : PathEditError

    data class ResetFailed(val message: String) : PathEditError

    data class SetFailed(val message: String) : PathEditError

    data class SaveFailure(val cause: Throwable) : PathEditError

    data class ResetFailure(val cause: Throwable) : PathEditError

    data class SetFailure(val cause: Throwable) : PathEditError

    companion object {
        fun from(rejection: PathSaveRejection): PathEditError = when (rejection) {
            PathSaveRejection.HopResizeRequired -> HopResizeRequired
            is PathSaveRejection.TooManyHops -> TooManyHops(rejection.maxHopCount)
        }
    }
}

data class PickerSections(
    val recent: List<PickerNode> = emptyList(),
    val favorites: List<PickerNode> = emptyList(),
    val contacts: List<PickerNode> = emptyList(),
    val discovered: List<PickerNode> = emptyList(),
    val rooms: List<PickerNode> = emptyList(),
) {
    val isEmpty: Boolean
        get() = recent.isEmpty() && favorites.isEmpty() && contacts.isEmpty() && discovered.isEmpty() && rooms.isEmpty()
}

object AddHopPickerSections {
    fun build(
        state: PathEditState,
        filter: AddHopFilter,
        query: String,
        sessionRecentKeys: List<ByteArray>,
    ): PickerSections {
        val repeaters = state.availableRepeaters
        val rooms = state.availableRooms
        val unfiltered = filter == AddHopFilter.ALL
        val recentKeys = if (unfiltered) sessionRecentKeys.map { it.toList() }.toSet() else emptySet()
        val contactKeys = if (unfiltered) repeaters.map { it.publicKey.toList() }.toSet() else emptySet()

        return PickerSections(
            recent = if (filter == AddHopFilter.ALL || filter == AddHopFilter.RECENT) {
                recentSection(sessionRecentKeys, repeaters, state.discoveredRepeaters, query)
            } else {
                emptyList()
            },
            favorites = if (filter == AddHopFilter.ALL || filter == AddHopFilter.FAVORITES) {
                contactSection(repeaters.filter { it.isFavorite && it.publicKey.toList() !in recentKeys }, query)
            } else {
                emptyList()
            },
            contacts = if (filter == AddHopFilter.ALL) {
                contactSection(repeaters.filter { !it.isFavorite && it.publicKey.toList() !in recentKeys }, query)
            } else {
                emptyList()
            },
            discovered = if (filter == AddHopFilter.ALL || filter == AddHopFilter.DISCOVERED) {
                discoveredSection(state.discoveredRepeaters, contactKeys, recentKeys, query)
            } else {
                emptyList()
            },
            rooms = if (filter == AddHopFilter.ALL) {
                contactSection(rooms.filter { it.publicKey.toList() !in recentKeys }, query)
            } else {
                emptyList()
            },
        )
    }

    private fun recentSection(
        sessionRecentKeys: List<ByteArray>,
        repeaters: List<ContactDto>,
        discovered: List<DiscoveredNode>,
        query: String,
    ): List<PickerNode> {
        val resolved = sessionRecentKeys.mapNotNull { key ->
            repeaters.firstOrNull { it.publicKey.contentEquals(key) }?.let { return@mapNotNull PickerNode.Contact(it) }
            discovered.firstOrNull { it.publicKey.contentEquals(key) }?.let { PickerNode.Discovered(it) }
        }
        return HopNodeMatching.filtered(resolved, query)
    }

    private fun contactSection(contacts: List<ContactDto>, query: String): List<PickerNode> {
        val nodes = contacts.sortedBy { it.displayName.lowercase() }.map { PickerNode.Contact(it) }
        return HopNodeMatching.filtered(nodes, query)
    }

    private fun discoveredSection(
        discovered: List<DiscoveredNode>,
        contactKeys: Set<List<Byte>>,
        recentKeys: Set<List<Byte>>,
        query: String,
    ): List<PickerNode> {
        val nodes = discovered
            .filter { it.publicKey.toList() !in contactKeys && it.publicKey.toList() !in recentKeys }
            .sortedBy { it.name.lowercase() }
            .map { PickerNode.Discovered(it) }
        return HopNodeMatching.filtered(nodes, query)
    }
}

class DiscoveredNode(
    val id: Uuid,
    val publicKey: ByteArray,
    val name: String,
    val isRepeater: Boolean = true,
    val lastAdvertTimestamp: Long = 0L,
    val location: LatLng? = null,
) {

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DiscoveredNode) return false
        return id == other.id &&
            publicKey.contentEquals(other.publicKey) &&
            name == other.name &&
            isRepeater == other.isRepeater
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + publicKey.contentHashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + isRepeater.hashCode()
        return result
    }
}

fun DiscoveredNodeRecord.toPathEditDiscoveredNode(): DiscoveredNode = DiscoveredNode(
    id = id,
    publicKey = publicKey,
    name = name,
    isRepeater = contactType == ContactType.REPEATER,
    lastAdvertTimestamp = lastAdvertTimestamp,
    location = LatLng(latitude, longitude).takeIf { latitude != 0.0 || longitude != 0.0 },
)

sealed interface PickerNode {
    val id: Uuid
    val displayName: String

    val publicKeyHex: String

    val publicKey: ByteArray

    val resolvableName: String

    val isRoom: Boolean
    val isDiscovered: Boolean

    val isFavorite: Boolean

    data class Contact(val contact: ContactDto) : PickerNode {
        override val id: Uuid get() = contact.id
        override val displayName: String get() = contact.displayName
        override val publicKeyHex: String get() = contact.publicKey.toUppercaseHex()
        override val publicKey: ByteArray get() = contact.publicKey
        override val resolvableName: String get() = contact.displayName
        override val isRoom: Boolean get() = contact.contactType == ContactType.ROOM
        override val isDiscovered: Boolean get() = false
        override val isFavorite: Boolean get() = contact.isFavorite
    }

    data class Discovered(val node: DiscoveredNode) : PickerNode {
        override val id: Uuid get() = node.id
        override val displayName: String get() = node.name
        override val publicKeyHex: String get() = node.publicKey.toUppercaseHex()
        override val publicKey: ByteArray get() = node.publicKey
        override val resolvableName: String get() = node.name
        override val isRoom: Boolean get() = false
        override val isDiscovered: Boolean get() = true
        override val isFavorite: Boolean get() = false
    }
}
