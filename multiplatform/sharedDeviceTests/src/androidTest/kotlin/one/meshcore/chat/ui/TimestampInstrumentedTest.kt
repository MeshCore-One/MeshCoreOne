package one.meshcore.chat.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.icu.util.Calendar
import android.icu.util.TimeZone
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import one.meshcore.backup.canCommitBackupImport
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.remotenode.LocationReportFormat
import one.meshcore.remotenode.TelemetryChartPoint
import one.meshcore.remotenode.ui.MetricChartView
import one.meshcore.rust.TestRustRuntime
import one.meshcore.settings.ui.BackupImportSheetBody
import one.meshcore.settings.ui.BackupImportSheetPhase
import one.meshcore.testing.backup.buildBackupFixtureJson
import one.meshcore.tools.rxLogReceivedLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class TimestampFormatterInstrumentedTest {
    private val epoch = Instant.parse("2026-08-15T20:13:00Z").epochSecond
    private val utc = ZoneId.of("UTC")

    @Test
    fun americanLocaleHonorsForced24HourClock() {
        val formatter = formatter(Locale.US, true)
        assertEquals("20:13", formatter.clock(epoch))
        assertEquals("20:13:00", formatter.clockWithSeconds(epoch))
        assertEquals("20:13:01", formatter.clockWithSeconds(epoch + 1))
    }

    @Test
    fun germanLocaleHonorsForced12HourClockAndMediumDate() {
        val formatter = formatter(Locale.GERMANY, false)
        assertEquals("8:13 PM", formatter.clock(epoch)?.normalizeSpaces())
        assertEquals("15.08.2026", formatter.date(epoch))
    }

    @Test
    fun monthDayUsesTheLocaleFieldOrder() {
        assertEquals("Aug 15", formatter(Locale.US, true).monthDay(epoch))
        assertEquals("15 Aug", formatter(Locale.UK, true).monthDay(epoch))
    }

    @Test
    fun capturedZoneUsesTheCorrectClockAndCalendarDay() {
        val formatter = formatter(Locale.US, true, ZoneId.of("America/Los_Angeles"))
        val midnight = Instant.parse("2026-12-01T00:30:00Z").epochSecond
        assertEquals("16:30", formatter.clock(midnight))
        assertEquals(20_787L, formatter.localEpochDay(midnight))
        formatter.localEpochDay(Instant.parse("2026-12-01T08:00:00Z").epochSecond)
        assertEquals(20_635L, formatter.localEpochDay(Instant.parse("2026-07-01T07:30:00Z").epochSecond))
    }

    @Test
    fun rxLabelsKeepTheDateAndSecondsAcrossNearbyMidnightSamples() {
        val formatter = formatter(Locale.US, true)
        val midnight = Instant.parse("2026-08-16T00:00:00Z").epochSecond * 1_000L
        val before = rxLogReceivedLabel(midnight - 1_000L, formatter)
        val first = rxLogReceivedLabel(midnight, formatter)
        val second = rxLogReceivedLabel(midnight + 30_000L, formatter)
        assertEquals("Aug 15, 2026 23:59:59", before)
        assertEquals("Aug 16, 2026 00:00:00", first)
        assertEquals("Aug 16, 2026 00:00:30", second)
        assertNotEquals(before, first)
        assertNotEquals(first, second)
    }

    @Test
    fun allTwelveLocalesHaveGeneratedFallbacksAndNativeClockFormats() {
        val original = Locale.getDefault()
        val originalFormat = Locale.getDefault(Locale.Category.FORMAT)
        val originalDisplay = Locale.getDefault(Locale.Category.DISPLAY)
        try {
            for (tag in LOCALES) {
                val locale = Locale.forLanguageTag(tag)
                Locale.setDefault(locale)
                val unavailable =
                    runBlocking {
                        ApplicationProvider.getApplicationContext<Context>().getString(
                            R.string.android_timestamp_unavailable,
                        )
                    }
                assertTrue("Generated fallback exists for $tag", unavailable.isNotBlank())
                assertNotEquals("android_timestamp_unavailable", unavailable)
                val fullClock = AndroidTimestampFormatter(locale, true, utc, unavailable)
                val shortClock = AndroidTimestampFormatter(locale, false, utc, unavailable)
                val nativeValues = listOf(
                    fullClock.clock(epoch),
                    fullClock.clockWithSeconds(epoch),
                    fullClock.date(epoch),
                    fullClock.monthDay(epoch),
                    fullClock.monthDayClock(epoch),
                )
                for (value in nativeValues) {
                    assertNotNull("Supported date is native for $tag", value)
                    assertTrue("Native format is nonempty for $tag", value.orEmpty().isNotBlank())
                }
                assertTrue("Explicit24-hour choice for $tag", fullClock.clock(epoch).orEmpty().contains("20:13"))
                assertTrue("Explicit12-hour choice for $tag", shortClock.clock(epoch).orEmpty().contains("8:13"))
            }
        } finally {
            Locale.setDefault(original)
            Locale.setDefault(Locale.Category.FORMAT, originalFormat)
            Locale.setDefault(Locale.Category.DISPLAY, originalDisplay)
            assertEquals(original, Locale.getDefault())
            assertEquals(originalFormat, Locale.getDefault(Locale.Category.FORMAT))
            assertEquals(originalDisplay, Locale.getDefault(Locale.Category.DISPLAY))
        }
    }

    private fun formatter(locale: Locale, is24Hour: Boolean, zone: ZoneId = utc): AndroidTimestampFormatter =
        AndroidTimestampFormatter(
            locale,
            is24Hour,
            zone,
            runBlocking {
                ApplicationProvider.getApplicationContext<Context>().getString(R.string.android_timestamp_unavailable)
            },
        )

    private fun String.normalizeSpaces(): String = replace('\u202F', ' ').replace('\u00A0', ' ')

    private companion object {
        val LOCALES = listOf("de", "en", "es", "fr", "it", "ko", "nl", "pl", "pt", "ru", "uk", "zh-Hans")
    }
}

