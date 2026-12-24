package one.meshcore.trace

import one.meshcore.backup.SavedTracePathDto
import one.meshcore.backup.TracePathRunDto
import one.meshcore.map.LatLng
import one.meshcore.map.haversineMeters
import one.meshcore.model.toUppercaseHex
import one.meshcore.pathedit.PathHop

enum class RttTrend { INCREASED, DECREASED, UNCHANGED }

data class RttComparison(val diffMs: Int, val percentChange: Double, val trend: RttTrend)

fun rttComparison(currentMs: Int, previousMs: Int): RttComparison {
    val diff = currentMs - previousMs
    val pct = if (previousMs > 0) diff.toDouble() / previousMs * PERCENT_SCALE else 0.0
    val trend = when {
        diff > 0 -> RttTrend.INCREASED
        diff < 0 -> RttTrend.DECREASED
        else -> RttTrend.UNCHANGED
    }
    return RttComparison(diff, pct, trend)
}

data class SparklinePoint(val x: Double, val y: Double)

fun sparklinePoints(
    values: List<Int>,
    width: Double,
    height: Double,
    yMin: Double? = null,
    yMax: Double? = null,
): List<SparklinePoint> = sparklinePointsFromDoubles(values.map { it.toDouble() }, width, height, yMin, yMax)

fun sparklinePointsFromDoubles(
    values: List<Double>,
    width: Double,
    height: Double,
    yMin: Double? = null,
    yMax: Double? = null,
): List<SparklinePoint> {
    if (drawsFlatMidLine(values, yMin, yMax)) {
        val y = height / 2
        return listOf(SparklinePoint(0.0, y), SparklinePoint(width, y))
    }
    val min = yMin ?: values.min()
    val max = yMax ?: values.max()
    val stepX = width / maxOf(values.size - 1, 1)
    if (min < max) {
        val span = max - min
        return values.mapIndexed { index, value ->
            val y = height - (value - min) / span * height
            SparklinePoint(x = index * stepX, y = y)
        }
    }
    return values.mapIndexed { index, _ -> SparklinePoint(x = index * stepX, y = height / 2) }
}

private fun drawsFlatMidLine(values: List<Double>, yMin: Double?, yMax: Double?): Boolean {
    if (values.isEmpty()) return true
    return values.size == 1 && yMin == null && yMax == null
}

private const val PERCENT_SCALE = 100.0

data class TraceHop(
    val hashBytes: ByteArray?,
    val resolvedName: String?,
    val snr: Double,
    val isStartNode: Boolean,
    val isEndNode: Boolean,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val isAmbiguous: Boolean = false,
) {
    val hashDisplayString: String?
        get() = hashBytes?.toUppercaseHex()

    val hasLocation: Boolean
        get() {
            val lat = latitude ?: return false
            val lon = longitude ?: return false
            return lat != 0.0 || lon != 0.0
        }

    override fun equals(other: Any?): Boolean = this === other ||
        (
            other is TraceHop &&
                hashBytes.contentEqualsNullable(other.hashBytes) &&
                resolvedName == other.resolvedName &&
                snr == other.snr &&
                isStartNode == other.isStartNode &&
                isEndNode == other.isEndNode &&
                latitude == other.latitude &&
                longitude == other.longitude &&
                isAmbiguous == other.isAmbiguous
            )

    override fun hashCode(): Int {
        var result = hashBytes?.contentHashCode() ?: 0
        result = 31 * result + (resolvedName?.hashCode() ?: 0)
        result = 31 * result + snr.hashCode()
        result = 31 * result + isStartNode.hashCode()
        result = 31 * result + isEndNode.hashCode()
        result = 31 * result + (latitude?.hashCode() ?: 0)
        result = 31 * result + (longitude?.hashCode() ?: 0)
        result = 31 * result + isAmbiguous.hashCode()
        return result
    }
}

fun buildFullPathBytes(outbound: List<PathHop>, autoReturnPath: Boolean): ByteArray {
    if (outbound.isEmpty()) return ByteArray(0)
    val forward = outbound.map { it.hashBytes }
    val ordered = if (autoReturnPath) forward + forward.asReversed().drop(1) else forward
    return ordered.flattenBytes()
}

