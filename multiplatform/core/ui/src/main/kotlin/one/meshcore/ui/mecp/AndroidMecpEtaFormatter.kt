package one.meshcore.ui.mecp

import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.icu.util.ULocale
import one.meshcore.mecp.MecpEtaFormatter

private const val MINUTES_PER_HOUR = 60L
private const val MINUTES_PER_DAY = 1440L
private const val SECONDS_PER_MINUTE = 60L

class AndroidMecpEtaFormatter : MecpEtaFormatter {
    override fun format(minutes: Long, localization: String): String {
        if (minutes > Long.MAX_VALUE / SECONDS_PER_MINUTE) return minutes.toString()
        val parts = listOf(
            minutes / MINUTES_PER_DAY to MeasureUnit.DAY,
            minutes % MINUTES_PER_DAY / MINUTES_PER_HOUR to MeasureUnit.HOUR,
            minutes % MINUTES_PER_HOUR to MeasureUnit.MINUTE,
        ).filter { it.first > 0 }.map { (count, unit) -> Measure(count, unit) }
        if (parts.isEmpty()) return minutes.toString()
        val format = MeasureFormat.getInstance(ULocale.forLanguageTag(localization), MeasureFormat.FormatWidth.WIDE)
        return format.formatMeasures(*parts.toTypedArray())
    }
}