@RunWith(AndroidJUnit4::class)
class TimestampRangeInstrumentedTest {
    private val epoch = Instant.parse("2026-08-15T20:13:00Z").epochSecond
    private val unavailable =
        runBlocking {
            ApplicationProvider.getApplicationContext<Context>().getString(R.string.android_timestamp_unavailable)
        }

    @Test
    fun unsupportedNativeDatesReturnNullAndRecoverAllPrimitives() {
        val formatter = formatter()
        for (unsupported in UNSUPPORTED_SECONDS) {
            assertNullPrimitives(formatter, unsupported)
            assertNormal(formatter)
        }
    }

    @Test
    fun acceptedBackupEpochsKeepTheirValuesAndShowOneFallback() {
        val formatter = formatter()
        TestRustRuntime("mc1-timestamp-range-").use { runtime ->
            runBlocking {
                for (unsupported in BACKUP_SECONDS) {
                    val json = buildBackupFixtureJson(exportDate = unsupported)
                    val preview = runtime.previewBackupJson(json)
                    assertTrue(preview.manifestValid)
                    assertEquals(unsupported, preview.exportDateEpochSeconds, 0.0)
                    assertEquals(unavailable, formatMessageDetailDateTime(preview.exportDateEpochSeconds, formatter))
                    val exported = runtime.exportBackupJsonObject(exportDateEpochSeconds = unsupported)
                    assertEquals(unsupported, exported["exportDate"]?.jsonPrimitive?.double ?: Double.NaN, 0.0)
                    assertNormal(formatter)
                }
            }
        }
        assertEquals(unavailable, rxLogReceivedLabel(Long.MAX_VALUE, formatter))
        assertEquals(unavailable, rxLogReceivedLabel(Long.MIN_VALUE, formatter))
    }

    @Test
    fun unsupportedMatchingAndAdjacentDaysNeverBecomeRelativeLabels() {
        val formatter = formatter()
        for (unsupported in UNSUPPORTED_SECONDS.take(4)) {
            for (now in listOf(unsupported, unsupported + 86_400L, unsupported - 86_400L)) {
                val day = chatDayLabel(unsupported.toDouble(), formatter, now)
                assertEquals(ChatDayLabel.Kind.OTHER, day.kind)
                assertEquals(unavailable, day.absolute)
                assertEquals(
                    ConversationListTime.MonthDay(unavailable),
                    conversationListTime(unsupported, now, formatter),
                )
            }
        }
        assertEquals(
            ChatDayLabel.Kind.OTHER,
            chatDayLabel(epoch.toDouble(), formatter, Long.MAX_VALUE).kind,
        )
    }

