package one.meshcore.battery

import one.meshcore.backup.ContactDto
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.model.Uuid
import one.meshcore.remotenode.FixedRoundingMode
import one.meshcore.remotenode.formatFixed
import uniffi.mc1_codecs.OcvCurveValidationError
import uniffi.mc1_codecs.OcvPresetInfo
import uniffi.mc1_ffi.activeOcvArray
import uniffi.mc1_ffi.allOcvPresetInfos
import uniffi.mc1_ffi.batteryTier
import uniffi.mc1_ffi.encodeCustomOcvArray
import uniffi.mc1_ffi.estimateBatteryPercent
import uniffi.mc1_ffi.evaluateLowBatteryAlerts
import uniffi.mc1_ffi.linearBatteryPercent
import uniffi.mc1_ffi.loadOcvEditorState
import uniffi.mc1_ffi.lowBatteryPolicyThresholds
import uniffi.mc1_ffi.normalizeLowBatteryThreshold
import uniffi.mc1_ffi.ocvFieldHasError
import uniffi.mc1_ffi.ocvPercentAtIndex
import uniffi.mc1_ffi.ocvPresetForManufacturer
import uniffi.mc1_ffi.ocvPresetInfo
import uniffi.mc1_ffi.ocvVoltageToPercent
import uniffi.mc1_ffi.parseCustomOcvArray
import uniffi.mc1_ffi.validateOcvCurve
import uniffi.mc1_codecs.BatteryTier as RustBatteryTier
import uniffi.mc1_codecs.LowBatteryAlertPolicy as RustLowBatteryAlertPolicy
import uniffi.mc1_codecs.OcvPreset as RustOcvPreset
import uniffi.mc1_codecs.OcvPresetCategory as RustOcvPresetCategory

object BatteryOcv {
    fun percentage(millivolts: Int, ocvArray: List<Int>): Int {
        val mv = millivolts.coerceAtLeast(0).toUInt()
        return estimateBatteryPercent(
            millivolts = mv,
            ocvMillivolts = ocvArray.map { it.coerceAtLeast(0).toUInt() },
        ).toInt()
    }

    fun percentage(info: BatteryInfo, ocvArray: List<Int>): Int = percentage(info.level, ocvArray)

    fun linearPercentage(millivolts: Int): Int =
        linearBatteryPercent(millivolts = millivolts.coerceAtLeast(0).toUInt()).toInt()

    fun ocvPercentage(millivolts: Int, ocvArray: List<Int>): Int = ocvVoltageToPercent(
        millivolts = millivolts.coerceAtLeast(0).toUInt(),
        ocvMillivolts = ocvArray.map { it.coerceAtLeast(0).toUInt() },
    ).toInt()

    fun activeArray(presetName: String?, customArrayString: String?): List<Int> =
        activeOcvArray(presetRaw = presetName, customArray = customArrayString).map(UInt::toInt)

    fun activeArray(contact: ContactDto): List<Int> = activeArray(contact.ocvPreset, contact.customOCVArrayString)

    fun loadEditorState(presetName: String?, customArrayString: String?): OcvEditorState {
        val state = loadOcvEditorState(presetRaw = presetName, customArray = customArrayString)
        return OcvEditorState(
            preset = OCVPreset.fromFfi(state.preset),
            values = state.values.map(UInt::toInt),
        )
    }

    fun parseCustomArray(customArrayString: String?): List<Int>? =
        customArrayString?.let { parseCustomOcvArray(it)?.map(UInt::toInt) }

    fun encodeCustomArray(values: List<Int>): String = encodeCustomOcvArray(values.map { it.coerceAtLeast(0).toUInt() })

