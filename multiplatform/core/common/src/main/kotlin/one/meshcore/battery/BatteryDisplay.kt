package one.meshcore.battery

import one.meshcore.meshcore.BatteryInfo
import one.meshcore.remotenode.FixedRoundingMode
import one.meshcore.remotenode.formatFixed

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
        val pct = percent(info, ocvArray)
        return when {
            pct <= CRITICAL_TIER_MAX -> BatteryTier.CRITICAL
            pct <= LOW_TIER_MAX -> BatteryTier.LOW
            pct <= MEDIUM_TIER_MAX -> BatteryTier.MEDIUM
            else -> BatteryTier.FULL
        }
    }

    private const val CRITICAL_TIER_MAX = 10
    private const val LOW_TIER_MAX = 20
    private const val MEDIUM_TIER_MAX = 50
}

enum class BatteryTier {
    CRITICAL,
    LOW,
    MEDIUM,
    FULL,
}