    @Test
    fun nonfiniteDoubleHelpersReturnOneFallback() {
        val formatter = formatter()
        for (unsupported in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertNull(unsupported.toTimestampEpochSecondOrNull())
            assertEquals(unavailable, chatClockLabel(unsupported, formatter))
            assertEquals(unavailable, chatMonthDayLabel(unsupported, formatter))
            assertNull(chartLocalEpochDay(unsupported, formatter))
            assertEquals(
                ChatDayLabel(ChatDayLabel.Kind.OTHER, unavailable),
                chatDayLabel(unsupported, formatter, epoch),
            )
            assertEquals(unavailable, formatMessageDetailDateTime(unsupported, formatter))
            assertNormal(formatter)
        }
    }

    @Test
    fun publicCalendarLimitsDefineSupportedAndUnsupportedDates() {
        val formatter = formatter()
        for (outsideMillis in listOf(Long.MIN_VALUE, Long.MAX_VALUE)) {
            val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US).apply { isLenient = true }
            calendar.timeInMillis = outsideMillis
            val supportedMillis = calendar.timeInMillis
            assertNotEquals(outsideMillis, supportedMillis)
            val supported = supportedMillis / 1_000L
            assertEquals(supportedMillis, supported * 1_000L)
            val nativeValues = listOf(
                formatter.clock(supported),
                formatter.clockWithSeconds(supported),
                formatter.date(supported),
                formatter.monthDay(supported),
                formatter.monthDayClock(supported),
            )
            for (value in nativeValues) {
                assertNotNull("Public Calendar boundary $supported", value)
                assertTrue(value.orEmpty().isNotBlank())
            }
            assertNotNull(formatter.localEpochDay(supported))
            val unsupported = supported + if (outsideMillis > 0) 1L else -1L
            assertNullPrimitives(formatter, unsupported)
            assertNormal(formatter)
        }
    }

    private fun assertNullPrimitives(formatter: TimestampFormatter, unsupported: Long) {
        assertNull("clock at $unsupported", formatter.clock(unsupported))
        assertNull("seconds clock at $unsupported", formatter.clockWithSeconds(unsupported))
        assertNull("date at $unsupported", formatter.date(unsupported))
        assertNull("month/day at $unsupported", formatter.monthDay(unsupported))
        assertNull("month/day clock at $unsupported", formatter.monthDayClock(unsupported))
        assertNull("local day at $unsupported", formatter.localEpochDay(unsupported))
    }

    private fun assertNormal(formatter: TimestampFormatter) {
        assertEquals("20:13", formatter.clock(epoch))
        assertEquals("20:13:00", formatter.clockWithSeconds(epoch))
        assertEquals("Aug 15, 2026", formatter.date(epoch))
        assertEquals("Aug 15", formatter.monthDay(epoch))
        val combined = formatter.monthDayClock(epoch).orEmpty()
        assertTrue(combined.contains("Aug 15"))
        assertTrue(combined.contains("20:13"))
        assertEquals(20_680L, formatter.localEpochDay(epoch))
    }

    private fun formatter(): AndroidTimestampFormatter =
        AndroidTimestampFormatter(Locale.US, true, ZoneId.of("UTC"), unavailable)

    private companion object {
        val UNSUPPORTED_SECONDS = listOf(
            10_000_000_000_000_000L,
            -10_000_000_000_000_000L,
            1_000_000_000_000_000L,
            -1_000_000_000_000_000L,
            Long.MIN_VALUE,
            Long.MAX_VALUE,
        )
        val BACKUP_SECONDS = listOf(1e16, -1e16, 1e15, -1e15, 1e19, -1e19, 1e100, -1e100)
    }
}

