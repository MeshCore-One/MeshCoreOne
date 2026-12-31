package one.meshcore.trace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import one.meshcore.backup.ContactDto
import one.meshcore.contact.displayName
import one.meshcore.map.LatLng
import one.meshcore.map.LineStyle
import one.meshcore.map.MapFilterState
import one.meshcore.map.MapLine
import one.meshcore.map.MapPoint
import one.meshcore.map.MetricSnrBadgeFormatter
import one.meshcore.map.PinStyle
import one.meshcore.map.SnrBadgeFormatter
import one.meshcore.map.lineStyleForSnr
import one.meshcore.map.snrBadge
import one.meshcore.meshcore.TraceNode
import one.meshcore.meshcore.TraceObservation
import one.meshcore.meshcore.TraceSentInfo
import one.meshcore.model.TraceHopEntry
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.pathedit.DiscoveredNode
import one.meshcore.pathedit.HopResolution
import one.meshcore.pathedit.PathHop
import one.meshcore.remotenode.NodeLocationFix
import one.meshcore.tools.resolveNodeLocationByKey
import kotlin.random.Random

object TracePathMapBuilder {
    data class Plot(val points: List<MapPoint>, val lines: List<MapLine>)

    private val empty = Plot(points = emptyList(), lines = emptyList())

    fun buildFromResult(
        result: TraceResult,
        formatter: SnrBadgeFormatter = MetricSnrBadgeFormatter(),
        lineOpacity: Double = DEFAULT_LINE_OPACITY,
    ): Plot {
        if (!result.success) return empty

        val located = result.hops.mapIndexedNotNull { index, hop ->
            if (!hop.hasLocation) return@mapIndexedNotNull null
            val lat = hop.latitude ?: return@mapIndexedNotNull null
            val lon = hop.longitude ?: return@mapIndexedNotNull null
            LocatedHop(index = index, hop = hop, coordinate = LatLng(lat, lon))
        }
        if (located.isEmpty()) return empty

        val points = mutableListOf<MapPoint>()
        val lines = mutableListOf<MapLine>()

        located.forEachIndexed { plotIndex, item ->
            points += MapPoint(
                id = "trace-hop-${item.index}",
                coordinate = item.coordinate,
                pinStyle = hopPinStyle(item.hop),
                label = item.hop.resolvedName,
                isClusterable = false,
                hopIndex = if (item.hop.isStartNode) null else plotIndex,
            )

            if (plotIndex == 0) return@forEachIndexed
            val previous = located[plotIndex - 1]
            val isDirectHop = item.index == previous.index + 1
            val style = if (isDirectHop) lineStyleForSnr(item.hop.snr) else LineStyle.TRACE_UNTRACED
            lines += MapLine(
                id = "trace-seg-${previous.index}-${item.index}",
                coordinates = listOf(previous.coordinate, item.coordinate),
                style = style,
                opacity = lineOpacity,
                pathIndex = if (isDirectHop) previous.index else null,
            )
            if (isDirectHop && style != LineStyle.TRACE_UNTRACED) {
                points += snrBadge(
                    id = "trace-badge-${item.index}",
                    from = previous.coordinate,
                    to = item.coordinate,
                    snr = item.hop.snr,
                    formatter = formatter,
                )
            }
        }

        return Plot(
            points = points,
            lines = lines,
        )
    }

    fun applyResultStyles(
        lines: List<MapLine>,
        result: TraceResult,
        formatter: SnrBadgeFormatter = MetricSnrBadgeFormatter(),
    ): Plot {
        if (!result.success) return Plot(points = emptyList(), lines = lines)
        val badges = mutableListOf<MapPoint>()
        val styled = lines.map { line -> restyle(line, result, formatter, badges) }
        return Plot(points = badges, lines = styled)
    }

