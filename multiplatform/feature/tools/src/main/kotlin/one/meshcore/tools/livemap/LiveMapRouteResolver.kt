package one.meshcore.tools.livemap

import one.meshcore.backup.ContactDto
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.displayName
import one.meshcore.contact.hasLocation
import one.meshcore.map.LatLng
import one.meshcore.map.haversineMeters
import one.meshcore.model.ContactNodeType
import one.meshcore.model.ContactType
import one.meshcore.model.MeshNodeDirectory
import one.meshcore.model.MeshNodeSource
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.RxLogPathFraming
import one.meshcore.tools.RxLogPayloadType
import one.meshcore.tools.advertPublicKey
import one.meshcore.tools.hopCount
import one.meshcore.tools.matchesHopPrefix
import one.meshcore.tools.pathHopChunks
import one.meshcore.tools.senderPrefix
import one.meshcore.tools.traceTargetHashes
import kotlin.math.abs

object LiveMapRouteResolver {
    const val IMPLAUSIBLE_HOP_DISTANCE_METERS = 200_000.0

    fun resolve(entry: RxLogEntry, index: LiveMapNodeIndex, radioLocation: LatLng?): LiveMapRoute =
        when (RxLogPathFraming.from(entry)) {
            RxLogPathFraming.REMAINING -> LiveMapRoute(
                origin = null,
                hops = emptyList(),
                arrival = radioLocation,
                segments = emptyList(),
            )
            RxLogPathFraming.TRAVERSED -> resolveTraversed(entry, index, radioLocation)
            RxLogPathFraming.TRACE -> resolveTrace(entry, index, radioLocation)
        }

    private fun resolveTraversed(entry: RxLogEntry, index: LiveMapNodeIndex, radioLocation: LatLng?): LiveMapRoute {
        val advertOrigin = advertOrigin(entry, index)
        val hops = resolveHops(
            hashes = entry.pathHopChunks(),
            leadingAnchor = advertOrigin?.coordinate,
            trailingAnchor = radioLocation,
            index = index,
            isAhead = false,
        )
        val origin = advertOrigin ?: senderOrigin(entry, firstPlacedCoordinate(hops), index)
        val segments = mutableListOf<LiveMapRoute.Segment>()
        segments += chainSegments(
            origin = origin,
            hops = hops,
            indices = hops.indices,
            kind = LiveMapRoute.Segment.Kind.TRAVELLED,
        )
        if (radioLocation != null) {
            lastPlacedPoint(origin, hops, hops.indices)?.let { last ->
                segments += LiveMapRoute.Segment(
                    kind = LiveMapRoute.Segment.Kind.HEARD,
                    from = last.coordinate,
                    to = radioLocation,
                    isUncertain = last.isUncertain || last.skippedUnplaced,
                    fromHopIndex = last.hopIndex,
                    toHopIndex = null,
                )
            }
        }
        return LiveMapRoute(origin = origin, hops = hops, arrival = radioLocation, segments = segments)
    }