@RunWith(AndroidJUnit4::class)
class TimestampSettingsInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun refreshUsesCurrentSettingsAndCompositionOwnsOneSubscription() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        var context by mutableStateOf<Context>(target)
        var owner by mutableStateOf<LifecycleOwner>(Owner())
        var shown by mutableStateOf(true)
        var unrelated by mutableStateOf(0)
        var settings = TimestampSettings(Locale.US, false, UTC)
        var subscriptions = 0
        var unsubscriptions = 0
        var refresh: () -> Unit = {}
        val read: (Context) -> TimestampSettings = { settings }
        val subscribe: (Context, LifecycleOwner?, () -> Unit) -> (() -> Unit) = { _, _, callback ->
            subscriptions++
            refresh = callback
            { unsubscriptions++ }
        }
        compose.setContent {
            if (shown) {
                val formatter = rememberAndroidTimestampFormatter(
                    context,
                    owner,
                    context.resources.configuration,
                    read,
                    subscribe,
                    unavailableLabel = "Unavailable",
                )
                MaterialTheme {
                    Column {
                        Text(chatClockLabel(EPOCH.toDouble(), formatter), Modifier.testTag(CLOCK_TAG))
                        Text(unrelated.toString())
                    }
                }
            }
        }
        assertEquals(
            "8:13 PM",
            compose.onNodeWithTag(CLOCK_TAG).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
                .replace('\u202F', ' ').replace('\u00A0', ' '),
        )
        compose.runOnIdle { unrelated++ }
        compose.waitForIdle()
        assertEquals(1, subscriptions)
        assertEquals(0, unsubscriptions)
        compose.runOnIdle {
            settings = TimestampSettings(Locale.GERMANY, true, UTC)
            refresh()
        }
        compose.onNodeWithTag(CLOCK_TAG).assertTextEquals("20:13")
        assertEquals(1, subscriptions)
        compose.runOnIdle {
            settings = TimestampSettings(Locale.GERMANY, true, ZoneId.of("America/Los_Angeles"))
            refresh()
        }
        compose.onNodeWithTag(CLOCK_TAG).assertTextEquals("13:13")
        compose.runOnIdle { context = ContextWrapper(target) }
        compose.waitForIdle()
        assertEquals(2, subscriptions)
        assertEquals(1, unsubscriptions)
        compose.runOnIdle { owner = Owner() }
        compose.waitForIdle()
        assertEquals(3, subscriptions)
        assertEquals(2, unsubscriptions)
        compose.runOnIdle { shown = false }
        compose.waitForIdle()
        assertEquals(3, unsubscriptions)
    }

    @Test
    fun nativeCallbacksUseTheSettingAndTimezoneMetadataAndResumeFilter() {
        var refreshes = 0
        val callbacks = TimestampSettingsCallbacks { refreshes++ }
        assertEquals(Uri.parse("content://settings/system/time_12_24"), callbacks.settingUri)
        assertEquals(1, callbacks.timezoneFilter.countActions())
        assertEquals("android.intent.action.TIMEZONE_CHANGED", callbacks.timezoneFilter.getAction(0))
        callbacks.observer.onChange(false)
        callbacks.observer.onChange(false, callbacks.settingUri)
        callbacks.receiver.onReceive(null, Intent(Intent.ACTION_TIMEZONE_CHANGED))
        callbacks.resumeObserver.onStateChanged(Owner(), Lifecycle.Event.ON_PAUSE)
        assertEquals(3, refreshes)
        callbacks.resumeObserver.onStateChanged(Owner(), Lifecycle.Event.ON_RESUME)
        assertEquals(4, refreshes)
    }

    @Test
    fun actualFactoryReadsTheAppResourceLocaleWithoutARefreshSignal() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        fun localized(locale: Locale): Context = target.createConfigurationContext(
            Configuration(target.resources.configuration).apply { setLocale(locale) },
        )
        var context by mutableStateOf(localized(Locale.US))
        var shown by mutableStateOf(true)
        val dateEpoch = LocalDate.of(2026, 8, 15).atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()
        compose.setContent {
            if (shown) {
                CompositionLocalProvider(
                    LocalContext provides context,
                    LocalConfiguration provides context.resources.configuration,
                ) {
                    val formatter = rememberTimestampFormatter()
                    MaterialTheme {
                        Text(formatter.date(dateEpoch) ?: formatter.unavailable, Modifier.testTag(CLOCK_TAG))
                    }
                }
            }
        }
        compose.onNodeWithTag(CLOCK_TAG).assertTextEquals("Aug 15, 2026")
        compose.runOnIdle { context = localized(Locale.GERMANY) }
        compose.onNodeWithTag(CLOCK_TAG).assertTextEquals("15.08.2026")
        val actual = readTimestampSettings(context)
        assertEquals(Locale.GERMANY, actual.locale)
        assertEquals(android.text.format.DateFormat.is24HourFormat(context), actual.is24Hour)
        assertEquals(ZoneId.systemDefault(), actual.zone)
        compose.runOnIdle { shown = false }
        compose.waitForIdle()
    }

    @Test
    fun realSubscriptionReceivesLifecycleResumeAndUnsubscribes() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = Owner()
        var refreshes = 0
        compose.runOnIdle {
            val unsubscribe = subscribeTimestampSettings(target, owner) { refreshes++ }
            val lifecycle = owner.lifecycle as LifecycleRegistry
            try {
                lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
                lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
                lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
                assertEquals(1, refreshes)
            } finally {
                unsubscribe()
            }
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            assertEquals(1, refreshes)
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
    }

    @Test
    fun hotFormatterReplacementUpdatesChartLabelsAndRestoresPixels() {
        var formatter by mutableStateOf<TimestampFormatter>(
            AndroidTimestampFormatter(Locale.US, false, UTC, "Unavailable"),
        )
        var clockWidth = 0
        val chartEpoch = Instant.parse("2026-08-16T00:30:00Z").epochSecond
        val points = listOf(point(chartEpoch, 10), point(chartEpoch + 30, 30))
        compose.setContent {
            CompositionLocalProvider(LocalTimestampFormatter provides formatter) {
                MaterialTheme {
                    Column(Modifier.width(320.dp).testTag(CAPTURE_TAG)) {
                        val current = LocalTimestampFormatter.current
                        Text(
                            chatClockLabel(EPOCH.toDouble(), current),
                            Modifier.testTag(CLOCK_TAG).onSizeChanged { clockWidth = it.width },
                        )
                        MetricChartView(title = "Timestamp fixture", points = points, unit = "ms")
                    }
                }
            }
        }
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithText("Aug 16").fetchSemanticsNodes().isNotEmpty())
        val originalWidth = clockWidth
        val original = capture()
        compose.runOnIdle { formatter = AndroidTimestampFormatter(Locale.GERMANY, true, UTC, "Unavailable") }
        compose.onNodeWithTag(CLOCK_TAG).assertTextEquals("20:13")
        compose.waitForIdle()
        assertTrue("Current clock preference updates measured text width", clockWidth != originalWidth)
        assertTrue(compose.onAllNodesWithText("16. Aug.").fetchSemanticsNodes().isNotEmpty())
        compose.onAllNodesWithText("Aug 16").assertCountEquals(0)
        compose.runOnIdle {
            formatter =
                AndroidTimestampFormatter(Locale.GERMANY, true, ZoneId.of("America/Los_Angeles"), "Unavailable")
        }
        compose.onNodeWithTag(CLOCK_TAG).assertTextEquals("13:13")
        assertTrue(compose.onAllNodesWithText("15. Aug.").fetchSemanticsNodes().isNotEmpty())
        compose.onAllNodesWithText("16. Aug.").assertCountEquals(0)
        compose.runOnIdle { formatter = AndroidTimestampFormatter(Locale.US, false, UTC, "Unavailable") }
        assertTrue(compose.onAllNodesWithText("Aug 16").fetchSemanticsNodes().isNotEmpty())
        val restored = capture()
        assertEquals(originalWidth, clockWidth)
        assertTrue("Restored locale/hour/zone has identical pixels", original.sameAs(restored))
    }

    @Test
    fun acceptedExtremePreviewShowsOneGeneratedFallbackAndRecovers() {
        val unavailable =
            runBlocking {
                ApplicationProvider.getApplicationContext<Context>().getString(R.string.android_timestamp_unavailable)
            }
        val formatter = AndroidTimestampFormatter(Locale.US, true, UTC, unavailable)
        val extreme = 1e15
        val (extremePreview, recoveredPreview) = TestRustRuntime("mc1-timestamp-preview-").use { runtime ->
            runBlocking {
                runtime.previewBackupJson(buildBackupFixtureJson(exportDate = extreme)) to
                    runtime.previewBackupJson(buildBackupFixtureJson(exportDate = EPOCH.toDouble()))
            }
        }
        var preview by mutableStateOf(extremePreview)
        compose.setContent {
            CompositionLocalProvider(LocalTimestampFormatter provides formatter) {
                MaterialTheme {
                    Column(Modifier.width(320.dp).testTag(CAPTURE_TAG)) {
                        BackupImportSheetBody(
                            phase = BackupImportSheetPhase.PREVIEW,
                            preview = preview,
                            importResult = null,
                            failure = null,
                            isCancellingImport = false,
                        )
                    }
                }
            }
        }
        compose.onAllNodesWithText(unavailable, useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithText(unavailable, useUnmergedTree = true).assertIsDisplayed()
        assertEquals(extreme, preview.exportDateEpochSeconds, 0.0)
        assertTrue(canCommitBackupImport(preview.manifestValid, isRadioConnected = false))
        compose.runOnIdle { preview = recoveredPreview }
        compose.onNodeWithText("Aug 15, 2026, 20:13", useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithText(unavailable, useUnmergedTree = true).assertCountEquals(0)
        assertEquals(EPOCH.toDouble(), preview.exportDateEpochSeconds, 0.0)
        assertTrue(canCommitBackupImport(preview.manifestValid, isRadioConnected = false))
        assertEquals(extreme, extremePreview.exportDateEpochSeconds, 0.0)
    }

    @Test
    fun fallbackOnlyReplacementUpdatesTheFactoryWithoutResubscribing() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = Owner()
        var label by mutableStateOf("First unavailable")
        var shown by mutableStateOf(true)
        var subscriptions = 0
        var unsubscriptions = 0
        var reads = 0
        var current: TimestampFormatter? = null
        val read: (Context) -> TimestampSettings = {
            reads++
            TimestampSettings(Locale.US, true, UTC)
        }
        val subscribe: (Context, LifecycleOwner?, () -> Unit) -> (() -> Unit) = { _, _, _ ->
            subscriptions++
            { unsubscriptions++ }
        }
        compose.setContent {
            if (shown) {
                val formatter = rememberAndroidTimestampFormatter(
                    target,
                    owner,
                    target.resources.configuration,
                    read,
                    subscribe,
                    unavailableLabel = label,
                )
                current = formatter
                MaterialTheme {
                    Column(Modifier.width(320.dp).testTag(CAPTURE_TAG)) {
                        Text(chatMonthDayLabel(Long.MAX_VALUE, formatter), Modifier.testTag(CLOCK_TAG))
                    }
                }
            }
        }
        compose.onNodeWithTag(CLOCK_TAG).assertTextEquals("First unavailable")
        val initial = current
        val original = capture()
        compose.runOnIdle { label = "Second unavailable" }
        compose.onNodeWithTag(CLOCK_TAG).assertTextEquals("Second unavailable")
        assertNotSame(initial, current)
        assertEquals(1, reads)
        assertEquals(1, subscriptions)
        assertEquals(0, unsubscriptions)
        compose.runOnIdle { label = "First unavailable" }
        compose.onNodeWithTag(CLOCK_TAG).assertTextEquals("First unavailable")
        val restored = capture()
        assertTrue("Restored fallback has identical pixels", original.sameAs(restored))
        assertEquals(1, reads)
        assertEquals(1, subscriptions)
        assertEquals(0, unsubscriptions)
        compose.runOnIdle { shown = false }
        compose.waitForIdle()
        assertEquals(1, unsubscriptions)
    }

    @Test
    fun heldScrubUsesTheHotFormatterAndMatchesAFreshGesture() {
        val unavailable =
            runBlocking {
                ApplicationProvider.getApplicationContext<Context>().getString(R.string.android_timestamp_unavailable)
            }
        val american = AndroidTimestampFormatter(Locale.US, false, UTC, unavailable)
        val german = AndroidTimestampFormatter(Locale.GERMANY, true, UTC, unavailable)
        var formatter by mutableStateOf<TimestampFormatter>(american)
        val points = listOf(point(EPOCH, 10), point(EPOCH + 30, 30))
        var held: HeldTouch? = null
        compose.setContent {
            CompositionLocalProvider(LocalTimestampFormatter provides formatter) {
                MaterialTheme {
                    MetricChartView(
                        title = SCRUB_TITLE,
                        points = points,
                        unit = "ms",
                        modifier = Modifier.width(320.dp).testTag(CAPTURE_TAG),
                    )
                }
            }
        }
        val plot = compose.onNodeWithContentDescription(SCRUB_TITLE)
        val chart = compose.onNodeWithTag(CAPTURE_TAG)
        val beforeText = LocationReportFormat.absoluteTime((EPOCH + 30).toDouble(), american)
        val afterText = LocationReportFormat.absoluteTime((EPOCH + 30).toDouble(), german)
        assertFalse("The expected drawn timestamp changes", beforeText == afterText)
        try {
            val idleAmerican = capture(chart)
            held = touchAtPlot(plot)
            sendTouch(held, MotionEvent.ACTION_DOWN)
            awaitHeldPlot(chart, idleAmerican)
            val heldAmerican = capture(chart)
            sendTouch(held, MotionEvent.ACTION_UP)
            held = null
            assertTrue("US release restores idle pixels", idleAmerican.sameAs(capture(chart)))

            compose.runOnIdle { formatter = german }
            val idleGerman = capture(chart)
            compose.runOnIdle { formatter = american }
            assertTrue("US settings restore idle pixels", idleAmerican.sameAs(capture(chart)))
            held = touchAtPlot(plot)
            sendTouch(held, MotionEvent.ACTION_DOWN)
            awaitHeldPlot(chart, idleAmerican)
            assertTrue("A second US hold has the same chip", heldAmerican.sameAs(capture(chart)))
            val heldSize = plot.fetchSemanticsNode().size
            compose.runOnIdle { formatter = german }
            val hotGerman = capture(chart)
            assertEquals("The plot geometry stays unchanged", heldSize, plot.fetchSemanticsNode().size)
            assertFalse("The held chip uses the new timestamp", heldAmerican.sameAs(hotGerman))
            assertFalse("The same DOWN remains visibly held", idleGerman.sameAs(hotGerman))
            sendTouch(held, MotionEvent.ACTION_UP)
            held = null
            assertTrue("Hot German release restores idle pixels", idleGerman.sameAs(capture(chart)))

            held = touchAtPlot(plot)
            sendTouch(held, MotionEvent.ACTION_DOWN)
            awaitHeldPlot(chart, idleGerman)
            val freshGerman = capture(chart)
            assertTrue("Hot held pixels equal a fresh German held reference", hotGerman.sameAs(freshGerman))
            sendTouch(held, MotionEvent.ACTION_UP)
            held = null
            assertTrue("Fresh German release restores idle pixels", idleGerman.sameAs(capture(chart)))
        } finally {
            held?.let { sendTouch(it, MotionEvent.ACTION_UP) }
        }
    }

    private fun touchAtPlot(plot: SemanticsNodeInteraction): HeldTouch {
        compose.waitForIdle()
        val node = plot.fetchSemanticsNode()
        assertTrue("Plot has useful geometry", node.size.width > 0 && node.size.height > 0)
        val position = node.positionOnScreen + Offset(node.size.width * SCRUB_X_FRACTION, node.size.height / 2f)
        return HeldTouch(SystemClock.uptimeMillis(), position)
    }

    private fun sendTouch(touch: HeldTouch, action: Int) {
        val eventTime = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(touch.downTime, eventTime, action, touch.position.x, touch.position.y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            InstrumentationRegistry.getInstrumentation().sendPointerSync(event)
        } finally {
            event.recycle()
        }
    }

    private fun awaitHeldPlot(plot: SemanticsNodeInteraction, idle: Bitmap) {
        compose.waitUntil(timeoutMillis = SCRUB_TIMEOUT_MS) {
            !idle.sameAs(plot.captureToImage().asAndroidBitmap())
        }
    }

    private fun capture(node: SemanticsNodeInteraction = compose.onNodeWithTag(CAPTURE_TAG)): Bitmap {
        compose.waitForIdle()
        return node.captureToImage().asAndroidBitmap()
    }

    private class HeldTouch(val downTime: Long, val position: Offset)

    private class Owner : LifecycleOwner {
        override val lifecycle: Lifecycle = LifecycleRegistry(this)
    }

    private companion object {
        const val CLOCK_TAG = "timestamp-clock"
        const val CAPTURE_TAG = "timestamp-chart"
        const val SCRUB_TITLE = "Timestamp held fixture"
        const val SCRUB_X_FRACTION = 0.75f
        const val SCRUB_TIMEOUT_MS = 5_000L
        val UTC: ZoneId = ZoneId.of("UTC")
        val EPOCH: Long = Instant.parse("2026-08-15T20:13:00Z").epochSecond
        val ID = Uuid.normalized("BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB")
        fun point(epoch: Long, rtt: Int) = TelemetryChartPoint(ID, epoch.toDouble(), rtt.toDouble())
    }
}