    fun displayedOverlay(
        result: TraceResult?,
        resultMatchesPath: Boolean,
        resultPlot: Plot?,
        candidates: Plot,
        formatter: SnrBadgeFormatter = MetricSnrBadgeFormatter(),
    ): Plot {
        val matching = result?.takeIf { it.success && resultMatchesPath }
        val painted = if (matching != null && candidates.lines.isNotEmpty()) {
            val styled = applyResultStyles(candidates.lines, matching, formatter)
            Plot(points = candidates.points + styled.points, lines = styled.lines)
        } else {
            null
        }
        return painted ?: resultPlot?.takeIf { matching != null } ?: candidates
    }

    private fun restyle(
        line: MapLine,
        result: TraceResult,
        formatter: SnrBadgeFormatter,
        badges: MutableList<MapPoint>,
    ): MapLine {
        val pathIndex = line.pathIndex ?: return line
        val hop = result.hops.getOrNull(pathIndex + RESULT_HOP_INDEX_OFFSET) ?: return line
        if (line.coordinates.size >= MIN_LINE_COORDINATES) {
            badges += snrBadge(
                id = "trace-badge-${pathIndex + RESULT_HOP_INDEX_OFFSET}",
                from = line.coordinates[0],
                to = line.coordinates[1],
                snr = hop.snr,
                formatter = formatter,
            )
        }
        return MapLine(
            id = line.id,
            coordinates = line.coordinates,
            style = lineStyleForSnr(hop.snr),
            opacity = line.opacity,
            pathIndex = pathIndex,
        )
    }

    private fun hopPinStyle(hop: TraceHop): PinStyle = when {
        hop.isStartNode || hop.isEndNode -> PinStyle.REPEATER_RING_WHITE
        else -> PinStyle.REPEATER_HOP
    }

    private data class LocatedHop(val index: Int, val hop: TraceHop, val coordinate: LatLng)

    private const val DEFAULT_LINE_OPACITY = 1.0
    private const val RESULT_HOP_INDEX_OFFSET = 1
    private const val MIN_LINE_COORDINATES = 2
}

data class RepeaterPathInfo(val inPath: Boolean, val hopIndex: Int?, val isLastHop: Boolean)

enum class RepeaterTapOutcome { ADDED, REMOVED, REJECTED_MIDDLE_HOP }

object TracePathHopSelection {
    fun pathState(
        hops: List<PathHop>,
        repeaters: List<ContactDto>,
        discovered: List<DiscoveredNode> = emptyList(),
    ): Map<Uuid, RepeaterPathInfo> {
        val indexByKey = mutableMapOf<List<Byte>, Int>()
        hops.forEachIndexed { index, hop ->
            val key = membershipKey(hop, repeaters, discovered)?.toList() ?: return@forEachIndexed
            indexByKey[key] = index
        }
        fun infoFor(publicKey: ByteArray): RepeaterPathInfo {
            val index = indexByKey[publicKey.toList()]
            return if (index != null) {
                RepeaterPathInfo(inPath = true, hopIndex = index + 1, isLastHop = index == hops.size - 1)
            } else {
                RepeaterPathInfo(inPath = false, hopIndex = null, isLastHop = false)
            }
        }
        val state = LinkedHashMap<Uuid, RepeaterPathInfo>(repeaters.size + discovered.size)
        repeaters.forEach { repeater -> state[repeater.id] = infoFor(repeater.publicKey) }
        discovered.forEach { node ->
            val info = infoFor(node.publicKey)
            if (info.inPath) state[node.id] = info
        }
        return state
    }

    fun handleTap(repeater: ContactDto, pathState: Map<Uuid, RepeaterPathInfo>): RepeaterTapOutcome =
        handleTap(repeater.id, pathState)

    fun handleTap(id: Uuid, pathState: Map<Uuid, RepeaterPathInfo>): RepeaterTapOutcome {
        val info = pathState[id]
        return when {
            info?.isLastHop == true -> RepeaterTapOutcome.REMOVED
            info?.inPath != true -> RepeaterTapOutcome.ADDED
            else -> RepeaterTapOutcome.REJECTED_MIDDLE_HOP
        }
    }
}

