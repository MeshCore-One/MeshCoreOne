package one.meshcore.trace

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import one.meshcore.backup.SavedTracePathDto
import one.meshcore.backup.TracePathRunDto
import one.meshcore.core.resources.R
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.metricChartXTicks
import one.meshcore.ui.metricChartYTicks

fun savedPathDetailXFractions(dates: List<Double>): List<Double> {
    if (dates.isEmpty()) return emptyList()
    val start = dates.min()
    val end = dates.max()
    val span = end - start
    return if (span <= 0.0) {
        List(dates.size) { 0.0 }
    } else {
        dates.map { ((it - start) / span).coerceIn(0.0, 1.0) }
    }
}

fun savedPathDetailPoints(runs: List<TracePathRunDto>, width: Double, height: Double): List<SparklinePoint> {
    if (runs.isEmpty()) return emptyList()
    val xs = savedPathDetailXFractions(runs.map { it.date })
    val rtts = runs.map { it.roundTripMs.toDouble() }
    val min = rtts.min()
    val max = rtts.max()
    val span = max - min
    return runs.indices.map { index ->
        val y = if (span > 0.0) height - (rtts[index] - min) / span * height else height / 2.0
        SparklinePoint(x = xs[index] * width, y = y)
    }
}

fun savedPathDetailXTickFractions(dates: List<Double>): List<Double> {
    if (dates.isEmpty()) return emptyList()
    return metricChartXTicks(dates.min(), dates.max())
}

fun savedPathDetailRttTicks(roundTripsMs: List<Int>): List<Double> {
    if (roundTripsMs.isEmpty()) return emptyList()
    return metricChartYTicks(roundTripsMs.min().toDouble(), roundTripsMs.max().toDouble())
}

enum class SavedPathHealth {
    HEALTHY,
    DEGRADED,
    POOR,
}

const val HEALTHY_SUCCESS_RATE: Int = 90

const val DEGRADED_SUCCESS_RATE: Int = 50

fun savedPathHealth(successRate: Int): SavedPathHealth = when {
    successRate >= HEALTHY_SUCCESS_RATE -> SavedPathHealth.HEALTHY
    successRate >= DEGRADED_SUCCESS_RATE -> SavedPathHealth.DEGRADED
    else -> SavedPathHealth.POOR
}

@StringRes fun SavedPathHealth.wordResource(): Int = when (this) {
    SavedPathHealth.HEALTHY -> R.string.contacts_saved_paths_health_healthy
    SavedPathHealth.DEGRADED -> R.string.contacts_saved_paths_health_degraded
    SavedPathHealth.POOR -> R.string.contacts_saved_paths_health_poor
}

@Composable
fun savedPathHealthLabel(path: SavedTracePathDto): String {
    val rate = path.successRate
    val word = stringResource(savedPathHealth(rate).wordResource())
    return formatTemplate(stringResource(R.string.contacts_saved_paths_health_label), listOf(word, rate))
}

enum class SparklineTrend {
    INCREASING,
    DECREASING,
    STABLE,
}

const val TREND_THRESHOLD_MS: Int = 50

fun sparklineTrend(rtts: List<Int>): SparklineTrend {
    if (rtts.size < 2) return SparklineTrend.STABLE
    val half = rtts.size / 2
    val older = rtts.take(half).sumOf { it.toLong() } / half
    val newer = rtts.takeLast(half).sumOf { it.toLong() } / half
    return when {
        newer > older + TREND_THRESHOLD_MS -> SparklineTrend.INCREASING
        newer < older - TREND_THRESHOLD_MS -> SparklineTrend.DECREASING
        else -> SparklineTrend.STABLE
    }
}

@StringRes fun SparklineTrend.wordResource(): Int = when (this) {
    SparklineTrend.INCREASING -> R.string.contacts_saved_paths_trend_increasing
    SparklineTrend.DECREASING -> R.string.contacts_saved_paths_trend_decreasing
    SparklineTrend.STABLE -> R.string.contacts_saved_paths_trend_stable
}

@Composable
fun sparklineDescription(rtts: List<Int>): String {
    val average = meanRoundTripMs(rtts) ?: return stringResource(R.string.contacts_saved_paths_no_response_data)
    val trend = stringResource(sparklineTrend(rtts).wordResource())
    return formatTemplate(
        stringResource(R.string.contacts_saved_paths_response_times),
        listOf(average, trend),
    )
}
