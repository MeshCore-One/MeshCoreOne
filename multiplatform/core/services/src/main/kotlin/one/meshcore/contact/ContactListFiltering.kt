package one.meshcore.contact

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.meshcore.backup.BlockedChannelSenderDto
import one.meshcore.backup.ContactDto
import one.meshcore.map.LatLng
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.MeshCoreDeepLink
import one.meshcore.navigation.MeshCoreUrlParser
import one.meshcore.navigation.percentEncodeQueryValue
import one.meshcore.runReportingException
import one.meshcore.settings.PersistentLogger
import one.meshcore.ui.formatTemplate
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal fun ContactDto.matchesStaleNodePrune(cutoff: Long): Boolean = !isFavorite && recencyTimestamp < cutoff

object ContactListFiltering {
    data class Inputs(
        val contacts: List<ContactDto>,
        val searchText: String,
        val segment: NodeSegment,
        val sortOrder: NodeSortOrder,
        val userLocation: UserLocation?,
        val inboundHopByKey: Map<String, Int>,
        val pendingRemovalIds: Set<Uuid>,
    )

    fun filteredContacts(inputs: Inputs, referenceSeconds: Long): List<ContactDto> {
        val visible = inputs.contacts.filter { it.id !in inputs.pendingRemovalIds }

        val matched = if (inputs.searchText.isEmpty()) {
            visible.filterBySegment(inputs.segment)
        } else {
            val query = inputs.searchText
            val upper = inputs.searchText.uppercase()
            visible.filter { contact ->
                contact.displayName.containsIgnoringCaseAndDiacritics(query) ||
                    contact.publicKeyHex.startsWith(upper)
            }
        }

        val effectiveOrder = if (inputs.sortOrder == NodeSortOrder.DISTANCE && inputs.userLocation == null) {
            NodeSortOrder.LAST_HEARD
        } else {
            inputs.sortOrder
        }
        return matched.sortedWith(
            comparator(effectiveOrder, inputs.userLocation, inputs.inboundHopByKey, referenceSeconds),
        )
    }

    private fun List<ContactDto>.filterBySegment(segment: NodeSegment): List<ContactDto> = when (segment) {
        NodeSegment.FAVORITES -> filter { it.isFavorite }
        NodeSegment.CONTACTS -> filter { it.contactType == ContactType.CHAT }
        NodeSegment.REPEATERS -> filter { it.contactType == ContactType.REPEATER }
        NodeSegment.ROOMS -> filter { it.contactType == ContactType.ROOM }
        NodeSegment.SENSORS -> filter { it.contactType == ContactType.SENSOR }
    }

    private fun comparator(
        order: NodeSortOrder,
        userLocation: UserLocation?,
        inboundHopByKey: Map<String, Int>,
        referenceSeconds: Long,
    ): Comparator<ContactDto> = when (order) {
        NodeSortOrder.LAST_HEARD -> compareByDescending { it.nodeListTimestamp(referenceSeconds) }
        NodeSortOrder.NAME -> byName
        NodeSortOrder.DISTANCE -> distanceThenName(userLocation)
        NodeSortOrder.HOPS -> hopsThenDistance(userLocation, inboundHopByKey)
    }

    private val byName: Comparator<ContactDto> = compareBy { it.displayName.lowercase() }

    private fun distanceThenName(userLocation: UserLocation?): Comparator<ContactDto> = distanceThenNameComparator(
        userLocation = userLocation,
        hasLocation = ContactDto::hasLocation,
        distanceMeters = ContactDto::distanceMeters,
        byName = byName,
    )

    private fun hopsThenDistance(
        userLocation: UserLocation?,
        inboundHopByKey: Map<String, Int>,
    ): Comparator<ContactDto> = hopsThenComparator(
        hops = { it.displayedHopCount(inboundHopByKey[it.publicKeyHex]) },
        fallback = distanceThenName(userLocation),
    )
}

data class ContactListState(
    val contacts: List<ContactDto> = emptyList(),
    val inboundHopByKey: Map<String, Int> = emptyMap(),
    val searchText: String = "",
    val segment: NodeSegment = NodeSegment.CONTACTS,
    val sortOrder: NodeSortOrder = NodeSortOrder.LAST_HEARD,
    val isLoading: Boolean = false,
    val hasLoadedOnce: Boolean = false,
    val isSyncing: Boolean = false,
    val error: ContactListError? = null,
    val togglingFavoriteId: Uuid? = null,
    val deletingIds: Set<Uuid> = emptySet(),
    val pendingRemovalIds: Set<Uuid> = emptySet(),
    val userSwitchedSegment: Boolean = false,
) {
    val isSearching: Boolean get() = searchText.isNotEmpty()

    val hasFavorites: Boolean get() = contacts.any { it.isFavorite }

    fun isDeletePending(id: Uuid): Boolean = id in pendingRemovalIds || id in deletingIds
}

class ContactOperationGate {
    private val mutex = Mutex()
    private val holderKey = object : CoroutineContext.Key<Holder> {}