    private fun resolveTrace(entry: RxLogEntry, index: LiveMapNodeIndex, radioLocation: LatLng?): LiveMapRoute {
        val targets = entry.traceTargetHashes().orEmpty()
        val reachedCount = minOf(entry.hopCount, targets.size)
        val reachedHashes = targets.subList(0, reachedCount)
        val aheadHashes = targets.subList(reachedCount, targets.size)

        val reached = resolveHops(
            hashes = reachedHashes,
            leadingAnchor = null,
            trailingAnchor = radioLocation,
            index = index,
            isAhead = false,
        )
        val ahead = resolveHops(
            hashes = aheadHashes,
            leadingAnchor = reached.lastOrNull()?.coordinate,
            trailingAnchor = null,
            index = index,
            isAhead = true,
        )
        val hops = reached + ahead

        val segments = mutableListOf<LiveMapRoute.Segment>()
        segments += chainSegments(
            origin = null,
            hops = hops,
            indices = 0 until reachedCount,
            kind = LiveMapRoute.Segment.Kind.TRAVELLED,
        )
        if (radioLocation != null) {
            lastPlacedPoint(origin = null, hops = hops, indices = 0 until reachedCount)?.let { last ->
                segments += LiveMapRoute.Segment(
                    kind = LiveMapRoute.Segment.Kind.HEARD,
                    from = last.coordinate,
                    to = radioLocation,
                    isUncertain = last.isUncertain || last.skippedUnplaced,
                    fromHopIndex = last.hopIndex,
                    toHopIndex = null,
                )
            }
        }
        if (ahead.isNotEmpty()) {
            val aheadRange = (reachedCount until hops.size).toList()
            val bridgeStart = if (reachedCount > 0) listOf(reachedCount - 1) + aheadRange else aheadRange
            segments += chainSegments(
                origin = null,
                hops = hops,
                indices = bridgeStart,
                kind = LiveMapRoute.Segment.Kind.AHEAD,
            )
        }
        return LiveMapRoute(origin = null, hops = hops, arrival = radioLocation, segments = segments)
    }

    private fun advertOrigin(entry: RxLogEntry, index: LiveMapNodeIndex): LiveMapRoute.Origin? {
        if (entry.payloadType != RxLogPayloadType.ADVERT) return null
        val key = entry.advertPublicKey ?: return null
        val node = index.node(key) ?: return null
        val coord = node.coordinate ?: return null
        return LiveMapRoute.Origin(name = node.name, coordinate = coord, confidence = LiveMapConfidence.EXACT)
    }

    private fun senderOrigin(entry: RxLogEntry, anchor: LatLng?, index: LiveMapNodeIndex): LiveMapRoute.Origin? {
        if (entry.payloadType != RxLogPayloadType.TEXT_MESSAGE) return null
        val sender = entry.senderPrefix ?: return null
        val match = index.nodes(matching = sender)
        val chosen = if (anchor != null) {
            match.located.nearestTo(anchor)
        } else {
            match.located.maxByOrNull { it.lastAdvertTimestamp }
        } ?: return null
        val coord = chosen.coordinate ?: return null
        return LiveMapRoute.Origin(
            name = chosen.name,
            coordinate = coord,
            confidence = if (match.isUnique) LiveMapConfidence.EXACT else LiveMapConfidence.FALLBACK,
        )
    }

    private fun firstPlacedCoordinate(hops: List<LiveMapRoute.Hop>): LatLng? =
        hops.firstNotNullOfOrNull { it.coordinate }

    private fun resolveHops(
        hashes: List<ByteArray>,
        leadingAnchor: LatLng?,
        trailingAnchor: LatLng?,
        index: LiveMapNodeIndex,
        isAhead: Boolean,
    ): List<LiveMapRoute.Hop> {
        if (hashes.isEmpty()) return emptyList()
        val slots = ArrayList<HopSlot>(hashes.size)
        for (hash in hashes) {
            val match = index.repeaters(matching = hash)
            val preselected = if (match.located.size == 1) match.located.first() else null
            slots += HopSlot(hash = hash, match = match, chosen = preselected)
        }

        var previous = leadingAnchor
        for (slot in slots) {
            if (slot.chosen == null && slot.match.located.size > 1 && previous != null) {
                slot.chosen = slot.match.located.nearestTo(previous)
            }
            slot.chosen?.coordinate?.let { previous = it }
        }

        var next = trailingAnchor
        for (i in slots.indices.reversed()) {
            val slot = slots[i]
            if (slot.chosen == null && slot.match.located.size > 1 && next != null) {
                slot.chosen = slot.match.located.nearestTo(next)
            }
            slot.chosen?.coordinate?.let { next = it }
        }

        for (slot in slots) {
            if (slot.chosen == null && slot.match.located.isNotEmpty()) {
                slot.chosen = slot.match.located.maxByOrNull { it.lastAdvertTimestamp }
            }
        }

        return slots.indices.map { idx ->
            val slot = slots[idx]
            val chosen = slot.chosen
            val coord = chosen?.coordinate
            val confidence = if (coord == null) {
                LiveMapConfidence.UNRESOLVED
            } else {
                val neighbors = boundingNeighbors(
                    position = idx,
                    slots = slots,
                    leadingAnchor = leadingAnchor,
                    trailingAnchor = trailingAnchor,
                )
                val allImplausible = neighbors.isNotEmpty() &&
                    neighbors.all { neighbor -> haversineMeters(coord, neighbor) > IMPLAUSIBLE_HOP_DISTANCE_METERS }
                when {
                    allImplausible -> LiveMapConfidence.IMPLAUSIBLE
                    slot.match.isUnique -> LiveMapConfidence.EXACT
                    else -> LiveMapConfidence.FALLBACK
                }
            }
            LiveMapRoute.Hop(
                hash = slot.hash,
                publicKey = chosen?.publicKey,
                name = chosen?.name,
                coordinate = coord,
                confidence = confidence,
                candidateCount = slot.match.located.size,
                isAhead = isAhead,
            )
        }
    }

