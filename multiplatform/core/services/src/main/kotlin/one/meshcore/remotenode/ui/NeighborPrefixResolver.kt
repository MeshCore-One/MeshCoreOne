package one.meshcore.remotenode.ui

import one.meshcore.backup.ContactDto
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.chat.NodeNameResolution
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.PrefixCandidate
import one.meshcore.contact.UserLocation
import one.meshcore.contact.asPrefixCandidate
import one.meshcore.map.LatLng
import one.meshcore.map.haversineMeters
import one.meshcore.model.startsWithPrefix
import one.meshcore.model.toUppercaseHex

object NeighborPrefixResolver {
    data class ResolvedNeighbor(
        val displayName: String,
        val matchKind: NodeNameMatchKind,
        val latitude: Double?,
        val longitude: Double?,
        val publicKey: ByteArray,
    )

    fun neighborRowDisplayName(resolution: NodeNameResolution, unknownLabel: String): String =
        if (resolution.matchKind == NodeNameMatchKind.UNRESOLVED) unknownLabel else resolution.displayName

    private const val EXACT_PREFIX_LENGTH = 6

    const val MIN_KEY_DISPLAY_BYTE_COUNT = 2

    const val MAX_KEY_DISPLAY_BYTE_COUNT = 3

    fun keyDisplayByteCount(deviceHashSize: Int?): Int {
        val size = deviceHashSize ?: return MIN_KEY_DISPLAY_BYTE_COUNT
        return size.coerceIn(MIN_KEY_DISPLAY_BYTE_COUNT, MAX_KEY_DISPLAY_BYTE_COUNT)
    }

    fun resolve(
        prefix: ByteArray,
        contacts: List<ContactDto>,
        discovered: List<DiscoveredNodeRecord> = emptyList(),
        userLocation: UserLocation? = null,
        keyDisplayByteCount: Int = MIN_KEY_DISPLAY_BYTE_COUNT,
    ): NodeNameResolution = resolveLocated(prefix, contacts, discovered, userLocation)
        ?.let { NodeNameResolution(displayName = it.displayName, matchKind = it.matchKind) }
        ?: NodeNameResolution(
            displayName = fallbackName(prefix, keyDisplayByteCount),
            matchKind = NodeNameMatchKind.UNRESOLVED,
        )

    fun resolveLocated(
        prefix: ByteArray,
        contacts: List<ContactDto>,
        discovered: List<DiscoveredNodeRecord> = emptyList(),
        userLocation: UserLocation? = null,
    ): ResolvedNeighbor? = resolveCandidates(
        prefix = prefix,
        contacts = contacts.map { it.asPrefixCandidate() },
        discovered = discovered.map { it.asPrefixCandidate() },
        userLocation = userLocation,
    )

    fun resolveCandidates(
        prefix: ByteArray,
        contacts: List<PrefixCandidate>,
        discovered: List<PrefixCandidate> = emptyList(),
        userLocation: UserLocation? = null,
    ): ResolvedNeighbor? {
        if (prefix.isEmpty()) return null
        val match = bestMatch(prefix, contacts, userLocation)
            ?: bestMatch(prefix, discovered, userLocation)
            ?: return null
        return ResolvedNeighbor(
            displayName = match.node.name,
            matchKind = refinedMatchKind(prefix, match.matchKind, contacts, discovered),
            latitude = match.node.location?.latitude,
            longitude = match.node.location?.longitude,
            publicKey = match.node.publicKey,
        )
    }

    fun fallbackName(prefix: ByteArray, byteCount: Int = MIN_KEY_DISPLAY_BYTE_COUNT): String {
        val n = byteCount.coerceIn(0, MAX_KEY_DISPLAY_BYTE_COUNT).coerceAtMost(prefix.size)
        return if (n == 0) "" else prefix.copyOfRange(0, n).toUppercaseHex()
    }

    private class Match(val node: PrefixCandidate, val matchKind: NodeNameMatchKind)

    private val CANDIDATE_ORDER: Comparator<Pair<PrefixCandidate, Double?>> =
        compareBy<Pair<PrefixCandidate, Double?>> { it.second == null }
            .thenBy { it.second ?: 0.0 }
            .thenByDescending { it.first.lastAdvertTimestamp }
            .thenByDescending { it.first.recencySeconds }
            .thenBy { it.first.name.lowercase() }

    private fun bestMatch(prefix: ByteArray, nodes: List<PrefixCandidate>, userLocation: UserLocation?): Match? {
        val matches = nodes.filter { it.publicKey.startsWithPrefix(prefix) }
        if (matches.isEmpty()) return null
        val best = matches
            .map { it to it.distanceMeters(userLocation) }
            .sortedWith(CANDIDATE_ORDER)
            .first()
            .first
        val distinctKeys = matches.distinctBy { it.publicKey.toList() }.size
        val matchKind = if (prefix.size >= EXACT_PREFIX_LENGTH || distinctKeys == 1) {
            NodeNameMatchKind.EXACT
        } else {
            NodeNameMatchKind.FALLBACK
        }
        return Match(best, matchKind)
    }

    private fun refinedMatchKind(
        prefix: ByteArray,
        resolved: NodeNameMatchKind,
        contacts: List<PrefixCandidate>,
        discovered: List<PrefixCandidate>,
    ): NodeNameMatchKind {
        if (resolved == NodeNameMatchKind.UNRESOLVED || prefix.size >= EXACT_PREFIX_LENGTH) return resolved
        val keys = contacts.filter { it.publicKey.startsWithPrefix(prefix) }.map { it.publicKey.toList() } +
            discovered.filter { it.publicKey.startsWithPrefix(prefix) }.map { it.publicKey.toList() }
        return if (keys.toSet().size > 1) NodeNameMatchKind.FALLBACK else NodeNameMatchKind.EXACT
    }

    private fun PrefixCandidate.distanceMeters(userLocation: UserLocation?): Double? {
        val location = location ?: return null
        val from = userLocation ?: return null
        return haversineMeters(LatLng(from.latitude, from.longitude), location)
    }
}
