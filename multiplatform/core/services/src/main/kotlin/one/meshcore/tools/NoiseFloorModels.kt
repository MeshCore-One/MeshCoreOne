package one.meshcore.tools

import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.runExceptionFallback

internal const val NOISE_CHART_WINDOW_MS = 300_000.0
const val NOISE_CHART_Y_MIN_DBM = -130.0
const val NOISE_CHART_Y_MAX_DBM = -60.0

fun noiseFloorChartDomain(readings: List<NoiseFloorReading>, startEpochMs: Long): ClosedFloatingPointRange<Double> {
    val latest = readings.lastOrNull()?.let { elapsedMillis(it, startEpochMs) }?.coerceAtLeast(0.0) ?: 0.0
    val end = maxOf(NOISE_CHART_WINDOW_MS, latest)
    return (end - NOISE_CHART_WINDOW_MS)..end
}

private fun elapsedMillis(reading: NoiseFloorReading, startEpochMs: Long): Double =
    reading.timestampEpochMs.toDouble() - startEpochMs.toDouble()

enum class NoiseFloorPaneKind {
    DISCONNECTED,
    COLLECTING,
    ERROR,
    CONTENT,
}

fun noiseFloorPaneKind(hasFetcher: Boolean, hasReading: Boolean, errorMessage: String?): NoiseFloorPaneKind = when {
    !hasFetcher -> NoiseFloorPaneKind.DISCONNECTED
    hasReading -> NoiseFloorPaneKind.CONTENT
    !errorMessage.isNullOrBlank() -> NoiseFloorPaneKind.ERROR
    else -> NoiseFloorPaneKind.COLLECTING
}

fun noiseFloorFetcher(
    isRadioReady: Boolean,
    fetchReading: (suspend () -> NoiseFloorReading?)?,
): (suspend () -> NoiseFloorReading?)? = if (isRadioReady) fetchReading else null

sealed interface NoiseFloorPoll {
    data class Sample(val reading: NoiseFloorReading) : NoiseFloorPoll

    data object Disconnected : NoiseFloorPoll

    data object ReadFailed : NoiseFloorPoll
}

suspend fun pollNoiseFloor(fetch: suspend () -> NoiseFloorReading?): NoiseFloorPoll =
    runExceptionFallback({ NoiseFloorPoll.ReadFailed }) {
        fetch()?.let { NoiseFloorPoll.Sample(it) } ?: NoiseFloorPoll.Disconnected
    }

data class NoiseFloorPollState(val readings: List<NoiseFloorReading>, val errorMessage: String?)

fun applyNoiseFloorPoll(
    poll: NoiseFloorPoll,
    readings: List<NoiseFloorReading>,
    disconnectedMessage: String,
    readFailedMessage: String,
): NoiseFloorPollState = when (poll) {
    is NoiseFloorPoll.Sample -> NoiseFloorPollState(appendNoiseFloorReading(readings, poll.reading), null)
    NoiseFloorPoll.Disconnected -> NoiseFloorPollState(readings, disconnectedMessage)
    NoiseFloorPoll.ReadFailed -> NoiseFloorPollState(readings, readFailedMessage)
}

enum class RxLogPathFraming {
    TRAVERSED,

    REMAINING,

    TRACE,
    ;

    fun hopHashes(entry: RxLogEntry): List<ByteArray> = when (this) {
        TRAVERSED, REMAINING -> entry.pathHopChunks()
        TRACE -> entry.traceTargetHashes().orEmpty()
    }

    fun clipboardPath(entry: RxLogEntry): String? {
        val hops = hopHashes(entry)
        if (hops.isEmpty()) return null
        return hops.joinToString(CLIPBOARD_SEPARATOR) { it.toUppercaseHex() }
    }

    companion object {
        private const val CLIPBOARD_SEPARATOR = ","

        fun from(entry: RxLogEntry): RxLogPathFraming = when {
            entry.payloadType == RxLogPayloadType.TRACE -> TRACE
            entry.isFlood || entry.payloadType == RxLogPayloadType.ADVERT -> TRAVERSED
            else -> REMAINING
        }
    }
}

data class NoiseFloorReading(
    val id: Uuid,
    val timestampEpochMs: Long,
    val noiseFloor: Int,
    val lastRssi: Int,
    val lastSnr: Double,
)

data class NoiseFloorStatistics(val min: Int, val max: Int, val average: Double)

enum class NoiseFloorQuality {
    EXCELLENT,
    GOOD,
    FAIR,
    POOR,
    UNKNOWN,
    ;

    companion object {
        fun from(noiseFloor: Int): NoiseFloorQuality = when {
            noiseFloor <= EXCELLENT_MAX -> EXCELLENT
            noiseFloor <= GOOD_MAX -> GOOD
            noiseFloor <= FAIR_MAX -> FAIR
            else -> POOR
        }

        private const val EXCELLENT_MAX = -100
        private const val GOOD_MAX = -90
        private const val FAIR_MAX = -80
    }
}

enum class NoiseFloorTrend {
    STABLE,
    INCREASING,
    DECREASING,
}

const val NOISE_FLOOR_MAX_READINGS: Int = 200
const val NOISE_FLOOR_POLL_INTERVAL_MS: Long = 1500L
private const val TREND_MIN_SAMPLES = 4
private const val TREND_DELTA_THRESHOLD = 3

fun noiseFloorStatistics(readings: List<NoiseFloorReading>): NoiseFloorStatistics? {
    if (readings.isEmpty()) return null
    val values = readings.map { it.noiseFloor }
    return NoiseFloorStatistics(
        min = values.min(),
        max = values.max(),
        average = values.sum().toDouble() / values.size,
    )
}

fun noiseFloorTrend(readings: List<NoiseFloorReading>): NoiseFloorTrend {
    if (readings.size < TREND_MIN_SAMPLES) return NoiseFloorTrend.STABLE
    val half = readings.size / 2
    val firstAvg = integerMean(readings.take(half))
    val secondAvg = integerMean(readings.takeLast(half))
    return when {
        secondAvg > firstAvg + TREND_DELTA_THRESHOLD -> NoiseFloorTrend.INCREASING
        secondAvg < firstAvg - TREND_DELTA_THRESHOLD -> NoiseFloorTrend.DECREASING
        else -> NoiseFloorTrend.STABLE
    }
}

private fun integerMean(readings: List<NoiseFloorReading>): Int {
    if (readings.isEmpty()) return 0
    return (readings.sumOf { it.noiseFloor.toLong() } / readings.size).toInt()
}

data class NoiseFloorChartSummary(
    val count: Int,
    val min: Int,
    val max: Int,
    val average: Int,
    val trend: NoiseFloorTrend,
)

fun noiseFloorChartSummary(readings: List<NoiseFloorReading>): NoiseFloorChartSummary? {
    val stats = noiseFloorStatistics(readings) ?: return null
    return NoiseFloorChartSummary(
        count = readings.size,
        min = stats.min,
        max = stats.max,
        average = stats.average.toInt(),
        trend = noiseFloorTrend(readings),
    )
}

fun appendNoiseFloorReading(
    readings: List<NoiseFloorReading>,
    reading: NoiseFloorReading,
    maxReadings: Int = NOISE_FLOOR_MAX_READINGS,
): List<NoiseFloorReading> = (readings + reading).takeLast(maxReadings)

fun newNoiseFloorReadingId(): Uuid = Uuid.random()

fun currentReadingAccessibilityLabel(noiseFloor: Int?, dbm: String, qualityLabel: String, noReading: String): String {
    val value = noiseFloor ?: return noReading
    return "$value $dbm, $qualityLabel"
}
