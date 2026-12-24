package one.meshcore.battery

import one.meshcore.model.Uuid
import kotlin.math.round
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

object BatteryOcvGrid {
    private const val SEGMENT_SPAN_PERCENT = 10

    fun fieldHasError(index: Int, values: List<Int>): Boolean {
        if (index !in values.indices) return true
        val value = values[index]
        val outOfRange = value !in OCVPreset.VALID_MILLIVOLT_RANGE
        val breaksPrev = index > 0 && values[index - 1] <= value
        val breaksNext = index < values.lastIndex && value <= values[index + 1]
        return outOfRange || breaksPrev || breaksNext
    }

    fun percentAtIndex(index: Int): Int = (OCVPreset.POINT_COUNT - 1 - index) * SEGMENT_SPAN_PERCENT
}

object BatteryRefreshCadence {
    val REFRESH_INTERVAL: Duration = 120.seconds
    val BACKGROUND_INTERVAL: Duration = 900.seconds

    fun isFetchOverdue(elapsedSinceLastSuccess: Duration?): Boolean =
        elapsedSinceLastSuccess == null || elapsedSinceLastSuccess >= BACKGROUND_INTERVAL
}

class LowBatteryAlertPolicy private constructor(val threshold: Int) {
    val thresholds: List<Int>
        get() = if (threshold == CRITICAL_FLOOR) listOf(CRITICAL_FLOOR) else listOf(threshold, CRITICAL_FLOOR)

    override fun equals(other: Any?): Boolean = other is LowBatteryAlertPolicy && threshold == other.threshold

    override fun hashCode(): Int = threshold

    override fun toString(): String = "LowBatteryAlertPolicy(threshold=$threshold)"

    companion object {
        const val CRITICAL_FLOOR: Int = 5
        const val MAXIMUM_THRESHOLD: Int = 30
        const val THRESHOLD_STEP: Int = 5
        const val DEFAULT_THRESHOLD: Int = 20
        const val REARM_HYSTERESIS: Int = 5
        private const val HALF_ROUND_FACTOR: Int = 2

        val ALLOWED_THRESHOLDS: List<Int> =
            (CRITICAL_FLOOR..MAXIMUM_THRESHOLD step THRESHOLD_STEP).toList()

        operator fun invoke(threshold: Int): LowBatteryAlertPolicy =
            LowBatteryAlertPolicy(normalizedThreshold(threshold))

        fun normalizedThreshold(value: Int): Int {
            val clamped = value.coerceIn(CRITICAL_FLOOR, MAXIMUM_THRESHOLD)
            val remainder = clamped % THRESHOLD_STEP
            if (remainder == 0) return clamped
            val roundedDown = clamped - remainder
            val rounded = if (remainder * HALF_ROUND_FACTOR >= THRESHOLD_STEP) {
                roundedDown + THRESHOLD_STEP
            } else {
                roundedDown
            }
            return rounded.coerceAtMost(MAXIMUM_THRESHOLD)
        }
    }
}

class LowBatteryAlertTracker {
    private val notified = mutableMapOf<Uuid, MutableSet<Int>>()

    fun rearmRecovered(percentage: Int, radioID: Uuid) {
        val armed = notified[radioID] ?: return
        armed.removeAll { percentage >= it + LowBatteryAlertPolicy.REARM_HYSTERESIS }
        if (armed.isEmpty()) notified.remove(radioID)
    }

    fun unnotifiedCrossedThresholds(percentage: Int, radioID: Uuid, policy: LowBatteryAlertPolicy): List<Int> {
        val already = notified[radioID].orEmpty()
        return policy.thresholds.filter { percentage <= it && it !in already }
    }

    fun markNotified(thresholds: List<Int>, radioID: Uuid) {
        if (thresholds.isEmpty()) return
        notified.getOrPut(radioID) { mutableSetOf() }.addAll(thresholds)
    }

    fun unmarkNotified(thresholds: List<Int>, radioID: Uuid) {
        val armed = notified[radioID] ?: return
        armed.removeAll(thresholds.toSet())
        if (armed.isEmpty()) notified.remove(radioID)
    }
}

