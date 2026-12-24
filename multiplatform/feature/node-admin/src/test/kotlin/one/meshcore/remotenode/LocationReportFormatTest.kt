package one.meshcore.remotenode

import one.meshcore.chat.ui.chatClockLabel
import one.meshcore.chat.ui.chatMonthDayClockLabel
import one.meshcore.chat.ui.chatMonthDayLabel
import one.meshcore.remotenode.ui.formatScrubTimestamp
import one.meshcore.uitesting.chat.ui.JvmTimestampFormatter
import one.meshcore.uitesting.timestampTestFormatter
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LPPDisplayTimestampTest {
    @Test
    fun formattedDecodedTimestampPrintsAbbreviatedDateAndShortTime() {
        val previousLocale = Locale.getDefault()
        val previousZone = TimeZone.getDefault()
        Locale.setDefault(Locale.US)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            val point = LPPDataPoint(1, LPPSensorType.UNIX_TIME, LPPValue.Timestamp(DECODED_UNIX_SECONDS))
            assertEquals("11/14/23, 10:13\u202fPM", LPPDisplay.formattedValue(point))
        } finally {
            Locale.setDefault(previousLocale)
            TimeZone.setDefault(previousZone)
        }
    }
}

private const val DECODED_UNIX_SECONDS = 1_700_000_000L

class LocaleTelemetryUnitsTest {
    @Test
    fun temperatureUsesTheLocaleTemperatureUnit() {
        assertEquals(77.0, LPPSensorType.TEMPERATURE.convertedValue(SAMPLE_CELSIUS, locale("en", "US")), 0.01)
        assertEquals("77.0 °F", reading(LPPSensorType.TEMPERATURE, SAMPLE_CELSIUS, "en", "US"))
        assertEquals(25.0, LPPSensorType.TEMPERATURE.convertedValue(SAMPLE_CELSIUS, locale("en", "GB")), 0.01)
        assertEquals("25.0 °C", reading(LPPSensorType.TEMPERATURE, SAMPLE_CELSIUS, "en", "GB"))
        assertEquals("25.0 °C", reading(LPPSensorType.TEMPERATURE, SAMPLE_CELSIUS, "en", "LR"))
        assertEquals("25,0 °C", reading(LPPSensorType.TEMPERATURE, SAMPLE_CELSIUS, "de", "DE"))
    }

    @Test
    fun barometerReadingUsesTheLocalePressureUnit() {
        assertEquals("29.92 inHg", reading(LPPSensorType.BAROMETER, SAMPLE_HECTOPASCALS, "en", "US"))
        assertEquals("1,013.2 mbar", reading(LPPSensorType.BAROMETER, SAMPLE_HECTOPASCALS, "en", "GB"))
        assertEquals("1,013.2 hPa", reading(LPPSensorType.BAROMETER, SAMPLE_HECTOPASCALS, "en", "LR"))
        assertEquals("1.013,2 hPa", reading(LPPSensorType.BAROMETER, SAMPLE_HECTOPASCALS, "de", "DE"))
        assertEquals("760 mmHg", reading(LPPSensorType.BAROMETER, SAMPLE_HECTOPASCALS, "ru", "RU"))
    }

    @Test
    fun barometerDigitsFollowThePressureUnit() {
        assertEquals(INHG_DIGITS, LPPSensorType.BAROMETER.convertedFractionLength(locale("en", "US")))
        assertEquals(HPA_DIGITS, LPPSensorType.BAROMETER.convertedFractionLength(locale("en", "GB")))
        assertEquals(HPA_DIGITS, LPPSensorType.BAROMETER.convertedFractionLength(locale("de", "DE")))
        assertEquals(HPA_DIGITS, LPPSensorType.BAROMETER.convertedFractionLength(locale("en", "IN")))
        assertEquals(MMHG_DIGITS, LPPSensorType.BAROMETER.convertedFractionLength(locale("ru", "RU")))
        assertEquals(MMHG_DIGITS, LPPSensorType.BAROMETER.convertedFractionLength(locale("es", "MX")))
    }