internal fun widenedHashBytes(source: ByteArray, hashSize: Int): ByteArray {
    val widened = ByteArray(hashSize)
    source.copyInto(widened, endIndex = minOf(hashSize, source.size))
    return widened
}

fun chunkedHexPath(bytes: ByteArray, hashSize: Int): String {
    if (bytes.isEmpty() || hashSize <= 0) return ""
    val groups = mutableListOf<String>()
    var start = 0
    while (start < bytes.size) {
        val end = minOf(start + hashSize, bytes.size)
        groups += bytes.copyOfRange(start, end).toUppercaseHex()
        start += hashSize
    }
    return groups.joinToString(separator = ",")
}

private fun List<ByteArray>.flattenBytes(): ByteArray {
    val total = sumOf { it.size }
    val out = ByteArray(total)
    var offset = 0
    for (chunk in this) {
        chunk.copyInto(out, offset)
        offset += chunk.size
    }
    return out
}

private const val MIN_HOPS_FOR_DISTANCE = 2

fun totalPathDistanceMeters(hops: List<TraceHop>): Double? {
    if (hops.size < MIN_HOPS_FOR_DISTANCE) return null

    distanceAlong(hops)?.let { return it }

    val intermediateOnly = hops.filter { !it.isStartNode && !it.isEndNode }
    return distanceAlong(intermediateOnly)
}

private fun distanceAlong(hops: List<TraceHop>): Double? {
    if (hops.size < MIN_HOPS_FOR_DISTANCE) return null
    val legs = hops.zipWithNext { current, next -> legMeters(current, next) }
    return if (legs.any { it == null }) null else legs.filterNotNull().sum()
}

private fun legMeters(current: TraceHop, next: TraceHop): Double? {
    val from = current.locationOrNull() ?: return null
    val to = next.locationOrNull() ?: return null
    return haversineMeters(from, to)
}

private fun TraceHop.locationOrNull(): LatLng? = when {
    !hasLocation -> null
    else -> latitude?.let { lat -> longitude?.let { lon -> LatLng(lat, lon) } }
}

fun repeatersWithoutLocation(hops: List<TraceHop>): List<String> = hops
    .filter { !it.isStartNode && !it.isEndNode && !it.hasLocation }
    .map { it.resolvedName ?: it.hashDisplayString ?: "?" }

fun isDistanceUsingDeviceLocationFallback(hops: List<TraceHop>): Boolean {
    if (totalPathDistanceMeters(hops) == null) return false
    val start = hops.firstOrNull() ?: return false
    val end = hops.lastOrNull() ?: return false
    return !start.hasLocation || !end.hasLocation
}

data class HopSnrStats(val avg: Double, val min: Double, val max: Double)

data class SavedPathLoad(val outbound: List<ByteArray>, val autoReturn: Boolean?)

fun savedPathLoad(fullPath: ByteArray, hashSize: Int): SavedPathLoad {
    if (fullPath.isEmpty() || hashSize <= 0) return SavedPathLoad(emptyList(), autoReturn = null)
    val hops = hashSlices(fullPath, hashSize)
    val outboundCount = autoReturnOutboundCount(hops)
    return if (outboundCount == null) {
        SavedPathLoad(hops, autoReturn = false)
    } else {
        SavedPathLoad(hops.take(outboundCount), autoReturn = true)
    }
}

private fun autoReturnOutboundCount(hops: List<ByteArray>): Int? {
    if (hops.isEmpty() || hops.size % 2 == 0) return null
    val outboundCount = (hops.size + 1) / 2
    val mirrored = hops.subList(0, outboundCount).asReversed().drop(1)
    val remainder = hops.subList(outboundCount, hops.size)
    val matches = remainder.size == mirrored.size &&
        remainder.indices.all { index -> remainder[index].contentEquals(mirrored[index]) }
    return if (matches) outboundCount else null
}

private fun hashSlices(fullPath: ByteArray, hashSize: Int): List<ByteArray> {
    val slices = mutableListOf<ByteArray>()
    var start = 0
    while (start < fullPath.size) {
        val end = minOf(start + hashSize, fullPath.size)
        slices += fullPath.copyOfRange(start, end)
        start += hashSize
    }
    return slices
}

