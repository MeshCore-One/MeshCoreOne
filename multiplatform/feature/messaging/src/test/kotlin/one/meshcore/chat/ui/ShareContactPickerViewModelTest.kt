package one.meshcore.chat.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toLowercaseHex
import one.meshcore.remotenode.LocationReportFormat
import one.meshcore.remotenode.ui.localDeviceTime
import one.meshcore.testing.testContactDto
import one.meshcore.tools.rxLogReceivedLabel
import one.meshcore.uitesting.chat.ui.JvmTimestampFormatter
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ShareContactPickerViewModelTest {
    @Test
    fun loadShowsShareableContacts() = runTest {
        val alice = sampleContact(name = "Alice")
        val blank = sampleContact(name = "  ", keyByte = 0x02)
        val viewModel = ShareContactPickerViewModel(
            loadContactsOverride = { listOf(alice, blank) },
        )

        viewModel.load()

        val state = viewModel.state.value
        assertFalse(state.isLoading)
        assertFalse(state.loadFailed)
        assertEquals(listOf("Alice"), state.contacts.map { it.name })
    }

    @Test
    fun replacementLoaderRefreshesRetainedPickerContacts() = runTest {
        val first = sampleContact(name = "Alice", keyByte = 0x11)
        val replacement = sampleContact(name = "Bob", keyByte = 0x22)
        var contacts = listOf(first)
        val viewModel = ShareContactPickerViewModel(
            loadContactsOverride = { contacts },
        )
        viewModel.load()

        contacts = listOf(replacement)
        viewModel.load()

        assertEquals(listOf(replacement.id), viewModel.state.value.contacts.map { it.id })
        assertFalse(viewModel.state.value.isLoading)
        assertFalse(viewModel.state.value.loadFailed)
    }

    @Test
    fun loadPersistFaultClearsSpinnerAndSetsError() = runTest {
        val failure = IllegalStateException("radio down")
        val logged = mutableListOf<Throwable>()
        val viewModel = ShareContactPickerViewModel(
            onLoadErrorOverride = { logged.add(it) },
            loadContactsOverride = { failure.let { throw it } },
        )

        viewModel.load()

        val state = viewModel.state.value
        assertFalse(state.isLoading)
        assertTrue(state.contacts.isEmpty())
        assertTrue(state.loadFailed)
        assertSame(failure, logged.single())
    }

    @Test
    fun dismissErrorClearsTheFlag() = runTest {
        val viewModel = ShareContactPickerViewModel(
            loadContactsOverride = { throw IllegalStateException("db locked") },
        )
        viewModel.load()
        assertTrue(viewModel.state.value.loadFailed)

        viewModel.dismissError()

        assertFalse(viewModel.state.value.loadFailed)
        assertFalse(viewModel.state.value.isLoading)
    }

    @Test
    fun aCancelledLoadPropagatesWithoutAnError() = runTest {
        val cancelled = CancellationException("superseded")
        val logged = mutableListOf<Throwable>()
        val viewModel = ShareContactPickerViewModel(
            onLoadErrorOverride = { logged.add(it) },
            loadContactsOverride = { throw cancelled },
        )

        val error = assertFailsWith<CancellationException> { viewModel.load() }

        assertSame(cancelled, error)
        assertTrue(logged.isEmpty())
        assertTrue(viewModel.state.value.isLoading)
        assertFalse(viewModel.state.value.loadFailed)
        assertTrue(viewModel.state.value.contacts.isEmpty())
    }

    private fun sampleContact(name: String, keyByte: Int = 0x01): ContactDto = testContactDto(
        id = Uuid.normalized("00000000-0000-4000-8000-0000000000${byteArrayOf(keyByte.toByte()).toLowercaseHex()}"),
        radioID = Uuid.normalized("00000000-0000-4000-8000-000000000099"),
        publicKey = ByteArray(32) { keyByte.toByte() },
        name = name,
        typeRawValue = ContactType.CHAT.raw,
    )
}

