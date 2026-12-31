package one.meshcore.remotenode

import one.meshcore.backup.ContactDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.battery.OCVPreset
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.UserLocation
import one.meshcore.map.LatLng
import one.meshcore.map.LineStyle
import one.meshcore.map.MapCameraFit
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapFilterHost
import one.meshcore.map.MapFilterState
import one.meshcore.map.MapLine
import one.meshcore.map.MapPinIcon
import one.meshcore.map.MapPoint
import one.meshcore.map.MetricSnrBadgeFormatter
import one.meshcore.map.PinStyle
import one.meshcore.map.SnrBadgeFormatter
import one.meshcore.map.lineStyleForSnr
import one.meshcore.map.snrBadge
import one.meshcore.meshcore.Neighbour
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.remotenode.ui.NeighborPrefixResolver
import kotlin.math.roundToInt

data class NodeLocationReport(
    val pinId: String,
    val snapshotId: Uuid,
    val timestampSeconds: Double,
    val coordinate: LatLng,
    val altitude: Double?,
)

data class PlottedNodePath(
    val points: List<MapPoint>,
    val lines: List<MapLine>,
    val reports: Map<String, NodeLocationReport>,
)

object LocationPathMapBuilder {
    const val MAX_PINS = 60

    const val MAX_CONNECTED_INTERVAL_SECONDS = 60.0 * 60.0

    private const val TRAIL_OPACITY = 1.0
    private val DOT_PIN_STYLE = PinStyle.LOCATION_FIX
    private val HERO_PIN_STYLE = PinStyle.LOCATION_FIX_LATEST
    private val TRAIL_LINE_STYLE = LineStyle.LOCATION_TRAIL

    private data class Fix(val snapshot: NodeStatusSnapshotDto, val coordinate: LatLng)

    fun build(
        snapshots: List<NodeStatusSnapshotDto>,
        decimatePins: Boolean = true,
        newPinId: () -> String = { Uuid.random().value },
    ): PlottedNodePath {
        val fixes = snapshots.mapNotNull { snapshot ->
            snapshot.validCoordinate()?.let { Fix(snapshot, it) }
        }
        val reports = LinkedHashMap<String, NodeLocationReport>()
        fun makePin(fix: Fix, style: PinStyle, recencyBucket: Int? = null): MapPoint {
            val id = newPinId()
            reports[id] = NodeLocationReport(
                pinId = id,
                snapshotId = fix.snapshot.id,
                timestampSeconds = fix.snapshot.timestamp,
                coordinate = fix.coordinate,
                altitude = fix.snapshot.altitude,
            )
            return MapPoint(
                id = id,
                coordinate = fix.coordinate,
                pinStyle = style,
                label = null,
                isClusterable = false,
                hopIndex = recencyBucket,
            )
        }

        return when {
            fixes.isEmpty() -> PlottedNodePath(emptyList(), emptyList(), emptyMap())
            fixes.size < 2 -> PlottedNodePath(listOf(makePin(fixes[0], HERO_PIN_STYLE)), emptyList(), reports)
            else -> PlottedNodePath(pins(fixes, decimatePins, ::makePin), segments(fixes), reports)
        }
    }

    fun preview(
        snapshots: List<NodeStatusSnapshotDto>,
        showsFullPath: Boolean,
        newPinId: () -> String = { Uuid.random().value },
    ): PlottedNodePath {
        if (showsFullPath) return build(snapshots, decimatePins = true, newPinId = newPinId)
        val latest = snapshots.lastOrNull { it.validCoordinate() != null }
            ?: return PlottedNodePath(emptyList(), emptyList(), emptyMap())
        return build(listOf(latest), decimatePins = false, newPinId = newPinId)
    }

    fun latestFix(snapshots: List<NodeStatusSnapshotDto>): LatLng? {
        for (index in snapshots.indices.reversed()) {
            snapshots[index].validCoordinate()?.let { return it }
        }
        return null
    }