data class BatteryCurveVertex(val xFraction: Double, val yFraction: Double, val volts: Double)

private const val PAD_MV = 100L
private const val MV_PER_TENTH = 100L
private const val MILLIVOLTS_PER_VOLT = 1000.0
private const val TENTHS_PER_VOLT = 10.0
private const val TENTHS_PER_HUNDREDTH = 10L
private const val HUNDREDTHS_PER_VOLT_INT = 100L
private const val HUNDREDTHS_PER_TENTH = 10
private const val FRACTION_PAD = 2
private const val EMPTY_MIN_VOLTS = 1.0
private const val EMPTY_MAX_VOLTS = 4.5
private const val EMPTY_MIN_HUNDREDTHS = 100L
private const val EMPTY_MAX_HUNDREDTHS = 450L
private const val PERCENT_SCALE = 100.0
private const val Y_MIDPOINT = 0.5
private const val X_TICK_COUNT = 5

fun batteryCurveYDomain(ocvMillivolts: List<Int>): ClosedFloatingPointRange<Double> {
    if (ocvMillivolts.isEmpty()) return EMPTY_MIN_VOLTS..EMPTY_MAX_VOLTS
    val minTenths = floorToTenths(ocvMillivolts.min().toLong() - PAD_MV)
    val maxTenths = ceilToTenths(ocvMillivolts.max().toLong() + PAD_MV)
    return (minTenths / TENTHS_PER_VOLT)..(maxTenths / TENTHS_PER_VOLT)
}

fun batteryCurveVertices(ocvMillivolts: List<Int>): List<BatteryCurveVertex> {
    if (ocvMillivolts.isEmpty()) return emptyList()
    val domain = batteryCurveYDomain(ocvMillivolts)
    val last = ocvMillivolts.lastIndex.toDouble()
    return ocvMillivolts.mapIndexed { index, millivolts ->
        val volts = millivolts / MILLIVOLTS_PER_VOLT
        val xFraction = if (last <= 0.0) 0.0 else (last - index) / last
        BatteryCurveVertex(
            xFraction = xFraction,
            yFraction = batteryCurveYFraction(volts, domain),
            volts = volts,
        )
    }.sortedBy { it.xFraction }
}

fun batteryCurveYFraction(volts: Double, domain: ClosedFloatingPointRange<Double>): Double {
    val span = domain.endInclusive - domain.start
    if (span <= 0.0) return Y_MIDPOINT
    return (volts - domain.start) / span
}

fun batteryCurveXTicks(): List<Double> {
    val divisions = X_TICK_COUNT - 1
    return List(X_TICK_COUNT) { index -> index.toDouble() / divisions.toDouble() }
}

fun batteryCurveYTickHundredths(ocvMillivolts: List<Int>): List<Long> {
    val minHundredths: Long
    val maxHundredths: Long
    if (ocvMillivolts.isEmpty()) {
        minHundredths = EMPTY_MIN_HUNDREDTHS
        maxHundredths = EMPTY_MAX_HUNDREDTHS
    } else {
        val minTenths = floorToTenths(ocvMillivolts.min().toLong() - PAD_MV)
        val maxTenths = ceilToTenths(ocvMillivolts.max().toLong() + PAD_MV)
        minHundredths = minTenths * TENTHS_PER_HUNDREDTH
        maxHundredths = maxTenths * TENTHS_PER_HUNDREDTH
    }
    if (maxHundredths == minHundredths) return listOf(minHundredths)
    return listOf(minHundredths, (minHundredths + maxHundredths) / 2, maxHundredths)
}

fun batteryPercentLabel(xFraction: Double): String = round(xFraction * PERCENT_SCALE).toInt().toString()

fun batteryVoltLabel(hundredths: Long): String {
    val negative = hundredths < 0
    val absolute = if (negative) -hundredths else hundredths
    val whole = absolute / HUNDREDTHS_PER_VOLT_INT
    val fraction = (absolute % HUNDREDTHS_PER_VOLT_INT).toInt()
    val body = if (fraction % HUNDREDTHS_PER_TENTH == 0) {
        "$whole.${fraction / HUNDREDTHS_PER_TENTH}"
    } else {
        "$whole.${fraction.toString().padStart(FRACTION_PAD, '0')}"
    }
    return if (negative) "-$body" else body
}