class TimestampFormattingTest {
    private val losAngeles = JvmTimestampFormatter(Locale.US, ZoneId.of("America/Los_Angeles"), "Unavailable")
    private val formatter = JvmTimestampFormatter(Locale.GERMANY, ZoneId.of("UTC"), "Unavailable")
    private val normal = Instant.parse("2026-08-15T20:13:00Z").epochSecond

    @Test
    fun yesterdayUsesCalendarDaysAcrossShortAndLongDstDays() {
        val cases = listOf(
            "2026-03-08T08:30:00Z" to "2026-03-09T07:30:00Z",
            "2026-11-01T07:30:00Z" to "2026-11-02T08:30:00Z",
        )
        for ((previous, current) in cases) {
            val epoch = Instant.parse(previous).epochSecond
            val now = Instant.parse(current).epochSecond
            assertEquals(ConversationListTime.Yesterday, conversationListTime(epoch, now, losAngeles))
            assertEquals(ChatDayLabel.Kind.YESTERDAY, chatDayLabel(epoch.toDouble(), losAngeles, now).kind)
        }
    }

    @Test
    fun zoneSnapshotChangesTheTodayBoundary() {
        val epoch = Instant.parse("2026-12-01T00:30:00Z").epochSecond
        val now = Instant.parse("2026-12-01T12:00:00Z").epochSecond
        val utc = JvmTimestampFormatter(Locale.UK, ZoneId.of("UTC"), "Unavailable")
        assertIs<ConversationListTime.Clock>(conversationListTime(epoch, now, utc))
        assertEquals(ConversationListTime.Yesterday, conversationListTime(epoch, now, losAngeles))
    }

    @Test
    fun negativeEpochUsesThePreviousLocalDay() {
        val utc = JvmTimestampFormatter(Locale.UK, ZoneId.of("UTC"), "Unavailable")
        assertEquals(-1L, utc.localEpochDay(-1))
        assertEquals(ConversationListTime.Yesterday, conversationListTime(-1, 0, utc))
        assertEquals(ChatDayLabel.Kind.YESTERDAY, chatDayLabel(-1.0, utc, 0).kind)
    }

    @Test
    fun repeatedCivilClockStillHasTheSameCalendarDay() {
        val earlier = Instant.parse("2026-11-01T08:30:00Z").epochSecond
        val later = Instant.parse("2026-11-01T09:30:00Z").epochSecond
        assertEquals(losAngeles.clock(earlier), losAngeles.clock(later))
        assertEquals(losAngeles.localEpochDay(earlier), losAngeles.localEpochDay(later))
        assertIs<ConversationListTime.Clock>(conversationListTime(earlier, later, losAngeles))
    }

    @Test
    fun unsupportedLongsReturnNullAndTheSameFormatterRecovers() {
        val operations = listOf(
            formatter::clock,
            formatter::clockWithSeconds,
            formatter::date,
            formatter::monthDay,
            formatter::monthDayClock,
        )
        for (operation in operations) {
            val expected = operation(normal)
            assertNotEquals(null, expected)
            for (unsupported in listOf(Long.MIN_VALUE, Long.MAX_VALUE)) {
                assertNull(operation(unsupported))
                assertEquals(expected, operation(normal))
            }
        }
        assertEquals("20:13", formatter.clock(normal))
        assertEquals("20:13:00", formatter.clockWithSeconds(normal))
        assertEquals("15.08.2026", formatter.date(normal))
        assertNull(formatter.localEpochDay(Long.MIN_VALUE))
        assertNull(formatter.localEpochDay(Long.MAX_VALUE))
        assertEquals(20_680L, formatter.localEpochDay(normal))
    }

    @Test
    fun unsupportedCompoundLabelsResolveOneFallback() {
        for (unsupported in listOf(Long.MIN_VALUE, Long.MAX_VALUE)) {
            assertEquals(formatter.unavailable, formatMessageDetailDateTime(unsupported.toDouble(), formatter))
            assertEquals(formatter.unavailable, localDeviceTime(unsupported, formatter))
            assertEquals(formatter.unavailable, LocationReportFormat.absoluteTime(unsupported.toDouble(), formatter))
        }
        assertEquals("15.08.2026, 20:13", formatMessageDetailDateTime(normal.toDouble(), formatter))
        assertEquals("20:13 - 15.08.2026", localDeviceTime(normal, formatter))
        assertEquals("15.08.2026 20:13:00", rxLogReceivedLabel(normal * 1000L, formatter))
    }

