package one.meshcore.tools

import kotlin.math.abs
import kotlin.math.roundToLong

// Committed values must not re-seed the draft on keystroke, or typing "10" resets to "1.0".
data class LosNumericDraft(val text: String, val committed: Double) {
    fun typed(newText: String, isAcceptable: (Double) -> Boolean = { true }): LosNumericDraft {
        val parsed = parseLosNumber(newText)?.takeIf(isAcceptable) ?: return copy(text = newText)
        return LosNumericDraft(text = newText, committed = parsed)
    }

    fun synced(value: Double): LosNumericDraft = if (value == committed) this else forValue(value)

    companion object {
        fun forValue(value: Double): LosNumericDraft = LosNumericDraft(text = value.toString(), committed = value)
    }
}

fun parseLosNumber(text: String): Double? = text.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }

enum class RefractionPreset(val kFactor: Double) {
    NONE(1.0),

    STANDARD(4.0 / 3.0),

    DUCTING(4.0),
    ;

    companion object {
        fun forKFactor(kFactor: Double): RefractionPreset =
            entries.firstOrNull { abs(it.kFactor - kFactor) < TOLERANCE } ?: STANDARD

        private const val TOLERANCE = 0.001
    }
}

fun formatKFactor(kFactor: Double): String {
    val scaled = (kFactor * K_FACTOR_SCALE).roundToLong()
    val whole = scaled / K_FACTOR_SCALE
    val fraction = abs(scaled % K_FACTOR_SCALE).toString().padStart(K_FACTOR_DIGITS, '0')
    return "k=$whole.$fraction"
}

fun formatFrequencyMHz(megahertz: Double): String {
    val scaled = megahertz * TENTHS
    if (abs(scaled) >= Long.MAX_VALUE.toDouble()) return "$megahertz MHz"
    val rounded = scaled.roundToLong()
    val whole = rounded / TENTHS
    val tenth = abs(rounded % TENTHS)
    return if (tenth == 0L) "$whole MHz" else "$whole.$tenth MHz"
}

private const val TENTHS = 10L
private const val K_FACTOR_SCALE = 100L
private const val K_FACTOR_DIGITS = 2
