package one.meshcore.chat.pathdetail

import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessageRepeatDto
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.chat.hopCount
import one.meshcore.chat.pathHops
import one.meshcore.chat.pathString
import one.meshcore.chat.pathStringForClipboard
import one.meshcore.map.LatLng
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapLine
import one.meshcore.map.MapPoint
import one.meshcore.map.MetricSnrBadgeFormatter
import one.meshcore.map.PinStyle
import one.meshcore.map.SnrBadgeFormatter
import one.meshcore.map.boundingRegion
import one.meshcore.map.lineStyleForSnr
import one.meshcore.map.snrBadge
import one.meshcore.map.totalDistanceMeters
import one.meshcore.model.MessageDirection
import one.meshcore.model.Uuid

sealed interface PathHopType {
    data object Sender : PathHopType

    data class Intermediate(val number: Int) : PathHopType

    data object Receiver : PathHopType
}

data class PathHopRow(
    val type: PathHopType,
    val nodeName: String?,
    val nodeID: String?,
    val snr: Double?,
    val location: LatLng? = null,
    val matchKind: NodeNameMatchKind = NodeNameMatchKind.EXACT,
    val rssi: Int? = null,
)

data class MessagePathResolution(
    val senderName: String?,
    val senderNodeID: String?,
    val receiverName: String?,
    val resolveRepeaterName: (ByteArray) -> String?,
    val senderLocation: LatLng? = null,
    val receiverLocation: LatLng? = null,
    val resolveRepeaterLocation: (ByteArray) -> LatLng? = { null },
    val resolveRepeaterMatchKind: (ByteArray) -> NodeNameMatchKind = { NodeNameMatchKind.EXACT },
    val senderMatchKind: NodeNameMatchKind = NodeNameMatchKind.EXACT,
)

data class MessagePathDisplay(
    val available: Boolean,
    val rows: List<PathHopRow>,
    val hasIntermediateHops: Boolean,
    val pathString: String,
    val pathStringForClipboard: String,
    val suppressPathMap: Boolean = false,
) {
    val hopCount: Int
        get() = rows.count { it.type is PathHopType.Intermediate }

    val mapHopCount: Int?
        get() = if (suppressPathMap) null else hopCount

    companion object {
        fun build(
            message: MessageDto,
            resolution: MessagePathResolution,
            receiverRssi: Int? = null,
        ): MessagePathDisplay = buildFromFacts(
            nodes = message.pathNodes,
            decodedHops = message.hopCount,
            hops = message.pathHops,
            pathString = message.pathString,
            pathStringForClipboard = message.pathStringForClipboard,
            snr = message.snr,
            receiverRssi = receiverRssi,
            resolution = resolution,
        )

        fun build(arrival: MessagePathArrival, resolution: MessagePathResolution): MessagePathDisplay = buildFromFacts(
            nodes = arrival.pathNodes,
            decodedHops = arrival.hopCount,
            hops = arrival.pathHops,
            pathString = arrival.pathString,
            pathStringForClipboard = arrival.pathStringForClipboard,
            snr = arrival.snr,
            receiverRssi = arrival.rssi,
            resolution = resolution,
        )

        private fun buildFromFacts(
            nodes: ByteArray?,
            decodedHops: Int?,
            hops: List<PathHop>,
            pathString: String,
            pathStringForClipboard: String,
            snr: Double?,
            receiverRssi: Int?,
            resolution: MessagePathResolution,
        ): MessagePathDisplay {
            // Empty bytes with a decoded hop count of 0 are a real 0-hop path. Any other empty path is missing.
            if (nodes == null || (nodes.isEmpty() && decodedHops != 0)) {
                return MessagePathDisplay(
                    available = false,
                    rows = emptyList(),
                    hasIntermediateHops = false,
                    pathString = "",
                    pathStringForClipboard = "",
                    suppressPathMap = decodedHops == null,
                )
            }

            val rows = buildList {
                add(
                    PathHopRow(
                        PathHopType.Sender,
                        nodeName = resolution.senderName,
                        nodeID = resolution.senderNodeID,
                        snr = null,
                        location = resolution.senderLocation,
                        matchKind = resolution.senderMatchKind,
                    ),
                )
                hops.forEachIndexed { index, hop ->
                    add(
                        PathHopRow(
                            type = PathHopType.Intermediate(index + 1),
                            nodeName = resolution.resolveRepeaterName(hop.raw),
                            nodeID = hop.hex,
                            snr = null,
                            location = resolution.resolveRepeaterLocation(hop.raw),
                            matchKind = resolution.resolveRepeaterMatchKind(hop.raw),
                        ),
                    )
                }
                add(
                    PathHopRow(
                        PathHopType.Receiver,
                        nodeName = resolution.receiverName,
                        nodeID = null,
                        snr = snr,
                        location = resolution.receiverLocation,
                        rssi = receiverRssi,
                    ),
                )
            }

            return MessagePathDisplay(
                available = true,
                rows = rows,
                hasIntermediateHops = hops.isNotEmpty(),
                pathString = pathString,
                pathStringForClipboard = pathStringForClipboard,
                suppressPathMap = decodedHops == null,
            )
        }
    }
}