const val FULL_SUCCESS_RATE: Int = 100

const val RECENT_RTT_LIMIT: Int = 10

val SavedTracePathDto.runCount: Int
    get() = runs.size

val SavedTracePathDto.lastRunDate: Double?
    get() = runs.maxOfOrNull { it.date }

fun meanRoundTripMs(rtts: List<Int>): Int? {
    if (rtts.isEmpty()) return null
    return (rtts.sumOf { it.toLong() } / rtts.size).toInt()
}

val SavedTracePathDto.averageRoundTripMs: Int?
    get() {
        val successful = runs.filter { it.success }
        if (successful.isEmpty()) return null
        return meanRoundTripMs(successful.map { it.roundTripMs })
    }

val SavedTracePathDto.bestRoundTripMs: Int?
    get() = runs.filter { it.success }.minOfOrNull { it.roundTripMs }

val SavedTracePathDto.successfulRunsOldestFirst: List<TracePathRunDto>
    get() = runs.filter { it.success }.sortedBy { it.date }

val SavedTracePathDto.runsNewestFirst: List<TracePathRunDto>
    get() = runs.sortedByDescending { it.date }

val SavedTracePathDto.successRate: Int
    get() {
        if (runs.isEmpty()) return FULL_SUCCESS_RATE
        val successful = runs.count { it.success }
        return (successful * FULL_SUCCESS_RATE) / runs.size
    }

val SavedTracePathDto.recentRTTs: List<Int>
    get() = runs.filter { it.success }
        .sortedByDescending { it.date }
        .take(RECENT_RTT_LIMIT)
        .reversed()
        .map { it.roundTripMs }

val SavedTracePathDto.pathHashBytes: List<Byte>
    get() = pathBytes.toList()

val SavedTracePathDto.previousSuccessfulRun: TracePathRunDto?
    get() {
        val successful = runs.filter { it.success }.sortedByDescending { it.date }
        return if (successful.size >= 2) successful[1] else null
    }

fun findMatchingSavedPath(paths: List<SavedTracePathDto>, fullPathBytes: ByteArray): SavedTracePathDto? =
    paths.filter { it.pathBytes.contentEquals(fullPathBytes) }
        .maxByOrNull { it.lastRunDate ?: it.createdDate }

fun savedPathDedupeKey(path: SavedTracePathDto): SavedPathDedupeKey =
    SavedPathDedupeKey(path.radioID.value, path.pathBytes.toList(), path.hashSize)

data class SavedPathDedupeKey(val radioID: String, val pathBytes: List<Byte>, val hashSize: Int)

fun successfulResults(results: List<TraceResult>): List<TraceResult> = results.filter { it.success }

fun successCount(results: List<TraceResult>): Int = successfulResults(results).size

fun averageRtt(results: List<TraceResult>): Int? {
    val rtts = successfulResults(results).map { it.durationMs }
    if (rtts.isEmpty()) return null
    return rtts.sum() / rtts.size
}

fun minRtt(results: List<TraceResult>): Int? = successfulResults(results).map { it.durationMs }.minOrNull()

fun maxRtt(results: List<TraceResult>): Int? = successfulResults(results).map { it.durationMs }.maxOrNull()

fun batchSuccessPercent(successCount: Int, batchSize: Int): Int =
    if (batchSize > 0) (successCount * HOP_PERCENT_SCALE) / batchSize else 0

private const val HOP_PERCENT_SCALE = 100

fun hopStats(results: List<TraceResult>, index: Int): HopSnrStats? {
    if (index <= 0) return null
    val snrValues = successfulResults(results).mapNotNull { result ->
        val hop = result.hops.getOrNull(index) ?: return@mapNotNull null
        if (hop.isStartNode) null else hop.snr
    }
    if (snrValues.isEmpty()) return null
    return HopSnrStats(
        avg = snrValues.sum() / snrValues.size,
        min = snrValues.min(),
        max = snrValues.max(),
    )
}

fun latestHopSnr(results: List<TraceResult>, index: Int): Double? {
    val latest = successfulResults(results).lastOrNull() ?: return null
    return latest.hops.getOrNull(index)?.snr
}