    private fun boundingNeighbors(
        position: Int,
        slots: List<HopSlot>,
        leadingAnchor: LatLng?,
        trailingAnchor: LatLng?,
    ): List<LatLng> {
        val before = (position - 1 downTo 0).firstNotNullOfOrNull { slots[it].chosen?.coordinate } ?: leadingAnchor
        val after =
            (position + 1 until slots.size).firstNotNullOfOrNull { slots[it].chosen?.coordinate } ?: trailingAnchor
        return listOfNotNull(before, after)
    }

    private fun placedPoints(
        origin: LiveMapRoute.Origin?,
        hops: List<LiveMapRoute.Hop>,
        indices: Iterable<Int>,
    ): List<PlacedPoint> {
        val points = mutableListOf<PlacedPoint>()
        if (origin != null) {
            points += PlacedPoint(
                coordinate = origin.coordinate,
                isUncertain = origin.confidence.isUncertain,
                hopIndex = null,
            )
        }
        for (index in indices) {
            val hop = hops[index]
            val coord = hop.coordinate
            if (coord != null) {
                points += PlacedPoint(
                    coordinate = coord,
                    isUncertain = hop.confidence.isUncertain,
                    hopIndex = index,
                )
            } else if (points.isNotEmpty()) {
                points[points.lastIndex] = points.last().copy(skippedUnplaced = true)
            }
        }
        return points
    }

    private fun chainSegments(
        origin: LiveMapRoute.Origin?,
        hops: List<LiveMapRoute.Hop>,
        indices: Iterable<Int>,
        kind: LiveMapRoute.Segment.Kind,
    ): List<LiveMapRoute.Segment> {
        val points = placedPoints(origin, hops, indices)
        if (points.size < 2) return emptyList()
        return (0 until points.lastIndex).map { i ->
            val from = points[i]
            val to = points[i + 1]
            LiveMapRoute.Segment(
                kind = kind,
                from = from.coordinate,
                to = to.coordinate,
                isUncertain = from.isUncertain || to.isUncertain || from.skippedUnplaced,
                fromHopIndex = from.hopIndex,
                toHopIndex = to.hopIndex,
            )
        }
    }

    private fun lastPlacedPoint(
        origin: LiveMapRoute.Origin?,
        hops: List<LiveMapRoute.Hop>,
        indices: IntRange,
    ): PlacedPoint? {
        if (indices.isEmpty()) return placedPoints(origin, hops, indices).lastOrNull()
        val last = placedPoints(origin, hops, indices).lastOrNull() ?: return null
        val trailingCoord = hops[indices.last].coordinate
        return if (trailingCoord == null) last.copy(skippedUnplaced = true) else last
    }