private const val DEFAULT_HASH_SIZE = 1
private const val PATH_HOP_SEPARATOR = " → "
private const val PATH_CLIPBOARD_SEPARATOR = ","

class MessagePathArrival constructor(facts: PathArrivalFacts) {
    val id: Uuid = facts.id
    val pathNodes: ByteArray = facts.pathNodes
    val pathLength: Int = facts.pathLength
    val snr: Double? = facts.snr
    val rssi: Int? = facts.rssi
    val receivedAt: Double = facts.receivedAt
    val isFirst: Boolean = facts.isFirst

    val hopCount: Int?
        get() = PathEncoding.decodePathLen(pathLength)?.hopCount

    val isZeroHop: Boolean
        get() = pathNodes.isEmpty() && hopCount == 0

    val isPathUnavailable: Boolean
        get() = pathNodes.isEmpty() && !isZeroHop

    val hashSize: Int
        get() = PathEncoding.decodePathLen(pathLength)?.hashSize ?: DEFAULT_HASH_SIZE

    val pathHops: List<PathHop>
        get() = PathEncoding.pathHops(pathNodes, hashSize)

    val pathString: String
        get() = pathHops.joinToString(PATH_HOP_SEPARATOR) { it.hex }

    val pathStringForClipboard: String
        get() = pathHops.joinToString(PATH_CLIPBOARD_SEPARATOR) { it.hex }
}

fun arrivalCapsuleTitle(
    hopCount: Int?,
    snrText: String?,
    singularHop: String,
    pluralHop: String,
    unavailable: String,
): String {
    val hopText = when (hopCount) {
        null -> null
        1 -> singularHop
        else -> pluralHop
    }
    if (snrText == null) return hopText ?: unavailable
    return if (hopText == null) snrText else "$hopText · $snrText"
}

object MessagePathArrivals {
    fun assemble(message: MessageDto, repeats: List<MessageRepeatDto>): List<MessagePathArrival> {
        val extras = repeats.sortedBy { it.receivedAt }.map { repeat ->
            MessagePathArrival(
                PathArrivalFacts(
                    id = repeat.id,
                    pathNodes = repeat.pathNodes,
                    pathLength = repeat.pathLength,
                    snr = repeat.snr,
                    rssi = repeat.rssi,
                    receivedAt = repeat.receivedAt,
                    isFirst = false,
                ),
            )
        }
        if (message.direction == MessageDirection.OUTGOING) return extras
        val first = MessagePathArrival(
            PathArrivalFacts(
                id = message.id,
                pathNodes = message.pathNodes ?: byteArrayOf(),
                pathLength = message.pathLength,
                snr = message.snr,
                rssi = message.rssi,
                receivedAt = message.createdAt,
                isFirst = true,
            ),
        )
        return listOf(first) + extras
    }

    fun arrivalCount(message: MessageDto): Int =
        message.heardRepeats + if (message.direction == MessageDirection.OUTGOING) 0 else 1