    @Test
    fun unsupportedDaysCannotBecomeTodayOrYesterday() {
        for (unsupported in listOf(Long.MIN_VALUE, Long.MAX_VALUE)) {
            assertEquals(
                ConversationListTime.MonthDay(formatter.unavailable),
                conversationListTime(unsupported, unsupported, formatter),
            )
            val day = chatDayLabel(unsupported.toDouble(), formatter, unsupported)
            assertEquals(ChatDayLabel.Kind.OTHER, day.kind)
            assertEquals(formatter.unavailable, day.absolute)
        }
    }

    @Test
    fun doubleEpochConversionRejectsSaturationAndNonfiniteValues() {
        for (unsupported in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1e19, -1e19)) {
            assertNull(unsupported.toTimestampEpochSecondOrNull())
            assertEquals(formatter.unavailable, chatClockLabel(unsupported, formatter))
            assertEquals(formatter.unavailable, formatMessageDetailDateTime(unsupported, formatter))
            assertEquals(formatter.unavailable, LocationReportFormat.absoluteTime(unsupported, formatter))
            assertEquals(
                ConversationListTime.MonthDay(formatter.unavailable),
                conversationListTime(unsupported, normal, formatter),
            )
            val day = chatDayLabel(unsupported, formatter, normal)
            assertEquals(ChatDayLabel.Kind.OTHER, day.kind)
            assertEquals(formatter.unavailable, day.absolute)
        }
        assertNull(Long.MAX_VALUE.toDouble().toTimestampEpochSecondOrNull())
        assertEquals(Long.MIN_VALUE, Long.MIN_VALUE.toDouble().toTimestampEpochSecondOrNull())
        assertEquals(-1L, (-1.9).toTimestampEpochSecondOrNull())
        assertEquals(0L, (-0.9).toTimestampEpochSecondOrNull())
        assertEquals(1L, 1.9.toTimestampEpochSecondOrNull())
    }

    @Test
    fun desktopRetainsItsWiderCivilDateRange() {
        val huge = 10_000_000_000_000_000L
        val text = formatMessageDetailDateTime(huge.toDouble(), formatter)
        assertTrue(text.contains("316889355"), text)
        assertNotEquals(formatter.unavailable, text)
    }

    @Test
    fun currentLocaleReplacesPreviouslyUsedClockAndDate() {
        val zone = ZoneId.of("UTC")
        val epoch = Instant.parse("2026-08-15T20:13:00Z").epochSecond
        val first = JvmTimestampFormatter(Locale.US, zone, "Unavailable")
        first.clock(epoch)
        first.date(epoch)
        val current = JvmTimestampFormatter(Locale.GERMANY, zone, "Unavailable")
        assertEquals("20:13", current.clock(epoch))
        assertEquals("15.08.2026", current.date(epoch))
    }

    @Test
    fun earlierSummerTimestampDoesNotReuseWinterOffset() {
        val formatter = JvmTimestampFormatter(Locale.US, ZoneId.of("America/Los_Angeles"), "Unavailable")
        formatter.localEpochDay(Instant.parse("2026-12-01T08:00:00Z").epochSecond)
        val summer = Instant.parse("2026-07-01T07:30:00Z").epochSecond
        assertEquals(20_635L, formatter.localEpochDay(summer))
    }

    @Test
    fun changingZoneReplacesPreviouslyUsedCalendarOffset() {
        val epoch = Instant.parse("2026-12-01T00:30:00Z").epochSecond
        val first = JvmTimestampFormatter(Locale.US, ZoneId.of("UTC"), "Unavailable")
        assertEquals(20_788L, first.localEpochDay(epoch))
        val current = JvmTimestampFormatter(Locale.US, ZoneId.of("America/Los_Angeles"), "Unavailable")
        assertEquals(20_787L, current.localEpochDay(epoch))
    }
}