    private fun pins(fixes: List<Fix>, decimate: Boolean, makePin: (Fix, PinStyle, Int?) -> MapPoint): List<MapPoint> {
        val dotFixes = mutableListOf(fixes.first())
        val interior = fixes.subList(1, fixes.size - 1)
        if (interior.isNotEmpty()) {
            val step = if (decimate) {
                val interiorBudget = MAX_PINS - 2
                maxOf(1, (interior.size + interiorBudget - 1) / interiorBudget)
            } else {
                1
            }
            var index = 0
            while (index < interior.size) {
                dotFixes.add(interior[index])
                index += step
            }
        }
        val lastDot = dotFixes.size - 1
        val points = dotFixes
            .mapIndexed { position, fix -> makePin(fix, DOT_PIN_STYLE, recencyBucket(position, lastDot)) }
            .toMutableList()
        points.add(makePin(fixes.last(), HERO_PIN_STYLE, null))
        return points
    }

    private fun recencyBucket(position: Int, lastDot: Int): Int {
        if (lastDot <= 0) return 0
        val recency = position.toDouble() / lastDot.toDouble()
        return (recency * (MapPinIcon.RECENCY_BUCKET_COUNT - 1)).roundToInt()
    }

    private fun segments(fixes: List<Fix>): List<MapLine> {
        val lines = mutableListOf<MapLine>()
        var run = mutableListOf(fixes.first().coordinate)

        fun closeRun() {
            if (run.size < 2) return
            lines.add(
                MapLine(
                    id = "location-trail-${lines.size}",
                    coordinates = run.toList(),
                    style = TRAIL_LINE_STYLE,
                    opacity = TRAIL_OPACITY,
                ),
            )
        }

        for (index in 1 until fixes.size) {
            val gap = fixes[index].snapshot.timestamp - fixes[index - 1].snapshot.timestamp
            if (gap > MAX_CONNECTED_INTERVAL_SECONDS) {
                closeRun()
                run = mutableListOf(fixes[index].coordinate)
            } else {
                run.add(fixes[index].coordinate)
            }
        }
        closeRun()
        return lines
    }
}

object NeighborSnrMapBuilder {
    data class Plot(
        val points: List<MapPoint>,
        val lines: List<MapLine>,
        val region: MapCameraRegion?,
        val unplottable: List<UnplottableNeighbor>,
        val fit: MapCameraFit.Result? = null,
    )

    data class UnplottableNeighbor(
        val neighbor: Neighbour,
        val displayName: String,
        val reason: UnplottableReason,
        val matchKind: NodeNameMatchKind,
    )

    enum class UnplottableReason {
        UNRESOLVED,
        AMBIGUOUS,
        NO_LOCATION,
    }

    private const val LINE_OPACITY = 1.0

    data class Options(
        val discovered: List<DiscoveredNodeRecord> = emptyList(),
        val userLocation: UserLocation? = null,
        val filter: MapFilterState = MapFilterState(),
        val formatter: SnrBadgeFormatter = MetricSnrBadgeFormatter(),
        val keyDisplayByteCount: Int = NeighborPrefixResolver.MIN_KEY_DISPLAY_BYTE_COUNT,
    )

    fun build(
        target: RemoteAdminTargetDto,
        neighbors: List<Neighbour>,
        contacts: List<ContactDto>,
        options: Options = Options(),
    ): Plot {
        val sanitized = options.filter.sanitized(MapFilterHost.NEIGHBOR_SNR)
        val effectiveContacts = if (sanitized.favoritesOnly) {
            contacts.filter { it.isFavorite }
        } else {
            contacts
        }
        val effectiveDiscovered = if (sanitized.effectiveShowDiscovered) options.discovered else emptyList()
        val draft = PlotDraft(
            center = target.coordinate?.let { LatLng(it.latitude, it.longitude) },
            userLocation = options.userLocation,
        )
        val center = draft.center
        if (center != null) {
            draft.points += MapPoint(
                id = "neighbor-center-${target.id.value}",
                coordinate = center,
                pinStyle = PinStyle.REPEATER_RING_WHITE,
                label = target.name,
                isClusterable = true,
            )
        }
        neighbors.forEachIndexed { index, neighbor ->
            val resolved = NeighborPrefixResolver.resolveLocated(
                prefix = neighbor.publicKeyPrefix.toByteArray(),
                contacts = effectiveContacts,
                discovered = effectiveDiscovered,
                userLocation = options.userLocation,
            )
            draft.addNeighbor(
                NeighborPlot(
                    index = index,
                    neighbor = neighbor,
                    resolved = resolved,
                    center = center,
                    formatter = options.formatter,
                    keyDisplayByteCount = options.keyDisplayByteCount,
                ),
            )
        }
        return draft.toPlot()
    }

