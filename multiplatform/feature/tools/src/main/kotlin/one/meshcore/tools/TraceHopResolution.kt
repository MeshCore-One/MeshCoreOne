package one.meshcore.tools

import one.meshcore.backup.ContactDto
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.contact.PrefixCandidate
import one.meshcore.contact.UserLocation
import one.meshcore.contact.asPrefixCandidate
import one.meshcore.contact.displayName
import one.meshcore.contact.hasLocation
import one.meshcore.map.LatLng
import one.meshcore.model.startsWithPrefix
import one.meshcore.pathedit.DiscoveredNode
import one.meshcore.pathedit.PathHop
import one.meshcore.remotenode.NodeLocationFix
import one.meshcore.remotenode.ui.NeighborPrefixResolver
import one.meshcore.trace.TraceHop
import one.meshcore.trace.TraceResult

internal fun ByteArray.matchesHopPrefix(prefix: ByteArray): Boolean = prefix.isNotEmpty() && startsWithPrefix(prefix)

internal fun resolveNodeLocationByKey(
    key: ByteArray,
    contacts: List<ContactDto>,
    discovered: List<DiscoveredNode>,
): LatLng? {
    val contact = contacts.firstOrNull { it.publicKey.contentEquals(key) }
    if (contact != null) {
        return if (contact.hasLocation) LatLng(contact.latitude, contact.longitude) else null
    }
    return discovered.firstOrNull { it.publicKey.contentEquals(key) }
        ?.location
        ?.takeIf { NodeLocationFix.isValidFix(it.latitude, it.longitude) }
}

fun resolveTraceHops(
    result: TraceResult,
    outboundPath: List<PathHop>,
    contacts: List<ContactDto>,
    discovered: List<DiscoveredNode>,
    deviceLocation: LatLng?,
): TraceResult {
    if (!result.success) return result
    val userLocation = deviceLocation?.let { UserLocation(it.latitude, it.longitude) }
    val contactCandidates = contacts.map { it.asPrefixCandidate() }
    val discoveredCandidates = discovered.map { it.asPrefixCandidate() }
    val intermediateCount = result.hops.count { !it.isStartNode && !it.isEndNode }
    var intermediateIndex = 0
    return result.copy(
        hops = result.hops.map { hop ->
            if (hop.isStartNode || hop.isEndNode) return@map hop.atDevice(deviceLocation)
            val hopIdx = intermediateIndex++
            val hash = hop.hashBytes ?: return@map hop
            val recordedKey = outboundHopForIndex(outboundPath, hopIdx, intermediateCount)
                ?.takeIf { it.hashBytes.contentEquals(hash) }
                ?.publicKey
            resolveIntermediateHop(
                hop = hop,
                hash = hash,
                recordedKey = recordedKey,
                contacts = contacts,
                discovered = discovered,
                contactCandidates = contactCandidates,
                discoveredCandidates = discoveredCandidates,
                userLocation = userLocation,
            )
        },
    )
}

private fun outboundHopForIndex(
    outboundPath: List<PathHop>,
    intermediateIndex: Int,
    intermediateCount: Int,
): PathHop? {
    if (outboundPath.isEmpty()) return null
    if (intermediateIndex < outboundPath.size) return outboundPath[intermediateIndex]
    val mirroredLength = 2 * outboundPath.size - 1
    if (outboundPath.size >= 2 && intermediateCount == mirroredLength) {
        return outboundPath.getOrNull(mirroredLength - 1 - intermediateIndex)
    }
    return null
}

@Suppress("LongParameterList")
private fun resolveIntermediateHop(
    hop: TraceHop,
    hash: ByteArray,
    recordedKey: ByteArray?,
    contacts: List<ContactDto>,
    discovered: List<DiscoveredNode>,
    contactCandidates: List<PrefixCandidate>,
    discoveredCandidates: List<PrefixCandidate>,
    userLocation: UserLocation?,
): TraceHop {
    val exactContact = recordedKey?.let { key -> contacts.firstOrNull { it.publicKey.contentEquals(key) } }
    if (exactContact != null) {
        val located = exactContact.takeIf { it.hasLocation }
        return hop.copy(
            resolvedName = hop.resolvedName ?: exactContact.displayName,
            latitude = located?.latitude ?: hop.latitude,
            longitude = located?.longitude ?: hop.longitude,
            isAmbiguous = false,
        )
    }
    val exactDiscovered = recordedKey?.let { key -> discovered.firstOrNull { it.publicKey.contentEquals(key) } }
    if (exactDiscovered != null) {
        val located = exactDiscovered.location?.takeIf { NodeLocationFix.isValidFix(it.latitude, it.longitude) }
        return hop.copy(
            resolvedName = hop.resolvedName ?: exactDiscovered.name,
            latitude = located?.latitude ?: hop.latitude,
            longitude = located?.longitude ?: hop.longitude,
            isAmbiguous = false,
        )
    }
    val prefixMatch = NeighborPrefixResolver.resolveCandidates(
        prefix = hash,
        contacts = contactCandidates,
        discovered = discoveredCandidates,
        userLocation = userLocation,
    )
    return hop.copy(
        resolvedName = hop.resolvedName ?: prefixMatch?.displayName,
        latitude = prefixMatch?.latitude ?: hop.latitude,
        longitude = prefixMatch?.longitude ?: hop.longitude,
        isAmbiguous = prefixMatch?.matchKind == NodeNameMatchKind.FALLBACK,
    )
}

private fun TraceHop.atDevice(location: LatLng?): TraceHop =
    if (location == null) this else copy(latitude = location.latitude, longitude = location.longitude)
