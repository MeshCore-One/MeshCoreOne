package one.meshcore.chart

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

private const val TWO_AND_HALF_STEP = 2.5
private const val FIVE_STEP = 5.0
private const val TEN_STEP = 10.0

fun niceAxisStep(range: Double, targetDivisions: Int, includeTwoAndHalf: Boolean = false): Double {
    if (!range.isFinite() || range <= 0.0 || targetDivisions <= 0) return 1.0
    val roughStep = range / targetDivisions
    val magnitude = TEN_STEP.pow(floor(log10(roughStep)))
    val normalized = roughStep / magnitude
    val niceNormalized = when {
        normalized <= 1.0 -> 1.0
        normalized <= 2.0 -> 2.0
        includeTwoAndHalf && normalized <= TWO_AND_HALF_STEP -> TWO_AND_HALF_STEP
        normalized <= FIVE_STEP -> FIVE_STEP
        else -> TEN_STEP
    }
    return niceNormalized * magnitude
}

fun linearAxisTicks(
    lower: Double,
    upper: Double,
    step: Double,
    epsilon: Double = 0.0,
    maxTicks: Int? = null,
): List<Double> {
    if (!lower.isFinite() || !upper.isFinite() || !step.isFinite()) return emptyList()
    if (step <= 0.0 || lower > upper) return emptyList()
    var current = ceil(lower / step - epsilon) * step
    val ticks = mutableListOf<Double>()
    while (current <= upper + epsilon && (maxTicks == null || ticks.size < maxTicks)) {
        ticks.add(current)
        current += step
    }
    return ticks
}