    private data class NeighborPlot(
        val index: Int,
        val neighbor: Neighbour,
        val resolved: NeighborPrefixResolver.ResolvedNeighbor?,
        val center: LatLng?,
        val formatter: SnrBadgeFormatter,
        val keyDisplayByteCount: Int,
    )

    private class PlotDraft(val center: LatLng?, val userLocation: UserLocation?) {
        val points = mutableListOf<MapPoint>()
        val lines = mutableListOf<MapLine>()
        val unplottable = mutableListOf<UnplottableNeighbor>()
        val neighborCoordinates = mutableListOf<LatLng>()

        fun addNeighbor(plot: NeighborPlot) {
            val resolved = plot.resolved
            if (resolved == null) {
                unplottable += UnplottableNeighbor(
                    neighbor = plot.neighbor,
                    displayName = NeighborPrefixResolver.fallbackName(
                        plot.neighbor.publicKeyPrefix.toByteArray(),
                        plot.keyDisplayByteCount,
                    ),
                    reason = UnplottableReason.UNRESOLVED,
                    matchKind = NodeNameMatchKind.UNRESOLVED,
                )
                return
            }
            if (resolved.matchKind != NodeNameMatchKind.EXACT) {
                unplottable += UnplottableNeighbor(
                    neighbor = plot.neighbor,
                    displayName = resolved.displayName,
                    reason = UnplottableReason.AMBIGUOUS,
                    matchKind = resolved.matchKind,
                )
                return
            }
            addExact(plot.index, plot.neighbor, resolved, plot.center, plot.formatter)
        }

        private fun addExact(
            index: Int,
            neighbor: Neighbour,
            resolved: NeighborPrefixResolver.ResolvedNeighbor,
            center: LatLng?,
            formatter: SnrBadgeFormatter,
        ) {
            val latitude = resolved.latitude
            val longitude = resolved.longitude
            if (latitude == null || longitude == null) {
                unplottable += UnplottableNeighbor(
                    neighbor = neighbor,
                    displayName = resolved.displayName,
                    reason = UnplottableReason.NO_LOCATION,
                    matchKind = resolved.matchKind,
                )
                return
            }
            val coordinate = LatLng(latitude, longitude)
            points += MapPoint(
                id = "neighbor-pin-$index",
                coordinate = coordinate,
                pinStyle = PinStyle.REPEATER,
                label = resolved.displayName,
                isClusterable = true,
            )
            neighborCoordinates += coordinate
            if (center == null) return
            lines += MapLine(
                id = "neighbor-line-$index",
                coordinates = listOf(center, coordinate),
                style = lineStyleForSnr(neighbor.snr),
                opacity = LINE_OPACITY,
                pathIndex = index,
            )
            points += snrBadge(
                id = "neighbor-badge-$index",
                from = center,
                to = coordinate,
                snr = neighbor.snr,
                formatter = formatter,
            )
        }

        fun toPlot(): Plot {
            val anchor = when {
                center != null -> MapCameraFit.AnchorMode.Pinned(center)
                userLocation != null -> MapCameraFit.AnchorMode.Soft(
                    LatLng(userLocation.latitude, userLocation.longitude),
                    includeInRegion = false,
                )
                else -> MapCameraFit.AnchorMode.None
            }
            val fit = MapCameraFit.fit(
                coordinates = neighborCoordinates,
                anchor = anchor,
                scope = MapCameraFit.Scope.DIRECT_NEIGHBOR,
            )
            return Plot(
                points = points,
                lines = lines,
                region = fit?.region,
                unplottable = disambiguatingUnresolved(unplottable),
                fit = fit,
            )
        }
    }

