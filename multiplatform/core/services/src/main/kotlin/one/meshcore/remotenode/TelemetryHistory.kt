package one.meshcore.remotenode

import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.TelemetrySnapshotEntry
import one.meshcore.battery.BatteryOcv
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex

enum class HistoryTimeRange(private val spanDays: Int?) {
    WEEK(7),
    MONTH(30),
    THREE_MONTHS(90),
    ALL(null),
    ;

    fun startEpochSeconds(nowEpochSeconds: Double): Double? = spanDays?.let { nowEpochSeconds - it * SECONDS_PER_DAY }

    fun filter(snapshots: List<NodeStatusSnapshotDto>, nowEpochSeconds: Double): List<NodeStatusSnapshotDto> {
        val start = startEpochSeconds(nowEpochSeconds) ?: return snapshots
        return snapshots.filter { it.timestamp >= start }
    }

    companion object {
        val DEFAULT = MONTH
        private const val SECONDS_PER_DAY = 86_400.0
    }
}

data class TelemetryChartPoint(val id: Uuid, val timestampSeconds: Double, val value: Double)

data class TelemetryChartGroup(
    val key: String,
    val title: String,
    val sensorType: LPPSensorType?,
    val points: List<TelemetryChartPoint>,
) {
    val isMcuTemperature: Boolean
        get() = key.endsWith("-${LPPSensorType.TEMPERATURE.wireName}-mcu")
}

data class ChannelGroup(val channel: Int, val charts: List<TelemetryChartGroup>) {
    companion object {
        fun groups(
            snapshots: List<NodeStatusSnapshotDto>,
            system: MeasurementSystem = MeasurementSystem.METRIC,
        ): List<ChannelGroup> = groupConverted(snapshots) { type, value -> type.convertedValue(value, system) }

        fun groups(snapshots: List<NodeStatusSnapshotDto>, locale: TelemetryLocale): List<ChannelGroup> =
            groupConverted(snapshots) { type, value -> type.convertedValue(value, locale) }

        private fun groupConverted(
            snapshots: List<NodeStatusSnapshotDto>,
            convert: (LPPSensorType, Double) -> Double,
        ): List<ChannelGroup> {
            val byChannelType = linkedMapOf<Int, LinkedHashMap<String, MutableList<TelemetryChartPoint>>>()

            for (snapshot in snapshots) {
                val temperatureCountByChannel = mutableMapOf<Int, Int>()
                for (entry in snapshot.telemetryEntries.orEmpty()) {
                    val sensorType = LPPSensorType.fromName(entry.type)
                    val value = sensorType?.let { convert(it, entry.value) } ?: entry.value
                    val chartType = chartType(entry.channel, entry.type, sensorType, temperatureCountByChannel)
                    byChannelType
                        .getOrPut(entry.channel) { linkedMapOf() }
                        .getOrPut(chartType) { mutableListOf() }
                        .add(TelemetryChartPoint(snapshot.id, snapshot.timestamp, value))
                }
            }

            return byChannelType.keys.sorted().map { channel ->
                val charts = byChannelType.getValue(channel).entries
                    .map { (type, points) ->
                        val sensorType = LPPSensorType.fromName(type.removeSuffix("-mcu"))
                        TelemetryChartGroup(
                            key = "$channel-$type",
                            title = sensorType?.wireName ?: type,
                            sensorType = sensorType,
                            points = points,
                        )
                    }
                    .sortedWith(compareBy({ it.sensorType?.chartSortPriority ?: 1 }, { it.title }))
                ChannelGroup(channel = channel, charts = charts)
            }
        }

        private fun chartType(
            channel: Int,
            type: String,
            sensorType: LPPSensorType?,
            temperatureCountByChannel: MutableMap<Int, Int>,
        ): String {
            if (sensorType != LPPSensorType.TEMPERATURE) return type
            val seen = temperatureCountByChannel.getOrDefault(channel, 0)
            temperatureCountByChannel[channel] = seen + 1
            return if (seen > 0) "$type-mcu" else type
        }
    }
}

object TelemetryOverview {
    fun hasNeighborData(snapshots: List<NodeStatusSnapshotDto>): Boolean =
        snapshots.any { !it.neighborSnapshots.isNullOrEmpty() }

    fun showsNeighborCharts(showNeighbors: Boolean, hasNeighborData: Boolean): Boolean =
        showNeighbors && hasNeighborData

    fun showsNeighborsNotCaptured(showNeighbors: Boolean, hasNeighborData: Boolean): Boolean =
        showNeighbors && !hasNeighborData

    fun hasTelemetryData(snapshots: List<NodeStatusSnapshotDto>): Boolean =
        snapshots.any { !it.telemetryEntries.isNullOrEmpty() }