    @Test
    fun altitudeAndDistanceUseTheLocaleLengthUnit() {
        assertEquals("ft", LPPSensorType.ALTITUDE.localizedUnitSymbol(locale("en", "US")))
        assertEquals("ft", LPPSensorType.ALTITUDE.localizedUnitSymbol(locale("en", "GB")))
        assertEquals("m", LPPSensorType.ALTITUDE.localizedUnitSymbol(locale("en", "LR")))
        assertEquals("m", LPPSensorType.ALTITUDE.localizedUnitSymbol(locale("de", "DE")))
        assertEquals("m", LPPSensorType.ALTITUDE.localizedUnitSymbol(locale("my", "MM")))
        assertEquals(FEET_ALTITUDE_DIGITS, LPPSensorType.ALTITUDE.convertedFractionLength(locale("en", "GB")))
        assertEquals(METER_ALTITUDE_DIGITS, LPPSensorType.ALTITUDE.convertedFractionLength(locale("en", "LR")))
        assertEquals(FEET_DISTANCE_DIGITS, LPPSensorType.DISTANCE.convertedFractionLength(locale("en", "US")))
        assertEquals(METER_DISTANCE_DIGITS, LPPSensorType.DISTANCE.convertedFractionLength(locale("en", "LR")))
    }

    @Test
    fun unitedKingdomKeepsCelsiusWhileLengthStaysFeet() {
        val unitedKingdom = locale("en", "GB")
        assertEquals("°C", LPPSensorType.TEMPERATURE.localizedUnitSymbol(unitedKingdom))
        assertEquals("mbar", LPPSensorType.BAROMETER.localizedUnitSymbol(unitedKingdom))
        assertEquals("ft", LPPSensorType.DISTANCE.localizedUnitSymbol(unitedKingdom))
    }

    @Test
    fun voltageIsNotLocaleSensitive() {
        assertEquals(SAMPLE_VOLTS, LPPSensorType.VOLTAGE.convertedValue(SAMPLE_VOLTS, locale("en", "US")))
        assertEquals("V", LPPSensorType.VOLTAGE.localizedUnitSymbol(locale("de", "DE")))
        assertEquals("3.850 V", reading(LPPSensorType.VOLTAGE, SAMPLE_VOLTS, "de", "DE"))
    }

    @Test
    fun missingRegionFollowsFoundationLikelyLocale() {
        assertEquals("°F", LPPSensorType.TEMPERATURE.localizedUnitSymbol(locale("en", "")))
        assertEquals("inHg", LPPSensorType.BAROMETER.localizedUnitSymbol(locale("en", "")))
        assertEquals("ft", LPPSensorType.ALTITUDE.localizedUnitSymbol(locale("", "")))
        assertEquals("mmHg", LPPSensorType.BAROMETER.localizedUnitSymbol(locale("ru", "")))
        assertEquals("hPa", LPPSensorType.BAROMETER.localizedUnitSymbol(locale("de", "")))
        assertEquals("m", LPPSensorType.ALTITUDE.localizedUnitSymbol(locale("de", "")))
    }

    private fun reading(type: LPPSensorType, sample: Double, language: String, region: String): String {
        val point = LPPDataPoint(1, type, LPPValue.FloatValue(sample))
        return LPPDisplay.formattedValue(point, locale(language, region))
    }

    private fun locale(language: String, region: String) = TelemetryLocale(language, region)

    private companion object {
        const val SAMPLE_CELSIUS = 25.0
        const val SAMPLE_HECTOPASCALS = 1013.2
        const val SAMPLE_VOLTS = 3.85
        const val INHG_DIGITS = 2
        const val HPA_DIGITS = 1
        const val MMHG_DIGITS = 0
        const val FEET_ALTITUDE_DIGITS = 0
        const val METER_ALTITUDE_DIGITS = 1
        const val FEET_DISTANCE_DIGITS = 1
        const val METER_DISTANCE_DIGITS = 3
    }
}

class LocationHistoryLocalTimeTest {
    private val formatter = JvmTimestampFormatter(Locale.US, ZoneId.systemDefault(), "Unavailable")