    fun validationError(values: List<Int>): OcvCurveError? =
        validateOcvCurve(values.map { it.coerceAtLeast(0).toUInt() })?.let { error ->
            when (error) {
                is OcvCurveValidationError.OutOfRange -> OcvCurveError.OutOfRange(error.percent.toInt())
                OcvCurveValidationError.NotDescending -> OcvCurveError.NotDescending
            }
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

object BatteryOcvGrid {
    fun fieldHasError(index: Int, values: List<Int>): Boolean {
        if (index < 0) return true
        return ocvFieldHasError(
            index = index.toUInt(),
            values = values.map { it.coerceAtLeast(0).toUInt() },
        )
    }

    fun percentAtIndex(index: Int): Int {
        if (index < 0) return 0
        return ocvPercentAtIndex(index.toUInt())?.toInt() ?: 0
    }
}

object BatteryDisplay {
    private const val MIN_PERCENT = 0
    private const val MAX_PERCENT = 100
    private const val MIN_MILLIVOLTS = 0
    private const val MILLIVOLTS_PER_VOLT = 1000.0
    private const val NO_BATTERY_LEVEL = 0

    fun percent(info: BatteryInfo, ocvArray: List<Int>): Int = BatteryOcv.percentage(info, ocvArray)

    fun isBatteryPresent(info: BatteryInfo): Boolean = info.level != NO_BATTERY_LEVEL

    fun percentText(info: BatteryInfo, ocvArray: List<Int>): String = "${percent(info, ocvArray)}%"

    fun voltageText(info: BatteryInfo): String {
        val volts = info.level.coerceAtLeast(MIN_MILLIVOLTS) / MILLIVOLTS_PER_VOLT
        return "${formatFixed(volts, 2, FixedRoundingMode.HALF_UP)}v"
    }

    fun storageUsedPercent(info: BatteryInfo): Int? {
        val used = info.usedStorageKB ?: return null
        val total = info.totalStorageKB ?: return null
        if (total <= 0) return null
        return ((used.toDouble() / total.toDouble()) * MAX_PERCENT)
            .toInt()
            .coerceIn(MIN_PERCENT, MAX_PERCENT)
    }

    fun tier(info: BatteryInfo, ocvArray: List<Int>): BatteryTier {
        val pct = percent(info, ocvArray).coerceIn(MIN_PERCENT, MAX_PERCENT).toUByte()
        return when (batteryTier(pct)) {
            RustBatteryTier.CRITICAL -> BatteryTier.CRITICAL
            RustBatteryTier.LOW -> BatteryTier.LOW
            RustBatteryTier.MEDIUM -> BatteryTier.MEDIUM
            RustBatteryTier.FULL -> BatteryTier.FULL
        }
    }
}

enum class BatteryTier {
    CRITICAL,
    LOW,
    MEDIUM,
    FULL,
}

class LowBatteryAlertPolicy private constructor(val threshold: Int) {
    val thresholds: List<Int>
        get() = lowBatteryPolicyThresholds(toFfi()).map { it.toInt() }

    internal fun toFfi(): RustLowBatteryAlertPolicy = RustLowBatteryAlertPolicy(
        threshold = threshold.coerceIn(CRITICAL_FLOOR, MAXIMUM_THRESHOLD).toUByte(),
    )

    override fun equals(other: Any?): Boolean = other is LowBatteryAlertPolicy && threshold == other.threshold

    override fun hashCode(): Int = threshold

    override fun toString(): String = "LowBatteryAlertPolicy(threshold=$threshold)"

    companion object {
        const val CRITICAL_FLOOR: Int = 5
        const val MAXIMUM_THRESHOLD: Int = 30
        const val THRESHOLD_STEP: Int = 5
        const val DEFAULT_THRESHOLD: Int = 20
        const val REARM_HYSTERESIS: Int = 5

        val ALLOWED_THRESHOLDS: List<Int> =
            (CRITICAL_FLOOR..MAXIMUM_THRESHOLD step THRESHOLD_STEP).toList()

        operator fun invoke(threshold: Int): LowBatteryAlertPolicy =
            LowBatteryAlertPolicy(normalizedThreshold(threshold))

        fun normalizedThreshold(value: Int): Int = normalizeLowBatteryThreshold(value).toInt()
    }
}

class LowBatteryAlertTracker {
    private val notified = mutableMapOf<Uuid, MutableSet<Int>>()

    fun rearmRecovered(percentage: Int, radioID: Uuid) {
        val armed = notified[radioID] ?: return
        val evaluation = evaluateLowBatteryAlerts(
            percentage = percentage.coerceIn(0, MAX_BATTERY_PERCENT).toUByte(),
            alreadyNotified = armed.map { it.toByte() }.toByteArray(),
            policy = LowBatteryAlertPolicy(LowBatteryAlertPolicy.CRITICAL_FLOOR).toFfi(),
        )
        val remaining = evaluation.remainingNotified.map { it.toInt() }.toMutableSet()
        if (remaining.isEmpty()) {
            notified.remove(radioID)
        } else {
            notified[radioID] = remaining
        }
    }

    fun unnotifiedCrossedThresholds(percentage: Int, radioID: Uuid, policy: LowBatteryAlertPolicy): List<Int> {
        val already = notified[radioID].orEmpty().map { it.toByte() }.toByteArray()
        return evaluateLowBatteryAlerts(
            percentage = percentage.coerceIn(0, MAX_BATTERY_PERCENT).toUByte(),
            alreadyNotified = already,
            policy = policy.toFfi(),
        ).newlyCrossed.map { it.toInt() }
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

    private companion object {
        const val MAX_BATTERY_PERCENT = 100
    }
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

    private val info: OcvPresetInfo
        get() = ocvPresetInfo(toFfi())

    val ocvArray: List<Int>
        get() = info.ocvMillivolts.map(UInt::toInt)

    val displayName: String
        get() = info.displayName

    val category: OCVPresetCategory
        get() = when (info.category) {
            RustOcvPresetCategory.BATTERY_CHEMISTRY -> OCVPresetCategory.BATTERY_CHEMISTRY
            RustOcvPresetCategory.DEVICE_SPECIFIC -> OCVPresetCategory.DEVICE_SPECIFIC
        }

    @Suppress("CyclomaticComplexMethod")
    internal fun toFfi(): RustOcvPreset = when (this) {
        LI_ION -> RustOcvPreset.LI_ION
        LI_FE_PO4 -> RustOcvPreset.LI_FE_PO4
        LEAD_ACID -> RustOcvPreset.LEAD_ACID
        ALKALINE -> RustOcvPreset.ALKALINE
        NI_MH -> RustOcvPreset.NI_MH
        LTO -> RustOcvPreset.LTO
        TRACKER_T1000_E -> RustOcvPreset.TRACKER_T1000E
        HELTEC_POCKET_5000 -> RustOcvPreset.HELTEC_POCKET5000
        HELTEC_POCKET_10000 -> RustOcvPreset.HELTEC_POCKET10000
        SEEED_WIO_TRACKER -> RustOcvPreset.SEEED_WIO_TRACKER
        SEEED_SOLAR_NODE -> RustOcvPreset.SEEED_SOLAR_NODE
        R1_NEO -> RustOcvPreset.R1_NEO
        WIS_MESH_TAG -> RustOcvPreset.WIS_MESH_TAG
        LILY_GO_T_BEAM_1W -> RustOcvPreset.LILY_GO_T_BEAM1_W
        THINK_NODE_M6 -> RustOcvPreset.THINK_NODE_M6
        THINK_NODE_M1 -> RustOcvPreset.THINK_NODE_M1
        THINK_NODE_M5 -> RustOcvPreset.THINK_NODE_M5
        THINK_NODE_M9 -> RustOcvPreset.THINK_NODE_M9
        MUZI_BASE -> RustOcvPreset.MUZI_BASE
        MESH_TRACKER_X1 -> RustOcvPreset.MESH_TRACKER_X1
        CUSTOM -> RustOcvPreset.CUSTOM
    }

    companion object {
        val VALID_MILLIVOLT_RANGE: IntRange = 1000..99999
        const val POINT_COUNT: Int = 11

        @Suppress("CyclomaticComplexMethod")
        internal fun fromFfi(value: RustOcvPreset): OCVPreset = when (value) {
            RustOcvPreset.LI_ION -> LI_ION
            RustOcvPreset.LI_FE_PO4 -> LI_FE_PO4
            RustOcvPreset.LEAD_ACID -> LEAD_ACID
            RustOcvPreset.ALKALINE -> ALKALINE
            RustOcvPreset.NI_MH -> NI_MH
            RustOcvPreset.LTO -> LTO
            RustOcvPreset.TRACKER_T1000E -> TRACKER_T1000_E
            RustOcvPreset.HELTEC_POCKET5000 -> HELTEC_POCKET_5000
            RustOcvPreset.HELTEC_POCKET10000 -> HELTEC_POCKET_10000
            RustOcvPreset.SEEED_WIO_TRACKER -> SEEED_WIO_TRACKER
            RustOcvPreset.SEEED_SOLAR_NODE -> SEEED_SOLAR_NODE
            RustOcvPreset.R1_NEO -> R1_NEO
            RustOcvPreset.WIS_MESH_TAG -> WIS_MESH_TAG
            RustOcvPreset.LILY_GO_T_BEAM1_W -> LILY_GO_T_BEAM_1W
            RustOcvPreset.THINK_NODE_M6 -> THINK_NODE_M6
            RustOcvPreset.THINK_NODE_M1 -> THINK_NODE_M1
            RustOcvPreset.THINK_NODE_M5 -> THINK_NODE_M5
            RustOcvPreset.THINK_NODE_M9 -> THINK_NODE_M9
            RustOcvPreset.MUZI_BASE -> MUZI_BASE
            RustOcvPreset.MESH_TRACKER_X1 -> MESH_TRACKER_X1
            RustOcvPreset.CUSTOM -> CUSTOM
        }

        fun fromRaw(raw: String): OCVPreset? = entries.firstOrNull { it.rawValue == raw }

        fun presetForManufacturer(name: String): OCVPreset? = ocvPresetForManufacturer(name)?.let(::fromFfi)

        val batteryChemistryPresets: List<OCVPreset>
            get() = allOcvPresetInfos()
                .filter { it.category == RustOcvPresetCategory.BATTERY_CHEMISTRY }
                .map { fromFfi(it.preset) }

        val nodePresets: List<OCVPreset>
            get() = batteryChemistryPresets + SEEED_SOLAR_NODE

        val selectablePresets: List<OCVPreset>
            get() = allOcvPresetInfos()
                .filter { it.preset != RustOcvPreset.CUSTOM }
                .map { fromFfi(it.preset) }
    }
}

enum class OCVPresetCategory {
    BATTERY_CHEMISTRY,
    DEVICE_SPECIFIC,
}
