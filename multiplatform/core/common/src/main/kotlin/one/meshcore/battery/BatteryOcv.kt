package one.meshcore.battery

import one.meshcore.backup.ContactDto
import one.meshcore.meshcore.BatteryInfo
import kotlin.math.roundToInt

object BatteryOcv {
    private const val FULL_PERCENT = 100
    private const val EMPTY_PERCENT = 0
    private const val SEGMENT_SPAN_PERCENT = 10
    private const val LINEAR_MIN_VOLTS = 3.0
    private const val LINEAR_SPAN_VOLTS = 1.2
    private const val MV_PER_VOLT = 1000.0

    fun percentage(millivolts: Int, ocvArray: List<Int>): Int {
        if (ocvArray.size != OCVPreset.POINT_COUNT) {
            return linearPercentage(millivolts)
        }
        if (millivolts >= ocvArray[0]) return FULL_PERCENT
        if (millivolts <= ocvArray[OCVPreset.POINT_COUNT - 1]) return EMPTY_PERCENT
        for (index in 0 until OCVPreset.POINT_COUNT - 1) {
            val upperV = ocvArray[index]
            val lowerV = ocvArray[index + 1]
            if (millivolts >= lowerV) {
                val segment = (millivolts - lowerV).toDouble() / (upperV - lowerV).toDouble()
                val basePercent = (OCVPreset.POINT_COUNT - 2 - index) * SEGMENT_SPAN_PERCENT
                return basePercent + (segment * SEGMENT_SPAN_PERCENT).roundToInt()
            }
        }
        return EMPTY_PERCENT
    }

    fun percentage(info: BatteryInfo, ocvArray: List<Int>): Int = percentage(info.level, ocvArray)

    fun activeArray(presetName: String?, customArrayString: String?): List<Int> {
        val custom = parseCustomArray(customArrayString)
        if (presetName == OCVPreset.CUSTOM.rawValue && custom != null) {
            return custom
        }
        val preset = presetName?.let { OCVPreset.fromRaw(it) } ?: OCVPreset.LI_ION
        return when {
            preset == OCVPreset.CUSTOM && custom != null -> custom
            preset == OCVPreset.CUSTOM -> OCVPreset.LI_ION.ocvArray
            else -> preset.ocvArray
        }
    }

    fun activeArray(contact: ContactDto): List<Int> = activeArray(contact.ocvPreset, contact.customOCVArrayString)

    fun loadEditorState(presetName: String?, customArrayString: String?): OcvEditorState {
        val custom = parseCustomArray(customArrayString)
        if (presetName == OCVPreset.CUSTOM.rawValue && custom != null) {
            return OcvEditorState(preset = OCVPreset.CUSTOM, values = custom)
        }
        val preset = presetName?.let { OCVPreset.fromRaw(it) }
        return if (preset != null && preset != OCVPreset.CUSTOM) {
            OcvEditorState(preset = preset, values = preset.ocvArray)
        } else {
            OcvEditorState(preset = OCVPreset.LI_ION, values = OCVPreset.LI_ION.ocvArray)
        }
    }

    fun parseCustomArray(customArrayString: String?): List<Int>? {
        if (customArrayString.isNullOrBlank()) return null
        val parsed = customArrayString.split(',').mapNotNull { part ->
            part.trim().toIntOrNull()
        }
        return parsed.takeIf { it.size == OCVPreset.POINT_COUNT }
    }

    fun encodeCustomArray(values: List<Int>): String = values.joinToString(",")

    fun validationError(values: List<Int>): OcvCurveError? {
        val rangeError = values.mapIndexedNotNull { index, value ->
            if (value !in OCVPreset.VALID_MILLIVOLT_RANGE) {
                val percent = (OCVPreset.POINT_COUNT - 1 - index) * SEGMENT_SPAN_PERCENT
                OcvCurveError.OutOfRange(percent)
            } else {
                null
            }
        }.firstOrNull()
        val orderError = if (
            values.size != OCVPreset.POINT_COUNT ||
            values.zipWithNext().any { (current, next) -> current <= next }
        ) {
            OcvCurveError.NotDescending
        } else {
            null
        }
        return rangeError ?: orderError
    }

    private fun linearPercentage(millivolts: Int): Int {
        val volts = millivolts / MV_PER_VOLT
        val percent = ((volts - LINEAR_MIN_VOLTS) / LINEAR_SPAN_VOLTS) * FULL_PERCENT
        return percent.roundToInt().coerceIn(EMPTY_PERCENT, FULL_PERCENT)
    }
}

sealed interface OcvCurveError {
    data class OutOfRange(val percent: Int) : OcvCurveError

    data object NotDescending : OcvCurveError

    data object LoadFailed : OcvCurveError

    data object SaveNoContact : OcvCurveError

    data object SaveFailed : OcvCurveError
}

data class OcvEditorState(val preset: OCVPreset, val values: List<Int>)
