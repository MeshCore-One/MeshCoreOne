package one.meshcore.tools.ui

import one.meshcore.tools.NoiseFloorQuality
import one.meshcore.tools.NoiseFloorReading
import one.meshcore.tools.noiseFloorChartDomain
import one.meshcore.ui.SignalChromeRole
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

internal data class NoiseFloorChartPoint(val x: Double, val y: Double)

internal class NoiseFloorChartTimeAxis(val domain: ClosedFloatingPointRange<Double>) {
    fun tickValues(): List<Double> {
        if (domain.endInclusive < domain.start) return emptyList()
        val first = ceil(domain.start).toInt()
        val last = floor(domain.endInclusive).toInt()
        if (first > last) return emptyList()
        return (first..last).map { it.toDouble() }
    }

    fun computeOffset(value: Double): Float {
        val span = domain.endInclusive - domain.start
        if (span <= 0.0) return 0f
        return ((value - domain.start) / span).toFloat()
    }
}

internal fun noiseFloorChartSeries(readings: List<NoiseFloorReading>, startEpochMs: Long): List<NoiseFloorChartPoint> =
    readings.map {
        NoiseFloorChartPoint(
            x = (it.timestampEpochMs.toDouble() - startEpochMs.toDouble()) / MILLIS_PER_MINUTE,
            y = it.noiseFloor.toDouble(),
        )
    }

internal fun noiseFloorChartMinuteDomain(
    readings: List<NoiseFloorReading>,
    startEpochMs: Long,
): ClosedFloatingPointRange<Double> {
    val domain = noiseFloorChartDomain(readings, startEpochMs)
    return (domain.start / MILLIS_PER_MINUTE)..(domain.endInclusive / MILLIS_PER_MINUTE)
}

private const val MILLIS_PER_MINUTE = 60_000.0

internal fun noiseFloorChartTimeAxis(domain: ClosedFloatingPointRange<Double>): NoiseFloorChartTimeAxis =
    NoiseFloorChartTimeAxis(domain)

internal fun noiseFloorChartLabelStride(
    axis: NoiseFloorChartTimeAxis,
    ticks: List<Double>,
    requiredWidth: Float,
    plotWidth: Int,
): Int {
    if (plotWidth <= 0) return MIN_LABEL_STRIDE
    val spacing = ticks.zipWithNext { left, right -> abs(axis.computeOffset(right) - axis.computeOffset(left)) }
        .minOrNull()?.times(plotWidth) ?: return MIN_LABEL_STRIDE
    if (spacing <= 0f) return MIN_LABEL_STRIDE
    return ceil(requiredWidth / spacing).toInt().coerceAtLeast(MIN_LABEL_STRIDE)
}

private const val MIN_LABEL_STRIDE = 1

internal fun noiseFloorQualityShowsBadge(quality: NoiseFloorQuality): Boolean = quality != NoiseFloorQuality.UNKNOWN

internal fun noiseFloorQualityBadgeTint(quality: NoiseFloorQuality): SignalChromeRole = when (quality) {
    NoiseFloorQuality.EXCELLENT, NoiseFloorQuality.GOOD -> SignalChromeRole.PRIMARY
    NoiseFloorQuality.FAIR -> SignalChromeRole.TERTIARY
    NoiseFloorQuality.POOR -> SignalChromeRole.ERROR
    NoiseFloorQuality.UNKNOWN -> SignalChromeRole.MUTED
}