object TracePathCandidateMapBuilder {
    fun points(
        repeaters: List<ContactDto>,
        pathState: Map<Uuid, RepeaterPathInfo>,
        showLabels: Boolean,
    ): List<MapPoint> = repeaters.map { repeater ->
        pin(
            id = repeater.id,
            latitude = repeater.latitude,
            longitude = repeater.longitude,
            label = if (showLabels) repeater.displayName else null,
            info = pathState[repeater.id],
        )
    }

    fun discoveredPoints(
        nodes: List<DiscoveredNode>,
        pathState: Map<Uuid, RepeaterPathInfo>,
        showLabels: Boolean,
    ): List<MapPoint> = nodes.mapNotNull { node ->
        val loc = node.location ?: return@mapNotNull null
        pin(
            id = node.id,
            latitude = loc.latitude,
            longitude = loc.longitude,
            label = if (showLabels) node.name else null,
            info = pathState[node.id],
        )
    }

    data class IndexedHopCoordinate(val hopIndex: Int, val coordinate: LatLng)

    fun indexedHopCoordinates(
        hops: List<PathHop>,
        repeaters: List<ContactDto>,
        discovered: List<DiscoveredNode> = emptyList(),
        start: LatLng? = null,
    ): List<IndexedHopCoordinate> {
        val locatedHops = hops.mapIndexedNotNull { index, hop ->
            val key = membershipKey(hop, repeaters, discovered) ?: return@mapIndexedNotNull null
            val coord = resolveNodeLocationByKey(key, repeaters, discovered)
            coord?.let { IndexedHopCoordinate(hopIndex = index + 1, coordinate = it) }
        }
        return if (start != null) {
            listOf(IndexedHopCoordinate(hopIndex = 0, coordinate = start)) + locatedHops
        } else {
            locatedHops
        }
    }

    fun orderedHopCoordinates(
        hops: List<PathHop>,
        repeaters: List<ContactDto>,
        discovered: List<DiscoveredNode> = emptyList(),
        start: LatLng? = null,
    ): List<LatLng> = indexedHopCoordinates(hops, repeaters, discovered, start).map { it.coordinate }

    private fun pin(id: Uuid, latitude: Double, longitude: Double, label: String?, info: RepeaterPathInfo?): MapPoint =
        MapPoint(
            id = id.value,
            coordinate = LatLng(latitude, longitude),
            pinStyle = if (info?.inPath == true) PinStyle.REPEATER_RING_WHITE else PinStyle.REPEATER,
            label = label,
            isClusterable = true,
            hopIndex = info?.hopIndex,
        )

    fun indexedLines(hopCoordinates: List<IndexedHopCoordinate>): List<MapLine> =
        hopCoordinates.zipWithNext().map { (from, to) ->
            val isDirectHop = to.hopIndex == from.hopIndex + 1
            MapLine(
                id = "trace-edit-${from.hopIndex}-${to.hopIndex}",
                coordinates = listOf(from.coordinate, to.coordinate),
                style = LineStyle.TRACE_UNTRACED,
                opacity = DEFAULT_LINE_OPACITY,
                pathIndex = if (isDirectHop) from.hopIndex else null,
            )
        }

    fun lines(hopCoordinates: List<LatLng>): List<MapLine> = hopCoordinates.zipWithNext { from, to -> from to to }
        .mapIndexed { index, (from, to) ->
            MapLine(
                id = "trace-edit-$index",
                coordinates = listOf(from, to),
                style = LineStyle.TRACE_UNTRACED,
                opacity = DEFAULT_LINE_OPACITY,
                pathIndex = index,
            )
        }

    private const val DEFAULT_LINE_OPACITY = 1.0
}