private fun floorToTenths(millivolts: Long): Long {
    val quotient = millivolts / MV_PER_TENTH
    val remainder = millivolts % MV_PER_TENTH
    return if (remainder != 0L && millivolts < 0L) quotient - 1 else quotient
}

private fun ceilToTenths(millivolts: Long): Long {
    val quotient = floorToTenths(millivolts)
    val remainder = millivolts - quotient * MV_PER_TENTH
    return if (remainder == 0L) quotient else quotient + 1
}

// Raw string values are the backup ocvPreset wire format; do not change without a migration.
enum class OCVPreset(val rawValue: String) {
    LI_ION("liIon"),
    LI_FE_PO4("liFePO4"),
    LEAD_ACID("leadAcid"),
    ALKALINE("alkaline"),
    NI_MH("niMH"),
    LTO("lto"),
    TRACKER_T1000_E("trackerT1000E"),
    HELTEC_POCKET_5000("heltecPocket5000"),
    HELTEC_POCKET_10000("heltecPocket10000"),
    SEEED_WIO_TRACKER("seeedWioTracker"),
    SEEED_SOLAR_NODE("seeedSolarNode"),
    R1_NEO("r1Neo"),
    WIS_MESH_TAG("wisMeshTag"),
    LILY_GO_T_BEAM_1W("lilyGoTBeam1W"),
    THINK_NODE_M6("thinkNodeM6"),
    THINK_NODE_M1("thinkNodeM1"),
    THINK_NODE_M5("thinkNodeM5"),
    THINK_NODE_M9("thinkNodeM9"),
    MUZI_BASE("muziBase"),
    MESH_TRACKER_X1("meshTrackerX1"),
    CUSTOM("custom"),
    ;

    val ocvArray: List<Int>
        get() = when (this) {
            LI_ION -> listOf(4190, 4050, 3990, 3890, 3800, 3720, 3630, 3530, 3420, 3300, 3100)
            LI_FE_PO4 -> listOf(3400, 3350, 3320, 3290, 3270, 3260, 3250, 3230, 3200, 3120, 3000)
            LEAD_ACID -> listOf(2120, 2090, 2070, 2050, 2030, 2010, 1990, 1980, 1970, 1960, 1950)
            ALKALINE -> listOf(1580, 1400, 1350, 1300, 1280, 1250, 1230, 1190, 1150, 1100, 1000)
            NI_MH -> listOf(1400, 1300, 1280, 1270, 1260, 1250, 1240, 1230, 1210, 1150, 1000)
            LTO -> listOf(2770, 2650, 2540, 2420, 2300, 2180, 2060, 1940, 1800, 1680, 1550)
            TRACKER_T1000_E -> listOf(4190, 4042, 3957, 3885, 3820, 3776, 3746, 3725, 3696, 3644, 3100)
            HELTEC_POCKET_5000 -> listOf(4300, 4240, 4120, 4000, 3888, 3800, 3740, 3698, 3655, 3580, 3400)
            HELTEC_POCKET_10000 -> listOf(4100, 4060, 3960, 3840, 3729, 3625, 3550, 3500, 3420, 3345, 3100)
            SEEED_WIO_TRACKER -> listOf(4200, 3876, 3826, 3763, 3713, 3660, 3573, 3485, 3422, 3359, 3300)
            SEEED_SOLAR_NODE -> listOf(4200, 3986, 3922, 3812, 3734, 3645, 3527, 3420, 3281, 3150, 2986)
            R1_NEO -> listOf(4120, 4020, 4000, 3940, 3870, 3820, 3750, 3630, 3550, 3450, 3100)
            WIS_MESH_TAG -> listOf(4160, 4020, 3940, 3870, 3810, 3760, 3740, 3720, 3680, 3620, 2990)
            LILY_GO_T_BEAM_1W -> listOf(7950, 7850, 7750, 7580, 7440, 7310, 7150, 7005, 6860, 6685, 6000)
            THINK_NODE_M6 -> listOf(4080, 3990, 3935, 3880, 3825, 3770, 3715, 3660, 3605, 3550, 3500)
            THINK_NODE_M1, THINK_NODE_M5 -> listOf(4200, 4077, 4028, 3946, 3873, 3807, 3734, 3652, 3562, 3464, 3300)
            THINK_NODE_M9 -> listOf(4200, 4080, 3980, 3920, 3870, 3820, 3790, 3750, 3700, 3600, 3100)
            MUZI_BASE -> listOf(4050, 4010, 3990, 3930, 3870, 3820, 3740, 3630, 3550, 3450, 3100)
            MESH_TRACKER_X1 -> listOf(4290, 4118, 4002, 3889, 3798, 3728, 3677, 3643, 3594, 3500, 3100)
            CUSTOM -> LI_ION.ocvArray
        }

