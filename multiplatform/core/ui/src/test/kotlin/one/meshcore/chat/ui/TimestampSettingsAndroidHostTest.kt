package one.meshcore.chat.ui

import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import one.meshcore.uitesting.platform.RecordingReceiverContext
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TimestampSettingsAndroidHostTest {
    @Test
    fun systemClockSettingChoosesTwelveOrTwentyFourHour() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        Settings.System.putString(context.contentResolver, Settings.System.TIME_12_24, TWENTY_FOUR_HOUR)
        assertTrue(readTimestampSettings(context).is24Hour)
        Settings.System.putString(context.contentResolver, Settings.System.TIME_12_24, TWELVE_HOUR)
        assertFalse(readTimestampSettings(context).is24Hour)
    }

    @Test
    fun twentyFourHourClockShowsTheAfternoonHour() {
        val formatted = AndroidTimestampFormatter(
            locale = Locale.US,
            is24Hour = true,
            zone = ZoneOffset.UTC,
            unavailable = UNAVAILABLE,
        ).clock(AFTERNOON_EPOCH_SECONDS)
        assertEquals("13:05", formatted)
    }

    @Test
    fun twelveHourClockShowsTheAfternoonHourWithAMarker() {
        val formatted = AndroidTimestampFormatter(
            locale = Locale.US,
            is24Hour = false,
            zone = ZoneOffset.UTC,
            unavailable = UNAVAILABLE,
        ).clock(AFTERNOON_EPOCH_SECONDS)
        assertEquals("1:05 PM", formatted)
    }

    @Test
    fun monthDayFollowsTheLocaleFieldOrder() {
        val epoch = Instant.parse(AUGUST_AFTERNOON).epochSecond
        assertEquals("Aug 15", formatter(Locale.US, TWENTY_FOUR_HOUR).monthDay(epoch))
        assertEquals("15 Aug", formatter(Locale.UK, TWENTY_FOUR_HOUR).monthDay(epoch))
    }

    @Test
    fun germanMediumDatePutsTheDayFirst() {
        val epoch = Instant.parse(AUGUST_AFTERNOON).epochSecond
        assertEquals("15.08.2026", formatter(Locale.GERMANY, TWELVE_HOUR).date(epoch))
    }

    @Test
    fun passedZoneChoosesTheClockAndTheCalendarDay() {
        val instant = Instant.parse(DECEMBER_HALF_PAST_MIDNIGHT)
        val tokyoZone = ZoneId.of("Asia/Tokyo")
        val losAngelesZone = ZoneId.of("America/Los_Angeles")
        val tokyo = formatter(Locale.US, TWENTY_FOUR_HOUR, tokyoZone)
        val losAngeles = formatter(Locale.US, TWENTY_FOUR_HOUR, losAngelesZone)
        assertEquals("09:30", tokyo.clock(instant.epochSecond))
        assertEquals("16:30", losAngeles.clock(instant.epochSecond))
        assertNotEquals(tokyo.clock(instant.epochSecond), losAngeles.clock(instant.epochSecond))
        val tokyoDay = instant.atZone(tokyoZone).toLocalDate().toEpochDay()
        val losAngelesDay = instant.atZone(losAngelesZone).toLocalDate().toEpochDay()
        assertEquals(tokyoDay, tokyo.localEpochDay(instant.epochSecond))
        assertEquals(losAngelesDay, losAngeles.localEpochDay(instant.epochSecond))
        assertNotEquals(tokyo.localEpochDay(instant.epochSecond), losAngeles.localEpochDay(instant.epochSecond))
    }

    @Test
    fun subscribeRegistersNotExportedReceiverOnApi33Plus() {
        val recording = recordingContext()
        val unsubscribe = subscribeTimestampSettings(recording, lifecycleOwner = null) {}
        assertTrue(recording.compatOnStack)
        assertEquals(ContextCompat.RECEIVER_NOT_EXPORTED, recording.exportFlags)
        assertEquals(1, recording.registrations)
        unsubscribe()
        unsubscribe()
        assertEquals(2, recording.unregistrations)
    }

    @Test
    @Config(sdk = [28])
    fun olderPlatformsStillSubscribeThroughCompat() {
        val recording = recordingContext()
        val unsubscribe = subscribeTimestampSettings(recording, lifecycleOwner = null) {}
        assertTrue(recording.compatOnStack)
        assertEquals(1, recording.registrations)
        unsubscribe()
        assertEquals(1, recording.unregistrations)
    }

    private fun formatter(locale: Locale, clock: String, zone: ZoneId = ZoneOffset.UTC) = AndroidTimestampFormatter(
        locale = locale,
        is24Hour = clock == TWENTY_FOUR_HOUR,
        zone = zone,
        unavailable = UNAVAILABLE,
    )

    private fun recordingContext(): RecordingReceiverContext {
        val base = ApplicationProvider.getApplicationContext<android.content.Context>()
        return RecordingReceiverContext(base)
    }

    private companion object {
        const val TWELVE_HOUR = "12"
        const val TWENTY_FOUR_HOUR = "24"
        const val UNAVAILABLE = "unavailable"
        const val AUGUST_AFTERNOON = "2026-08-15T20:13:00Z"
        const val DECEMBER_HALF_PAST_MIDNIGHT = "2026-12-01T00:30:00Z"
        const val AFTERNOON_EPOCH_SECONDS = 1_705_323_900L
    }
}