private fun membershipKey(hop: PathHop, repeaters: List<ContactDto>, discovered: List<DiscoveredNode>): ByteArray? =
    hop.publicKey ?: hop.hashBytes.takeIf { it.isNotEmpty() }?.let { hash ->
        HopResolution.resolvePublicKey(hash, repeaters, discovered)
    }

object TracePathMapPinFilter {
    fun visibleContacts(
        candidates: List<ContactDto>,
        pathMemberIds: Set<Uuid>,
        filter: MapFilterState,
    ): List<ContactDto> {
        if (filter.favoritesOnly) {
            return candidates.filter { it.isFavorite || it.id in pathMemberIds }
        }
        return candidates
    }

    fun visibleDiscovered(
        discovered: List<DiscoveredNode>,
        contactKeys: Set<String>,
        pathMemberIds: Set<Uuid>,
        filter: MapFilterState,
    ): List<DiscoveredNode> {
        val pathMembers = discovered.filter { it.id in pathMemberIds && it.hasValidFix }
        if (filter.favoritesOnly || !filter.effectiveShowDiscovered) return pathMembers
        val byId = linkedMapOf<Uuid, DiscoveredNode>()
        for (node in discovered) {
            val listed = node.isRepeater &&
                node.hasValidFix &&
                node.publicKey.toUppercaseHex() !in contactKeys
            if (listed) byId[node.id] = node
        }
        for (member in pathMembers) {
            byId[member.id] = member
        }
        return byId.values.toList()
    }

    fun pathMemberIds(hops: List<PathHop>, contacts: List<ContactDto>, discovered: List<DiscoveredNode>): Set<Uuid> {
        val keys = hops.mapNotNull { hop -> hop.publicKey?.toUppercaseHex() }.toSet()
        if (keys.isEmpty()) return emptySet()
        val ids = mutableSetOf<Uuid>()
        contacts.forEach { contact ->
            if (contact.publicKey.toUppercaseHex() in keys) ids += contact.id
        }
        discovered.forEach { node ->
            if (node.publicKey.toUppercaseHex() in keys) ids += node.id
        }
        return ids
    }
}

internal val DiscoveredNode.hasValidFix: Boolean
    get() {
        val loc = location ?: return false
        return NodeLocationFix.isValidFix(loc.latitude, loc.longitude)
    }

private const val FALLBACK_HEX_PREFIX = 8

fun generateTracePathName(
    resolvedNames: List<String>,
    fallbackHex: String,
    prefix: (String) -> String,
    twoEndpoints: (String, String) -> String,
    multipleEndpoints: (String, String) -> String,
): String = when (resolvedNames.size) {
    0 -> prefix(fallbackHex.take(FALLBACK_HEX_PREFIX))
    1 -> resolvedNames[0]
    2 -> twoEndpoints(resolvedNames[0], resolvedNames[1])
    else -> multipleEndpoints(resolvedNames[0], resolvedNames[resolvedNames.size - 1])
}

@JvmName("buildTraceResultHopsFromEntries")
fun buildTraceResultHops(
    entries: List<TraceHopEntry>,
    deviceName: String,
    nameForHash: (ByteArray) -> String? = { null },
): List<TraceHop> {
    val hops = mutableListOf<TraceHop>()
    hops += TraceHop(
        hashBytes = null,
        resolvedName = deviceName,
        snr = 0.0,
        isStartNode = true,
        isEndNode = false,
    )
    var endSnr = 0.0
    for (entry in entries) {
        when (entry) {
            is TraceHopEntry.Intermediate -> {
                val hash = entry.hopHash
                endSnr = entry.snr
                hops += TraceHop(
                    hashBytes = hash,
                    resolvedName = hash?.let(nameForHash),
                    snr = entry.snr,
                    isStartNode = false,
                    isEndNode = false,
                )
            }
            is TraceHopEntry.LocalReceiverSnr -> {
                endSnr = entry.snr
            }
        }
    }
    hops += TraceHop(
        hashBytes = null,
        resolvedName = deviceName,
        snr = endSnr,
        isStartNode = false,
        isEndNode = true,
    )
    return hops
}