    suspend fun <T> withLock(block: suspend () -> T): T {
        val currentHolder = currentCoroutineContext()[holderKey]
        if (currentHolder != null && currentHolder.gate === this && currentHolder.active) {
            return currentHolder.nested.withLock { runHolding(block) }
        }
        return mutex.withLock { runHolding(block) }
    }

    private suspend fun <T> runHolding(block: suspend () -> T): T {
        val holder = Holder(this, holderKey)
        return withContext(holder) {
            try {
                block()
            } finally {
                holder.active = false
            }
        }
    }

    private class Holder(val gate: ContactOperationGate, key: CoroutineContext.Key<Holder>) :
        AbstractCoroutineContextElement(key) {
        @Volatile
        var active: Boolean = true
        val nested = Mutex()
    }
}

internal suspend fun PersistentLogger.loggedContactEvent(failure: String, block: suspend () -> Unit) {
    runReportingException(
        onFailure = { thrown -> error("$failure: ${thrown.message ?: thrown}") },
    ) {
        block()
    }
}

internal fun <T> distanceThenNameComparator(
    userLocation: UserLocation?,
    hasLocation: (T) -> Boolean,
    distanceMeters: (T, UserLocation) -> Double,
    byName: Comparator<T>,
): Comparator<T> = Comparator { lhs, rhs ->
    if (userLocation != null) {
        val lhsLocated = hasLocation(lhs)
        val rhsLocated = hasLocation(rhs)
        if (lhsLocated != rhsLocated) return@Comparator if (lhsLocated) -1 else 1
        if (lhsLocated) {
            val distanceCompare = distanceMeters(lhs, userLocation).compareTo(distanceMeters(rhs, userLocation))
            if (distanceCompare != 0) return@Comparator distanceCompare
        }
    }
    byName.compare(lhs, rhs)
}

internal fun <T> hopsThenComparator(hops: (T) -> Int?, fallback: Comparator<T>): Comparator<T> =
    Comparator { lhs, rhs ->
        val lhsHops = hops(lhs)
        val rhsHops = hops(rhs)
        if ((lhsHops == null) != (rhsHops == null)) return@Comparator if (lhsHops != null) -1 else 1
        if (lhsHops != null && rhsHops != null && lhsHops != rhsHops) return@Comparator lhsHops.compareTo(rhsHops)
        fallback.compare(lhs, rhs)
    }

fun pingAnnouncement(result: ContactPingResult, successTemplate: String, failureMessage: String): String =
    when (result) {
        is ContactPingResult.Success -> formatTemplate(successTemplate, listOf(result.latencyMs))
        is ContactPingResult.Failure, ContactPingResult.SendFailed, ContactPingResult.NoResponse -> failureMessage
    }

class PrefixCandidate(
    val publicKey: ByteArray,
    val name: String,
    val location: LatLng?,
    val lastAdvertTimestamp: Long,
    val recencySeconds: Long,
)

fun ContactDto.asPrefixCandidate(): PrefixCandidate = PrefixCandidate(
    publicKey = publicKey,
    name = displayName,
    location = if (hasLocation) LatLng(latitude, longitude) else null,
    lastAdvertTimestamp = lastAdvertTimestamp,
    recencySeconds = recencyTimestamp,
)

fun DiscoveredNodeRecord.asPrefixCandidate(): PrefixCandidate = PrefixCandidate(
    publicKey = publicKey,
    name = name,
    location = if (hasLocation) LatLng(latitude, longitude) else null,
    lastAdvertTimestamp = lastAdvertTimestamp,
    recencySeconds = lastHeardEpochSeconds,
)

interface BlockedChannelSenderStore {
    suspend fun save(sender: BlockedChannelSenderDto)

    suspend fun delete(radioID: Uuid, name: String)

    suspend fun list(radioID: Uuid): List<BlockedChannelSenderDto>
}

class ContactCard(val name: String, val publicKey: ByteArray, val contactType: ContactType) {
    val id: String get() = publicKey.toUppercaseHex()

    override fun equals(other: Any?): Boolean = this === other ||
        (
            other is ContactCard &&
                name == other.name &&
                contactType == other.contactType &&
                publicKey.contentEquals(other.publicKey)
            )

    override fun hashCode(): Int = 31 * (31 * name.hashCode() + publicKey.contentHashCode()) + contactType.hashCode()

    override fun toString(): String = "ContactCard(name=$name, id=$id, type=$contactType)"
}

object ContactCardUri {
    private const val PREFIX = "${MeshCoreUrlParser.SCHEME}://contact/add"
    private const val NAME_KEY = "name"
    private const val PUBLIC_KEY_KEY = "public_key"
    private const val TYPE_KEY = "type"

    fun export(name: String, publicKey: ByteArray, type: ContactType): String =
        "$PREFIX?$NAME_KEY=${percentEncodeQueryValue(name)}" +
            "&$PUBLIC_KEY_KEY=${publicKey.toUppercaseHex()}" +
            "&$TYPE_KEY=${type.raw}"

    fun parse(string: String): ContactCard? = MeshCoreUrlParser.parseContactUrl(string)?.toContactCard()
}

fun MeshCoreDeepLink.Contact.toContactCard(): ContactCard =
    ContactCard(name = name, publicKey = publicKey, contactType = type)