    fun selectedArrival(preferred: Uuid?, inList: List<MessagePathArrival>): MessagePathArrival? =
        preferred?.let { target -> inList.firstOrNull { it.id == target } } ?: inList.firstOrNull()

    fun resolvedSelection(preferred: Uuid?, arrivals: List<MessagePathArrival>): Uuid? =
        selectedArrival(preferred = preferred, inList = arrivals)?.id
}

data class PathArrivalFacts(
    val id: Uuid,
    val pathNodes: ByteArray,
    val pathLength: Int,
    val snr: Double?,
    val rssi: Int?,
    val receivedAt: Double,
    val isFirst: Boolean,
)

object MessagePathMapBuilder {
    data class Plot(
        val points: List<MapPoint>,
        val lines: List<MapLine>,
        val region: MapCameraRegion?,
        val totalPathDistanceMeters: Double? = null,
        val isDistanceIncomplete: Boolean = false,
    )

    private val empty = Plot(points = emptyList(), lines = emptyList(), region = null)

    fun build(
        display: MessagePathDisplay,
        formatter: SnrBadgeFormatter = MetricSnrBadgeFormatter(),
        lineOpacity: Double = DEFAULT_LINE_OPACITY,
    ): Plot {
        if (!display.available) return empty

        val located = display.rows.mapIndexedNotNull { index, row ->
            if (row.matchKind != NodeNameMatchKind.EXACT) return@mapIndexedNotNull null
            row.location?.let { LocatedRow(index = index, row = row, coordinate = it) }
        }
        if (located.isEmpty()) return empty

        val points = mutableListOf<MapPoint>()
        val lines = mutableListOf<MapLine>()
        val coordinates = mutableListOf<LatLng>()

        located.forEachIndexed { plotIndex, item ->
            points += MapPoint(
                id = "path-hop-${item.index}",
                coordinate = item.coordinate,
                pinStyle = pinStyle(item.row.type),
                label = item.row.nodeName,
                isClusterable = false,
                hopIndex = (item.row.type as? PathHopType.Intermediate)?.number,
            )
            coordinates += item.coordinate

            if (plotIndex == 0) return@forEachIndexed
            val previous = located[plotIndex - 1]
            val snr = item.row.snr
            val style = lineStyleForSnr(snr)
            lines += MapLine(
                id = "path-seg-${previous.index}-${item.index}",
                coordinates = listOf(previous.coordinate, item.coordinate),
                style = style,
                opacity = lineOpacity,
                pathIndex = previous.index,
            )
            if (snr != null) {
                points += snrBadge(
                    id = "path-badge-${item.index}",
                    from = previous.coordinate,
                    to = item.coordinate,
                    snr = snr,
                    formatter = formatter,
                )
            }
        }

        return Plot(
            points = points,
            lines = lines,
            region = coordinates.boundingRegion(paddingMultiplier = PATH_BOUNDS_PADDING_MULTIPLIER),
            totalPathDistanceMeters = totalDistanceMeters(coordinates),
            isDistanceIncomplete = located.size < display.rows.size,
        )
    }

    fun showsPathMap(plot: Plot, hopCount: Int?): Boolean {
        val hops = hopCount ?: return false
        val located = plot.points.filter { it.pinStyle != PinStyle.BADGE }
        val placedHopCount = located.count { it.pinStyle == PinStyle.REPEATER_HOP }
        val directContact = hops == 0 && located.isNotEmpty()
        val tracedHops = placedHopCount > 1 || (placedHopCount == 1 && !plot.isDistanceIncomplete)
        return directContact || (hops != 0 && tracedHops)
    }

    private fun pinStyle(type: PathHopType): PinStyle = when (type) {
        PathHopType.Sender -> PinStyle.POINT_A
        PathHopType.Receiver -> PinStyle.POINT_B
        is PathHopType.Intermediate -> PinStyle.REPEATER_HOP
    }

    private data class LocatedRow(val index: Int, val row: PathHopRow, val coordinate: LatLng)

    private const val DEFAULT_LINE_OPACITY = 1.0

    private const val PATH_BOUNDS_PADDING_MULTIPLIER = 2.5
}