fun buildTraceResultHops(
    path: List<TraceNode>,
    deviceName: String,
    nameForHash: (ByteArray) -> String? = { null },
): List<TraceHop> = buildTraceResultHops(
    entries = path.map { node ->
        val hash = node.hashBytes
        if (hash != null) {
            TraceHopEntry.Intermediate(hash.toByteArray(), node.snr)
        } else {
            TraceHopEntry.LocalReceiverSnr(node.snr)
        }
    },
    deviceName = deviceName,
    nameForHash = nameForHash,
)

private const val FLOOD_MIN_MS = 5_000L
private const val FLOOD_DEFAULT_MS = 30_000L
private const val FLOOD_MAX_MS = 60_000L
private const val FLOOD_GRACE_MS = 8_000L
private const val FLOOD_SLACK_FACTOR = 1.2

fun sanitizedFloodTimeoutMs(suggestedTimeoutMs: Long): Long {
    if (suggestedTimeoutMs <= 0L) return FLOOD_DEFAULT_MS
    return (suggestedTimeoutMs * FLOOD_SLACK_FACTOR + FLOOD_GRACE_MS).toLong().coerceIn(FLOOD_MIN_MS, FLOOD_MAX_MS)
}

data class TracePathRequest(
    val pathBytes: ByteArray,
    val hashSize: Int,
    val flags: Int,
    val events: Flow<TraceObservation>,
    val sendTrace: suspend (tag: Long, flags: Int, path: ByteArray) -> TraceSentInfo,
    val deviceName: String,
    val failureMessages: TraceFailureMessages,
    val nowMs: () -> Long,
    val nameForHash: (ByteArray) -> String? = { null },
    val randomTag: () -> Long = { Random.nextLong(0, UInt.MAX_VALUE.toLong()) },
)

suspend fun runTracePath(request: TracePathRequest): TraceResult {
    if (request.pathBytes.isEmpty()) {
        return TraceResult.failure(request.failureMessages.noResponse, request.pathBytes, request.hashSize)
    }
    return try {
        TracePathWaiter(TracePathWaiter.Dependencies(events = { request.events }, radioId = { null })).run(request)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        TraceResult.failure(request.failureMessages.sendFailed, request.pathBytes, request.hashSize)
    }
}

data class TraceFailureMessages(val noResponse: String, val sendFailed: String)

data class TraceResult(
    val hops: List<TraceHop>,
    val durationMs: Int,
    val success: Boolean,
    val errorMessage: String?,
    val tracedPathBytes: ByteArray,
    val hashSize: Int,
) {
    val tracedPathString: String
        get() = chunkedHexPath(tracedPathBytes, hashSize)

    override fun equals(other: Any?): Boolean = this === other ||
        (
            other is TraceResult &&
                hops == other.hops &&
                durationMs == other.durationMs &&
                success == other.success &&
                errorMessage == other.errorMessage &&
                tracedPathBytes.contentEquals(other.tracedPathBytes) &&
                hashSize == other.hashSize
            )

    override fun hashCode(): Int {
        var result = hops.hashCode()
        result = 31 * result + durationMs
        result = 31 * result + success.hashCode()
        result = 31 * result + (errorMessage?.hashCode() ?: 0)
        result = 31 * result + tracedPathBytes.contentHashCode()
        result = 31 * result + hashSize
        return result
    }

    companion object {
        fun failure(message: String, attemptedPath: ByteArray, hashSize: Int): TraceResult = TraceResult(
            hops = emptyList(),
            durationMs = 0,
            success = false,
            errorMessage = message,
            tracedPathBytes = attemptedPath,
            hashSize = hashSize,
        )
    }
}
