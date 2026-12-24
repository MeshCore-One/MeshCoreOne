package one.meshcore.remotenode.ui

import one.meshcore.meshcore.StatusResponse
import one.meshcore.remotenode.FixedRoundingMode
import one.meshcore.remotenode.formatFixed
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

data class UptimeComponents(val days: Int, val hours: Int, val minutes: Int)

enum class DriftUnit { DAYS, HOURS, MINUTES, SECONDS }

data class DriftUnitCount(val count: Long, val unit: DriftUnit)

data class AirtimePercents(val tx: Double, val rx: Double)

sealed class PreviousVisitCaption {
    data class MinutesAgo(val minutes: Int) : PreviousVisitCaption()

    data class HoursAgo(val hours: Int) : PreviousVisitCaption()

    data class CalendarDate(val epochSeconds: Long) : PreviousVisitCaption()
}

object NodeStatusFormat {
    private const val SECONDS_PER_MINUTE = 60L
    private const val SECONDS_PER_HOUR = 3600L
    private const val SECONDS_PER_DAY = 86_400L
    private const val MILLIVOLTS_PER_VOLT = 1000.0
    private const val PERCENT_SCALE = 100.0

    fun count(value: Long): String = DecimalFormat("#,##0", DecimalFormatSymbols(Locale.ROOT)).format(value)

    fun driftMagnitudeUnits(seconds: Double): List<DriftUnitCount> {
        val total = seconds.toLong().coerceAtLeast(0)
        val days = total / SECONDS_PER_DAY
        val hours = (total % SECONDS_PER_DAY) / SECONDS_PER_HOUR
        val minutes = (total % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE
        val secs = total % SECONDS_PER_MINUTE
        val units = buildList {
            if (days > 0) add(DriftUnitCount(days, DriftUnit.DAYS))
            if (hours > 0) add(DriftUnitCount(hours, DriftUnit.HOURS))
            if (minutes > 0) add(DriftUnitCount(minutes, DriftUnit.MINUTES))
            if (secs > 0) add(DriftUnitCount(secs, DriftUnit.SECONDS))
        }
        return units.take(DRIFT_MAX_UNITS).ifEmpty { listOf(DriftUnitCount(0, DriftUnit.SECONDS)) }
    }

    private const val DRIFT_MAX_UNITS = 2

    fun uptimeComponents(seconds: Long): UptimeComponents = UptimeComponents(
        days = (seconds / SECONDS_PER_DAY).toInt(),
        hours = ((seconds % SECONDS_PER_DAY) / SECONDS_PER_HOUR).toInt(),
        minutes = ((seconds % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE).toInt(),
    )

    fun voltage(millivolts: Int): String =
        formatFixed(millivolts / MILLIVOLTS_PER_VOLT, THREE_FRACTION_DIGITS, FixedRoundingMode.HALF_UP)

    fun oneDecimal(value: Double): String = formatFixed(value, 1, FixedRoundingMode.HALF_UP)

    fun airtimePercents(status: StatusResponse): AirtimePercents? {
        if (status.uptime <= 0) return null
        val denominator = status.uptime.toDouble()
        return AirtimePercents(
            tx = status.airtime.toDouble() / denominator * PERCENT_SCALE,
            rx = status.rxAirtime.toDouble() / denominator * PERCENT_SCALE,
        )
    }

    fun previousVisitCaption(previousTimestamp: Double, nowEpochSeconds: Double): PreviousVisitCaption {
        val interval = (nowEpochSeconds - previousTimestamp).coerceAtLeast(0.0)
        return when {
            interval < SECONDS_PER_HOUR ->
                PreviousVisitCaption.MinutesAgo((interval / SECONDS_PER_MINUTE).toInt())
            interval < SECONDS_PER_DAY ->
                PreviousVisitCaption.HoursAgo((interval / SECONDS_PER_HOUR).toInt())
            else -> PreviousVisitCaption.CalendarDate(previousTimestamp.toLong())
        }
    }

    private const val THREE_FRACTION_DIGITS = 3
}
