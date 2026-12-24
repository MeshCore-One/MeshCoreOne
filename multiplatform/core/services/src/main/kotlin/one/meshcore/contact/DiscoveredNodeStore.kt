package one.meshcore.contact

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex

enum class DiscoverSegment {
    ALL,
    CONTACTS,
    REPEATERS,
    ROOMS,
    SENSORS,
}

const val MAX_DISCOVERED_NODES_PER_RADIO: Int = 1000

interface DiscoveredNodeStore {
    fun observeByRadio(radioID: Uuid): Flow<List<DiscoveredNodeRecord>> = emptyFlow()

    suspend fun list(radioID: Uuid): List<DiscoveredNodeRecord>

    suspend fun clear(radioID: Uuid)

    suspend fun remove(radioID: Uuid, publicKey: ByteArray)
}

fun DiscoveredNodeRecord.toContactFrame(nowEpochSeconds: Long): ContactFrame = ContactFrame(
    publicKey = publicKey,
    type = contactType,
    typeRawValue = typeRawValue,
    flags = 0,
    outPathLength = outPathLength,
    outPath = outPath,
    name = name,
    lastAdvertTimestamp = lastAdvertTimestamp,
    latitude = latitude,
    longitude = longitude,
    lastModified = nowEpochSeconds,
)

fun filterDiscoveredNodes(
    nodes: List<DiscoveredNodeRecord>,
    segment: DiscoverSegment,
    searchText: String,
): List<DiscoveredNodeRecord> {
    val query = searchText.trim()
    if (query.isEmpty()) {
        return when (segment) {
            DiscoverSegment.ALL -> nodes
            DiscoverSegment.CONTACTS -> nodes.filter { it.contactType == ContactType.CHAT }
            DiscoverSegment.REPEATERS -> nodes.filter { it.contactType == ContactType.REPEATER }
            DiscoverSegment.ROOMS -> nodes.filter { it.contactType == ContactType.ROOM }
            DiscoverSegment.SENSORS -> nodes.filter { it.contactType == ContactType.SENSOR }
        }
    }
    val upperQuery = query.uppercase()
    return nodes.filter { node ->
        node.name.containsIgnoringCaseAndDiacritics(query) ||
            node.publicKey.toUppercaseHex().startsWith(upperQuery)
    }
}

fun sortDiscoveredNodes(
    nodes: List<DiscoveredNodeRecord>,
    order: NodeSortOrder,
    userLocation: UserLocation?,
): List<DiscoveredNodeRecord> {
    val effectiveOrder = if (order == NodeSortOrder.DISTANCE && userLocation == null) {
        NodeSortOrder.LAST_HEARD
    } else {
        order
    }
    return nodes.sortedWith(discoveredNodeComparator(effectiveOrder, userLocation))
}

private fun discoveredNodeComparator(
    order: NodeSortOrder,
    userLocation: UserLocation?,
): Comparator<DiscoveredNodeRecord> = when (order) {
    NodeSortOrder.LAST_HEARD -> compareByDescending { it.lastHeardEpochSeconds }
    NodeSortOrder.NAME -> discoveredNodeByName
    NodeSortOrder.DISTANCE -> discoveredNodeDistanceThenName(userLocation)
    NodeSortOrder.HOPS -> discoveredNodeHopsThenDistance(userLocation)
}

private val discoveredNodeByName: Comparator<DiscoveredNodeRecord> = compareBy { it.name.lowercase() }

private fun discoveredNodeDistanceThenName(userLocation: UserLocation?): Comparator<DiscoveredNodeRecord> =
    distanceThenNameComparator(
        userLocation = userLocation,
        hasLocation = DiscoveredNodeRecord::hasLocation,
        distanceMeters = DiscoveredNodeRecord::distanceMeters,
        byName = discoveredNodeByName,
    )

private fun discoveredNodeHopsThenDistance(userLocation: UserLocation?): Comparator<DiscoveredNodeRecord> =
    hopsThenComparator(
        hops = DiscoveredNodeRecord::displayedHopCount,
        fallback = discoveredNodeDistanceThenName(userLocation),
    )