    fun hasRadioData(snapshots: List<NodeStatusSnapshotDto>): Boolean = snapshots.any { snapshot ->
        listOfNotNull(
            snapshot.batteryMillivolts, snapshot.lastSNR, snapshot.lastRSSI, snapshot.noiseFloor,
            snapshot.packetsSent, snapshot.packetsReceived, snapshot.receiveErrors,
            snapshot.sentDirect, snapshot.sentFlood, snapshot.receivedDirect, snapshot.receivedFlood,
            snapshot.directDuplicates, snapshot.floodDuplicates, snapshot.postedCount, snapshot.postPushCount,
        ).isNotEmpty()
    }
}

// Channel 0 is an internal firmware frame; TELEM_CHANNEL_SELF starts at 1.

private const val FILTERED_CHANNEL: Int = 0

fun List<LPPDataPoint>.displayablePoints(): List<LPPDataPoint> = filter { it.channel != FILTERED_CHANNEL }

fun List<LPPDataPoint>.hasMultipleChannels(): Boolean = displayablePoints().map { it.channel }.toSet().size > 1

fun List<LPPDataPoint>.groupedByChannel(): List<Pair<Int, List<LPPDataPoint>>> =
    displayablePoints().groupBy { it.channel }.toList().sortedBy { it.first }

fun isMcuTemperatureAt(index: Int, points: List<LPPDataPoint>): Boolean {
    val point = points.getOrNull(index) ?: return false
    return point.type == LPPSensorType.TEMPERATURE &&
        points.take(index).any {
            it.channel == point.channel && it.type == LPPSensorType.TEMPERATURE
        }
}

fun List<LPPDataPoint>.telemetrySnapshotEntries(): List<TelemetrySnapshotEntry> =
    displayablePoints().mapNotNull { point ->
        val numericValue = when (val value = point.value) {
            is LPPValue.FloatValue -> value.value
            is LPPValue.Integer -> value.value.toDouble()
            else -> null
        } ?: return@mapNotNull null
        TelemetrySnapshotEntry(channel = point.channel, type = point.type.wireName, value = numericValue)
    }

typealias TelemetryModes = one.meshcore.settings.TelemetryModes

data class TelemetryReading(val entries: List<TelemetrySnapshotEntry>, val location: NodeLocationFix?)

fun List<LPPDataPoint>.telemetryReadingOrNull(): TelemetryReading? {
    val entries = telemetrySnapshotEntries()
    val location = NodeLocationFix.primaryFix(this)
    if (entries.isEmpty() && location == null) return null
    return TelemetryReading(entries, location)
}

private const val MILLIVOLTS_PER_VOLT = 1000.0

fun voltageOcvPercent(point: LPPDataPoint, ocvValues: List<Int>): Int? {
    if (point.type != LPPSensorType.VOLTAGE) return null
    val volts = (point.value as? LPPValue.FloatValue)?.value ?: return null
    return BatteryOcv.percentage((volts * MILLIVOLTS_PER_VOLT).toInt(), ocvValues)
}

fun neighborSnrSeries(snapshots: List<NodeStatusSnapshotDto>, neighborPrefix: ByteArray): List<TelemetryChartPoint> =
    snapshots.mapNotNull { snapshot ->
        val match = snapshot.neighborSnapshots
            ?.firstOrNull { it.publicKeyPrefix.contentEquals(neighborPrefix) }
            ?: return@mapNotNull null
        TelemetryChartPoint(id = snapshot.id, timestampSeconds = snapshot.timestamp, value = match.snr)
    }

data class NeighborSnrChart(val prefix: ByteArray, val name: String, val points: List<TelemetryChartPoint>) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NeighborSnrChart) return false
        return name == other.name && points == other.points && prefix.contentEquals(other.prefix)
    }

    override fun hashCode(): Int = 31 * (31 * prefix.contentHashCode() + name.hashCode()) + points.hashCode()
}

fun neighborSnrCharts(
    snapshots: List<NodeStatusSnapshotDto>,
    nameResolver: (ByteArray) -> String? = { null },
): List<NeighborSnrChart> {
    val byPrefix = linkedMapOf<String, Pair<ByteArray, MutableList<TelemetryChartPoint>>>()
    for (snapshot in snapshots) {
        for (neighbor in snapshot.neighborSnapshots.orEmpty()) {
            val key = neighbor.publicKeyPrefix.toUppercaseHex()
            val bucket = byPrefix.getOrPut(key) {
                neighbor.publicKeyPrefix to mutableListOf()
            }
            bucket.second.add(
                TelemetryChartPoint(
                    id = snapshot.id,
                    timestampSeconds = snapshot.timestamp,
                    value = neighbor.snr,
                ),
            )
        }
    }
    return byPrefix.values
        .map { (prefix, points) ->
            NeighborSnrChart(
                prefix = prefix,
                name = nameResolver(prefix) ?: prefix.toUppercaseHex(),
                points = points,
            )
        }
        .sortedBy { it.name }
}

fun <T> statusHistorySnapshots(saved: List<T>, useDemo: Boolean, demo: () -> List<T>): List<T> = when {
    saved.isNotEmpty() -> saved
    useDemo -> demo()
    else -> emptyList()
}