    private fun disambiguatingUnresolved(unplottable: List<UnplottableNeighbor>): List<UnplottableNeighbor> {
        val titleCounts = mutableMapOf<String, Int>()
        for (item in unplottable) {
            if (item.matchKind == NodeNameMatchKind.UNRESOLVED) {
                titleCounts[item.displayName] = (titleCounts[item.displayName] ?: 0) + 1
            }
        }
        if (titleCounts.values.none { it > 1 }) return unplottable
        return unplottable.map { item ->
            if (item.matchKind != NodeNameMatchKind.UNRESOLVED) return@map item
            if ((titleCounts[item.displayName] ?: 0) <= 1) return@map item
            item.copy(displayName = item.neighbor.publicKeyPrefix.toUppercaseHex())
        }
    }
}

data class RadioMetricSeries(
    val key: String,
    val points: List<TelemetryChartPoint>,
    val unit: String,
    val yAxisDomain: ClosedRange<Double>? = null,
)

data class RadioPacketOverlay(
    val key: String,
    val direct: List<TelemetryChartPoint>,
    val flood: List<TelemetryChartPoint>,
    val yAxisDomain: ClosedRange<Double>? = null,
) {
    val hasData: Boolean get() = direct.isNotEmpty() || flood.isNotEmpty()
}

object RadioMetricCharts {
    const val KEY_BATTERY = "battery"
    const val KEY_SNR = "snr"
    const val KEY_RSSI = "rssi"
    const val KEY_NOISE_FLOOR = "noiseFloor"
    const val KEY_POSTS_RECEIVED = "postsReceived"
    const val KEY_POSTS_PUSHED = "postsPushed"
    const val KEY_PACKETS_SENT = "packetsSent"
    const val KEY_PACKETS_RECEIVED = "packetsReceived"
    const val KEY_DUPLICATES = "duplicates"
    const val KEY_RECEIVE_ERRORS = "receiveErrors"

    const val UNIT_VOLTS = "V"
    const val UNIT_DB = "dB"
    const val UNIT_DBM = "dBm"
    const val UNIT_COUNT = ""

    private const val MILLIVOLTS_PER_VOLT = 1000.0

    const val VOLTAGE_DOMAIN_BUFFER_MV = 500

    private const val SHARED_DOMAIN_HEADROOM = 1.05

    fun singleSeries(
        snapshots: List<NodeStatusSnapshotDto>,
        ocvArray: List<Int> = OCVPreset.LI_ION.ocvArray,
    ): List<RadioMetricSeries> = buildList {
        val batteryPoints = snapshots.mapNotNull { s ->
            s.batteryMillivolts?.let {
                TelemetryChartPoint(s.id, s.timestamp, it / MILLIVOLTS_PER_VOLT)
            }
        }
        series(
            KEY_BATTERY,
            UNIT_VOLTS,
            batteryPoints,
            yAxisDomain = voltageChartDomain(ocvArray, batteryPoints),
        )?.let(::add)
        series(
            KEY_SNR,
            UNIT_DB,
            snapshots.mapNotNull { s ->
                s.lastSNR?.let { TelemetryChartPoint(s.id, s.timestamp, it) }
            },
        )?.let(::add)
        series(
            KEY_RSSI,
            UNIT_DBM,
            snapshots.mapNotNull { s ->
                s.lastRSSI?.let { TelemetryChartPoint(s.id, s.timestamp, it.toDouble()) }
            },
        )?.let(::add)
        series(
            KEY_NOISE_FLOOR,
            UNIT_DBM,
            snapshots.mapNotNull { s ->
                s.noiseFloor?.let { TelemetryChartPoint(s.id, s.timestamp, it.toDouble()) }
            },
        )?.let(::add)
        series(
            KEY_RECEIVE_ERRORS,
            UNIT_COUNT,
            longPoints(snapshots) { it.receiveErrors },
        )?.let(::add)
        series(
            KEY_POSTS_RECEIVED,
            UNIT_COUNT,
            snapshots.mapNotNull { s ->
                s.postedCount?.let { TelemetryChartPoint(s.id, s.timestamp, it.toDouble()) }
            },
        )?.let(::add)
        series(
            KEY_POSTS_PUSHED,
            UNIT_COUNT,
            snapshots.mapNotNull { s ->
                s.postPushCount?.let { TelemetryChartPoint(s.id, s.timestamp, it.toDouble()) }
            },
        )?.let(::add)
    }