    private fun List<LiveMapNodeIndex.Node>.nearestTo(anchor: LatLng): LiveMapNodeIndex.Node? = minByOrNull { node ->
        val coord = node.coordinate ?: return@minByOrNull Double.POSITIVE_INFINITY
        haversineMeters(coord, anchor)
    }

    private class HopSlot(val hash: ByteArray, val match: LiveMapNodeIndex.Match, var chosen: LiveMapNodeIndex.Node?)

    private data class PlacedPoint(
        val coordinate: LatLng,
        val isUncertain: Boolean,
        val hopIndex: Int?,
        val skippedUnplaced: Boolean = false,
    )
}

enum class LiveMapConfidence {
    EXACT,
    FALLBACK,
    IMPLAUSIBLE,
    UNRESOLVED,
    ;

    val isUncertain: Boolean
        get() = this != EXACT
}

data class LiveMapRouteSignature(val hopHexes: List<String>, val originName: String?)

data class LiveMapRouteCacheKey(val indexVersion: Int, val anchor: LatLng?) {
    fun updated(indexVersion: Int, location: LatLng?): LiveMapRouteCacheKey {
        val nextAnchor = when {
            anchor != null && location != null -> {
                if (haversineMeters(anchor, location) <= ANCHOR_MOVEMENT_THRESHOLD_METERS) anchor else location
            }
            else -> location
        }
        return LiveMapRouteCacheKey(indexVersion = indexVersion, anchor = nextAnchor)
    }

    companion object {
        const val ANCHOR_MOVEMENT_THRESHOLD_METERS = 250.0
    }
}

data class LiveMapRoute(val origin: Origin?, val hops: List<Hop>, val arrival: LatLng?, val segments: List<Segment>) {
    data class Hop(
        val hash: ByteArray,
        val publicKey: ByteArray?,
        val name: String?,
        val coordinate: LatLng?,
        val confidence: LiveMapConfidence,
        val candidateCount: Int,
        val isAhead: Boolean,
    ) {
        val hashHex: String get() = hash.toUppercaseHex()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Hop) return false
            return hashHex == other.hashHex &&
                publicKey.contentEqualsNullable(other.publicKey) &&
                name == other.name &&
                coordinate == other.coordinate &&
                confidence == other.confidence &&
                candidateCount == other.candidateCount &&
                isAhead == other.isAhead
        }

        override fun hashCode(): Int {
            var result = hashHex.hashCode()
            result = 31 * result + (publicKey?.contentHashCode() ?: 0)
            result = 31 * result + (name?.hashCode() ?: 0)
            result = 31 * result + (coordinate?.hashCode() ?: 0)
            result = 31 * result + confidence.hashCode()
            result = 31 * result + candidateCount
            result = 31 * result + isAhead.hashCode()
            return result
        }
    }

    data class Origin(val name: String, val coordinate: LatLng, val confidence: LiveMapConfidence)

    data class Segment(
        val kind: Kind,
        val from: LatLng,
        val to: LatLng,
        val isUncertain: Boolean,
        val fromHopIndex: Int?,
        val toHopIndex: Int?,
    ) {
        enum class Kind {
            TRAVELLED,
            HEARD,
            AHEAD,
        }

        val isDashed: Boolean
            get() = isUncertain || kind == Kind.AHEAD

        val lengthMeters: Double
            get() = haversineMeters(from, to)
    }

    data class Waypoint(val coordinate: LatLng, val hopIndex: Int?, val distanceMeters: Double)

    val signature: LiveMapRouteSignature
        get() = LiveMapRouteSignature(
            hopHexes = hops.map { it.hashHex },
            originName = origin?.name,
        )

    val travelSegments: List<Segment>
        get() = segments.filter { it.kind != Segment.Kind.AHEAD }

    val travelLengthMeters: Double
        get() = travelSegments.sumOf { it.lengthMeters }

    val hasDrawableGeometry: Boolean
        get() = segments.isNotEmpty()

    val travelWaypoints: List<Waypoint>
        get() {
            val active = travelSegments
            if (active.isEmpty()) return emptyList()
            val first = active.first()
            val result = ArrayList<Waypoint>(active.size + 1)
            result += Waypoint(coordinate = first.from, hopIndex = first.fromHopIndex, distanceMeters = 0.0)
            var cumulative = 0.0
            for (segment in active) {
                cumulative += segment.lengthMeters
                result += Waypoint(coordinate = segment.to, hopIndex = segment.toHopIndex, distanceMeters = cumulative)
            }
            return result
        }

    val coordinates: List<LatLng>
        get() {
            val list = ArrayList<LatLng>(segments.size * 2 + 1)
            origin?.coordinate?.let { list += it }
            for (segment in segments) {
                list += segment.from
                list += segment.to
            }
            arrival?.let { list += it }
            return list
        }

    companion object {
        val EMPTY = LiveMapRoute(origin = null, hops = emptyList(), arrival = null, segments = emptyList())

        fun coordinatesDistinctSpread(coordinates: List<LatLng>): Boolean {
            val first = coordinates.firstOrNull() ?: return false
            return coordinates.any { coord ->
                abs(coord.latitude - first.latitude) > COORD_EPSILON ||
                    abs(coord.longitude - first.longitude) > COORD_EPSILON
            }
        }

        private const val COORD_EPSILON = 1e-6
    }
}