    val displayName: String
        get() = when (this) {
            LI_ION -> "Li-Ion (Default)"
            LI_FE_PO4 -> "LiFePO4"
            LEAD_ACID -> "Lead Acid"
            ALKALINE -> "Alkaline"
            NI_MH -> "NiMH"
            LTO -> "LTO"
            TRACKER_T1000_E -> "Tracker T1000-E"
            HELTEC_POCKET_5000 -> "Heltec Pocket 5000"
            HELTEC_POCKET_10000 -> "Heltec Pocket 10000"
            SEEED_WIO_TRACKER -> "Seeed WIO Tracker"
            SEEED_SOLAR_NODE -> "Seeed Solar Node"
            R1_NEO -> "R1 Neo"
            WIS_MESH_TAG -> "WisMesh Tag"
            LILY_GO_T_BEAM_1W -> "LilyGo T-Beam 1W"
            THINK_NODE_M6 -> "ThinkNode M6"
            THINK_NODE_M1 -> "ThinkNode M1"
            THINK_NODE_M5 -> "ThinkNode M5"
            THINK_NODE_M9 -> "ThinkNode M9"
            MUZI_BASE -> "Muzi Base"
            MESH_TRACKER_X1 -> "MeshTracker X1"
            CUSTOM -> "Custom"
        }

    val category: OCVPresetCategory
        get() = when (this) {
            LI_ION, LI_FE_PO4, LEAD_ACID, ALKALINE, NI_MH, LTO -> OCVPresetCategory.BATTERY_CHEMISTRY
            else -> OCVPresetCategory.DEVICE_SPECIFIC
        }

    companion object {
        val VALID_MILLIVOLT_RANGE: IntRange = 1000..99999

        const val POINT_COUNT: Int = 11

        fun fromRaw(raw: String): OCVPreset? = entries.firstOrNull { it.rawValue == raw }

        fun presetForManufacturer(name: String): OCVPreset? = when (name) {
            "Seeed Tracker T1000-e", "Seeed Tracker T1000-E" -> TRACKER_T1000_E
            "Seeed Wio Tracker L1" -> SEEED_WIO_TRACKER
            "Seeed SenseCap Solar" -> SEEED_SOLAR_NODE
            "RAK WisMesh Tag" -> WIS_MESH_TAG
            "LilyGo T-Beam 1W" -> LILY_GO_T_BEAM_1W
            "Elecrow ThinkNode M6" -> THINK_NODE_M6
            "Elecrow ThinkNode-M1" -> THINK_NODE_M1
            "Elecrow ThinkNode M5" -> THINK_NODE_M5
            "Elecrow ThinkNode M9" -> THINK_NODE_M9
            "Muzi Base Uno", "Muzi Base Duo" -> MUZI_BASE
            "Seeed SenseCAP MeshTracker X1" -> MESH_TRACKER_X1
            else -> null
        }

        val batteryChemistryPresets: List<OCVPreset>
            get() = entries.filter { it.category == OCVPresetCategory.BATTERY_CHEMISTRY }

        val nodePresets: List<OCVPreset>
            get() = batteryChemistryPresets + SEEED_SOLAR_NODE

        val selectablePresets: List<OCVPreset>
            get() = entries.filter { it != CUSTOM }
    }
}

enum class OCVPresetCategory {
    BATTERY_CHEMISTRY,
    DEVICE_SPECIFIC,
}