    fun packetOverlays(snapshots: List<NodeStatusSnapshotDto>): List<RadioPacketOverlay> = listOf(
        packetOverlay(
            KEY_PACKETS_SENT,
            longPoints(snapshots) { it.sentDirect },
            longPoints(snapshots) { it.sentFlood },
        ),
        packetOverlay(
            KEY_PACKETS_RECEIVED,
            longPoints(snapshots) { it.receivedDirect },
            longPoints(snapshots) { it.receivedFlood },
        ),
        packetOverlay(
            KEY_DUPLICATES,
            longPoints(snapshots) { it.directDuplicates },
            longPoints(snapshots) { it.floodDuplicates },
        ),
    ).filter { it.hasData }

    fun sensorYAxisDomain(
        sensorType: LPPSensorType?,
        points: List<TelemetryChartPoint>,
        ocvArray: List<Int>,
    ): ClosedRange<Double>? = if (sensorType == LPPSensorType.VOLTAGE) voltageChartDomain(ocvArray, points) else null

    fun voltageChartDomain(
        ocvArray: List<Int>,
        dataPoints: List<TelemetryChartPoint> = emptyList(),
        bufferMV: Int = VOLTAGE_DOMAIN_BUFFER_MV,
    ): ClosedRange<Double>? {
        val ocvMin = ocvArray.minOrNull() ?: return null
        val ocvMax = ocvArray.maxOrNull() ?: return null
        val sampleValues = dataPoints.map { it.value }
        val lo = minOf(ocvMin / MILLIVOLTS_PER_VOLT, sampleValues.minOrNull() ?: Double.POSITIVE_INFINITY)
        val hi = maxOf(ocvMax / MILLIVOLTS_PER_VOLT, sampleValues.maxOrNull() ?: Double.NEGATIVE_INFINITY)
        val buffer = bufferMV / MILLIVOLTS_PER_VOLT
        return maxOf(0.0, lo - buffer)..(hi + buffer)
    }

    fun sharedDomain(arrays: List<List<TelemetryChartPoint>>): ClosedRange<Double>? {
        val maxVal = arrays.asSequence().flatten().maxOfOrNull { it.value }
        if (maxVal == null || maxVal <= 0.0) return null
        return 0.0..(maxVal * SHARED_DOMAIN_HEADROOM)
    }

    private fun packetOverlay(
        key: String,
        direct: List<TelemetryChartPoint>,
        flood: List<TelemetryChartPoint>,
    ): RadioPacketOverlay = RadioPacketOverlay(key, direct, flood, yAxisDomain = sharedDomain(listOf(direct, flood)))

    private fun series(
        key: String,
        unit: String,
        points: List<TelemetryChartPoint>,
        yAxisDomain: ClosedRange<Double>? = null,
    ): RadioMetricSeries? = if (points.isEmpty()) null else RadioMetricSeries(key, points, unit, yAxisDomain)

    private fun longPoints(
        snapshots: List<NodeStatusSnapshotDto>,
        selector: (NodeStatusSnapshotDto) -> Long?,
    ): List<TelemetryChartPoint> = snapshots.mapNotNull { s ->
        selector(s)?.let { TelemetryChartPoint(s.id, s.timestamp, it.toDouble()) }
    }
}