private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean = when {
    this === other -> true
    this == null || other == null -> false
    else -> this.contentEquals(other)
}

data class LiveMapIndexKey(val radioID: Uuid?, val contactsVersion: Int)

class LiveMapNodeIndex private constructor(
    val repeaterPins: List<RepeaterPin>,
    private val repeaterSelectionsById: Map<String, RepeaterPin>,
    private val repeatersByPrefix: Map<String, List<Node>>,
    private val nodesByPrefix: Map<String, List<Node>>,
    private val nodesByPublicKeyHex: Map<String, Node>,
    val uniqueNodeNames: Map<String, String>,
) {
    data class Node(
        val publicKey: ByteArray,
        val publicKeyHex: String,
        val name: String,
        val coordinate: LatLng?,
        val lastAdvertTimestamp: Long,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Node) return false
            return publicKeyHex == other.publicKeyHex &&
                name == other.name &&
                coordinate == other.coordinate &&
                lastAdvertTimestamp == other.lastAdvertTimestamp
        }

        override fun hashCode(): Int {
            var result = publicKeyHex.hashCode()
            result = 31 * result + name.hashCode()
            result = 31 * result + (coordinate?.hashCode() ?: 0)
            result = 31 * result + lastAdvertTimestamp.hashCode()
            return result
        }
    }

    data class Match(val located: List<Node>, val isUnique: Boolean)

    data class RepeaterPin(
        val id: String,
        val publicKey: ByteArray,
        val publicKeyHex: String,
        val name: String,
        val coordinate: LatLng,
        val contact: ContactDto?,
        val discoveredNode: DiscoveredNodeRecord?,
    ) {
        val isContact: Boolean get() = contact != null

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is RepeaterPin) return false
            return id == other.id &&
                publicKeyHex == other.publicKeyHex &&
                name == other.name &&
                coordinate == other.coordinate &&
                isContact == other.isContact
        }

        override fun hashCode(): Int {
            var result = id.hashCode()
            result = 31 * result + publicKeyHex.hashCode()
            result = 31 * result + name.hashCode()
            result = 31 * result + coordinate.hashCode()
            result = 31 * result + isContact.hashCode()
            return result
        }
    }

    fun repeaters(matching: ByteArray): Match = match(matching, repeatersByPrefix)

    fun nodes(matching: ByteArray): Match = match(matching, nodesByPrefix)

    fun node(publicKey: ByteArray): Node? = nodesByPublicKeyHex[publicKey.toUppercaseHex()]

    fun repeaterPin(id: String): RepeaterPin? = repeaterSelectionsById[id]

    private fun match(prefix: ByteArray, buckets: Map<String, List<Node>>): Match {
        if (prefix.isEmpty()) return Match(located = emptyList(), isUnique = false)
        val bucketKey = prefix.copyOfRange(0, minOf(MAX_INDEXED_PREFIX_LENGTH, prefix.size)).toUppercaseHex()
        val bucket = buckets[bucketKey] ?: return Match(located = emptyList(), isUnique = false)
        val matching = if (prefix.size <= MAX_INDEXED_PREFIX_LENGTH) {
            bucket
        } else {
            bucket.filter { it.publicKey.matchesHopPrefix(prefix) }
        }
        return Match(
            located = matching.filter { it.coordinate != null },
            isUnique = matching.size == 1,
        )
    }

    companion object {
        const val MAX_INDEXED_PREFIX_LENGTH = 3

        val EMPTY: LiveMapNodeIndex = build(contacts = emptyList(), discoveredNodes = emptyList())

        fun build(
            directory: MeshNodeDirectory,
            contacts: List<ContactDto> = emptyList(),
            discoveredNodes: List<DiscoveredNodeRecord> = emptyList(),
        ): LiveMapNodeIndex {
            val pins = mutableListOf<RepeaterPin>()
            val pinsById = mutableMapOf<String, RepeaterPin>()
            val repeaters = mutableMapOf<String, MutableList<Node>>()
            val nodes = mutableMapOf<String, MutableList<Node>>()
            val byKey = mutableMapOf<String, Node>()
            val seenKeys = mutableSetOf<String>()
            val contactsByKey = contacts.associateBy { it.publicKey.toUppercaseHex() }
            val discoveredByKey = discoveredNodes.associateBy { it.publicKey.toUppercaseHex() }

            fun record(node: Node, isRepeater: Boolean, pinFactory: (LatLng) -> RepeaterPin) {
                if (!seenKeys.add(node.publicKeyHex)) return
                byKey[node.publicKeyHex] = node
                indexPrefixes(node, nodes)
                if (isRepeater) {
                    indexPrefixes(node, repeaters)
                    node.coordinate?.let { coord ->
                        val pin = pinFactory(coord)
                        if (pinsById[pin.id] == null) {
                            pinsById[pin.id] = pin
                            pins += pin
                        }
                    }
                }
            }

            for (entry in directory.entries) {
                val coordinate = entry.coordinate?.let { LatLng(it.latitude, it.longitude) }
                val keyHex = entry.publicKey.toUppercaseHex()
                val contact = contactsByKey[keyHex]
                val discovered = discoveredByKey[keyHex]
                val node = Node(
                    publicKey = entry.publicKey,
                    publicKeyHex = keyHex,
                    name = entry.displayName,
                    coordinate = coordinate,
                    lastAdvertTimestamp = entry.lastAdvertTimestamp,
                )
                val isRepeater = entry.nodeType == ContactNodeType.Repeater
                val pinId = when (entry.source) {
                    MeshNodeSource.SAVED_CONTACT, MeshNodeSource.MERGED ->
                        "contact:${entry.contactID?.value ?: contact?.id?.value ?: keyHex}"
                    MeshNodeSource.DISCOVERED_ONLY ->
                        "discovered:${entry.discoveredNodeID?.value ?: discovered?.id?.value ?: keyHex}"
                }
                record(node, isRepeater = isRepeater) { coord ->
                    RepeaterPin(
                        id = pinId,
                        publicKey = entry.publicKey,
                        publicKeyHex = keyHex,
                        name = entry.displayName,
                        coordinate = coord,
                        contact = contact,
                        discoveredNode = discovered,
                    )
                }
            }

            val uniqueNames = buildMap {
                for ((prefix, bucket) in nodes) {
                    if (bucket.size == 1) {
                        put(prefix, bucket.first().name)
                    }
                }
            }

            return LiveMapNodeIndex(
                repeaterPins = pins,
                repeaterSelectionsById = pinsById,
                repeatersByPrefix = repeaters,
                nodesByPrefix = nodes,
                nodesByPublicKeyHex = byKey,
                uniqueNodeNames = uniqueNames,
            )
        }

        fun build(contacts: List<ContactDto>, discoveredNodes: List<DiscoveredNodeRecord>): LiveMapNodeIndex {
            val pins = mutableListOf<RepeaterPin>()
            val pinsById = mutableMapOf<String, RepeaterPin>()
            val repeaters = mutableMapOf<String, MutableList<Node>>()
            val nodes = mutableMapOf<String, MutableList<Node>>()
            val byKey = mutableMapOf<String, Node>()
            val seenKeys = mutableSetOf<String>()

            fun record(node: Node, isRepeater: Boolean, pinFactory: (LatLng) -> RepeaterPin) {
                if (!seenKeys.add(node.publicKeyHex)) return
                byKey[node.publicKeyHex] = node
                indexPrefixes(node, nodes)
                if (isRepeater) {
                    indexPrefixes(node, repeaters)
                    node.coordinate?.let { coord ->
                        val pin = pinFactory(coord)
                        if (pinsById[pin.id] == null) {
                            pinsById[pin.id] = pin
                            pins += pin
                        }
                    }
                }
            }

            for (contact in contacts) {
                val coordinate = if (contact.hasLocation) LatLng(contact.latitude, contact.longitude) else null
                val keyHex = contact.publicKey.toUppercaseHex()
                val name = contact.displayName
                val node = Node(
                    publicKey = contact.publicKey,
                    publicKeyHex = keyHex,
                    name = name,
                    coordinate = coordinate,
                    lastAdvertTimestamp = contact.lastAdvertTimestamp,
                )
                record(node, isRepeater = contact.typeRawValue == ContactType.REPEATER.raw) { coord ->
                    RepeaterPin(
                        id = "contact:${contact.id.value}",
                        publicKey = contact.publicKey,
                        publicKeyHex = keyHex,
                        name = name,
                        coordinate = coord,
                        contact = contact,
                        discoveredNode = null,
                    )
                }
            }

            for (discovered in discoveredNodes) {
                val coordinate = if (discovered.hasLocation) LatLng(discovered.latitude, discovered.longitude) else null
                val keyHex = discovered.publicKey.toUppercaseHex()
                val node = Node(
                    publicKey = discovered.publicKey,
                    publicKeyHex = keyHex,
                    name = discovered.name,
                    coordinate = coordinate,
                    lastAdvertTimestamp = discovered.lastAdvertTimestamp,
                )
                record(node, isRepeater = discovered.typeRawValue == ContactType.REPEATER.raw) { coord ->
                    RepeaterPin(
                        id = "discovered:${discovered.id.value}",
                        publicKey = discovered.publicKey,
                        publicKeyHex = keyHex,
                        name = discovered.name,
                        coordinate = coord,
                        contact = null,
                        discoveredNode = discovered,
                    )
                }
            }

            val uniqueNames = buildMap {
                for ((prefix, bucket) in nodes) {
                    if (bucket.size == 1) {
                        put(prefix, bucket.first().name)
                    }
                }
            }

            return LiveMapNodeIndex(
                repeaterPins = pins,
                repeaterSelectionsById = pinsById,
                repeatersByPrefix = repeaters,
                nodesByPrefix = nodes,
                nodesByPublicKeyHex = byKey,
                uniqueNodeNames = uniqueNames,
            )
        }

        private fun indexPrefixes(node: Node, buckets: MutableMap<String, MutableList<Node>>) {
            val maxLen = minOf(MAX_INDEXED_PREFIX_LENGTH, node.publicKey.size)
            for (len in 1..maxLen) {
                val key = node.publicKey.copyOfRange(0, len).toUppercaseHex()
                buckets.getOrPut(key) { mutableListOf() } += node
            }
        }
    }
}