    @Test
    fun absoluteTimeUsesLocalMonthDayAndClockNotUtcIso() {
        val zone = ZoneId.systemDefault()
        val local = LocalDate.of(2026, 7, 13).atTime(LocalTime.of(7, 41)).atZone(zone)
        val epoch = local.toEpochSecond()
        val label = LocationReportFormat.absoluteTime(epoch.toDouble(), formatter = formatter)
        assertEquals(chatMonthDayClockLabel(epoch, formatter = formatter), label)
        assertTrue(chatMonthDayLabel(epoch, formatter = formatter) in label)
        assertTrue(chatClockLabel(epoch.toDouble(), formatter = formatter) in label)
        assertTrue("2026-07-13" !in label, "must not print UTC ISO date")
        val utcHours = local.withZoneSameInstant(ZoneOffset.UTC).hour
        val utcStamp = utcHours.toString().padStart(2, '0') + ":41"
        if (utcHours != local.hour) {
            assertTrue(utcStamp !in label, "must not print UTC $utcStamp")
        }
    }

    @Test
    fun chartScrubTimestampMatchesLocationHistory() {
        val zone = ZoneId.systemDefault()
        val local = LocalDate.of(2026, 7, 13).atTime(LocalTime.of(15, 0)).atZone(zone)
        val epoch = local.toEpochSecond().toDouble()
        assertEquals(
            LocationReportFormat.absoluteTime(epoch, formatter = formatter),
            formatScrubTimestamp(epoch, formatter = formatter),
        )
    }
}

class LocationReportFormatTest {
    @Test
    fun relativeRecencyRoundsToCoarsestWholeUnit() {
        assertEquals(Recency(RecencyUnit.SECONDS, 30), LocationReportFormat.relativeRecency(30.0))
        assertEquals(Recency(RecencyUnit.MINUTES, 5), LocationReportFormat.relativeRecency(5 * 60.0 + 40))
        assertEquals(Recency(RecencyUnit.HOURS, 2), LocationReportFormat.relativeRecency(2 * 3600.0 + 59 * 60))
        assertEquals(Recency(RecencyUnit.DAYS, 3), LocationReportFormat.relativeRecency(3 * 86_400.0 + 3600))
    }

    @Test
    fun relativeRecencyClampsNegativeToZeroSeconds() {
        assertEquals(Recency(RecencyUnit.SECONDS, 0), LocationReportFormat.relativeRecency(-120.0))
    }

    @Test
    fun coordinatesAreFourDecimalDottedAndSignPreserving() {
        assertEquals("37.7847, -122.4012", LocationReportFormat.coordinates(37.78471, -122.40123))
        assertEquals("0.0000, 0.0000", LocationReportFormat.coordinates(0.0, 0.0))
    }

    @Test
    fun altitudeRoundsToWholeMeters() {
        assertEquals("42 m", LocationReportFormat.altitude(41.6, MeasurementSystem.METRIC))
        assertEquals("-3 m", LocationReportFormat.altitude(-3.2, MeasurementSystem.METRIC))
    }

    @Test
    fun altitudeConvertsToWholeFeetInImperial() {
        assertEquals("136 ft", LocationReportFormat.altitude(41.6, MeasurementSystem.IMPERIAL))
    }

    @Test
    fun altitudeUsesInjectedLengthSymbols() {
        val cyrillic = LocalizedLengthSymbols(
            kilometer = "км",
            meter = "м",
            mile = "мили",
            foot = "фут",
        )
        assertEquals("42 м", LocationReportFormat.altitude(41.6, MeasurementSystem.METRIC, cyrillic))
        assertEquals("136 фут", LocationReportFormat.altitude(41.6, MeasurementSystem.IMPERIAL, cyrillic))
    }

    @Test
    fun absoluteTimeUsesLocalMonthDayAndClock() {
        val epoch = 1_783_928_460L
        val label = LocationReportFormat.absoluteTime(epoch.toDouble(), formatter = timestampTestFormatter)
        assertEquals(chatMonthDayClockLabel(epoch, formatter = timestampTestFormatter), label)
        assertTrue("T" !in label)
        assertTrue("2026-07-13" !in label)
    }

    @Test
    fun locationReportsKeepsOnlyValidFixesNewestFirst() {
        val reports = locationReports(
            listOf(
                locationSnapshot(0.0, null, null),
                locationSnapshot(1.0, 0.0, 0.0),
                locationSnapshot(2.0, 37.0, -122.0),
                locationSnapshot(3.0, 38.0, -121.0),
            ),
        )
        assertEquals(2, reports.size)
        assertEquals(3.0, reports[0].timestamp)
        assertEquals(2.0, reports[1].timestamp)
    }
}
