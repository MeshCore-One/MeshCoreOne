package one.meshcore.remotenode.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import one.meshcore.chat.ui.TimestampFormatting
import one.meshcore.model.Uuid
import one.meshcore.remotenode.TelemetryChartPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.hypot

@RunWith(AndroidJUnit4::class)
class MetricChartInteractionInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()

    private var chartShown by mutableStateOf(true)
    private var chartWidth by mutableStateOf(CHART_WIDTH)
    private var chartDark by mutableStateOf(false)

    @Test
    fun aQuarterSecondHoldShowsTheNearestValueAndReleaseRestoresTheLatest() {
        showChart { SAMPLES }
        capture("resting")
        val plot = compose.onNodeWithContentDescription(TITLE)
        plot.performTouchInput {
            down(center)
            advanceEventTime(HOLD_MILLIS)
            moveTo(center, delayMillis = 0)
        }
        try {
            compose.onNodeWithText("20 V").assertExists()
            capture("held")
        } finally {
            plot.performTouchInput { up() }
        }
        compose.onNodeWithText("20 V").assertDoesNotExist()
        compose.onNodeWithText("30 V").assertExists()
        capture("released")
    }

    @Test
    fun replacingSamplesUpdatesAStationaryHeldReadout() {
        var samples by mutableStateOf(SAMPLES)
        showChart { samples }
        val plot = compose.onNodeWithContentDescription(TITLE)
        plot.performTouchInput {
            down(center)
            advanceEventTime(HOLD_MILLIS)
            moveTo(center, delayMillis = 0)
        }
        try {
            compose.onNodeWithText("20 V").assertExists()
            compose.runOnIdle {
                samples = samples.map { if (it.timestampSeconds == MIDDLE_TIME) it.copy(value = 21.0) else it }
            }
            compose.onNodeWithText("21 V").assertExists()
            capture("live-replaced")
            compose.onNodeWithText("20 V").assertDoesNotExist()
        } finally {
            plot.performTouchInput { up() }
        }
        compose.onNodeWithText("30 V").assertExists()
    }

    @Test
    fun draggingChangesPointsAndCancelRestoresScrolling() {
        val scroll = ChartScrubScrollState()
        showChart(scroll) { SAMPLES }
        val plot = compose.onNodeWithContentDescription(TITLE)
        plot.performTouchInput {
            down(center)
            advanceEventTime(HOLD_MILLIS)
            moveTo(center, delayMillis = 0)
        }
        try {
            compose.onNodeWithText("20 V").assertExists()
            compose.runOnIdle { assertTrue(scroll.isScrubbing) }
            plot.performTouchInput { moveTo(topRight) }
            compose.onNodeWithText("30 V").assertExists()
            capture("drag-right")
            plot.performTouchInput { moveTo(topLeft) }
            compose.onNodeWithText("10 V").assertExists()
            capture("drag-left")
        } finally {
            plot.performTouchInput { cancel() }
        }
        compose.runOnIdle { assertFalse(scroll.isScrubbing) }
        compose.onNodeWithText("30 V").assertExists()
        capture("cancelled")
    }

    @Test
    fun losingEnoughDataReleasesTheHeldChartOwner() {
        val scroll = ChartScrubScrollState()
        var samples by mutableStateOf(SAMPLES)
        showChart(scroll) { samples }
        val plot = compose.onNodeWithContentDescription(TITLE)
        plot.performTouchInput {
            down(center)
            advanceEventTime(HOLD_MILLIS)
            moveTo(center, delayMillis = 0)
        }
        compose.onNodeWithText("20 V").assertExists()
        compose.runOnIdle { samples = emptyList() }
        compose.runOnIdle { assertFalse(scroll.isScrubbing) }
        compose.onNodeWithContentDescription(TITLE).assertDoesNotExist()
        compose.onNodeWithText("20 V").assertDoesNotExist()
    }

    @Test
    fun aMultiPointLineHasAVisibleDotAtItsInteriorSample() {
        showChart(matchGridToSurface = true) { SAMPLES }
        val pixels = compose.onNodeWithContentDescription(TITLE).captureToImage().toPixelMap()
        val domains = metricChartDomains(SAMPLES, emptyList(), VALUE_DOMAIN)
        check(domains != null)
        val diameter = with(compose.density) { POINT_DIAMETER.dp.roundToPx().toFloat() }
        val radius = diameter / POINT_CENTER_DIVISOR
        val centers = FloatArray(SAMPLES.size * POINT_COORDINATE_COUNT)
        val width = pixels.width.toFloat()
        val height = pixels.height.toFloat()
        SAMPLES.forEachIndexed { index, sample ->
            writeMetricChartCenter(
                centers,
                index * POINT_COORDINATE_COUNT,
                metricChartPlotX(sample.timestampSeconds, domains.time.start, domains.time.endInclusive, width),
                metricChartPlotY(sample.value, domains.value.start, domains.value.endInclusive, height),
                diameter,
            )
        }
        val interiorSlot = POINT_COORDINATE_COUNT
        val marker = pixels[centers[interiorSlot].toInt(), centers[interiorSlot + POINT_Y_OFFSET].toInt()]
        assertEquals("An interior sample has a solid symbol beyond the thin line", Color.Magenta, marker)
        val lineX = (centers[0] + centers[interiorSlot]) / 2f
        val lineY = (centers[POINT_Y_OFFSET] + centers[interiorSlot + POINT_Y_OFFSET]) / 2f
        SAMPLES.indices.forEach { index ->
            val slot = index * POINT_COORDINATE_COUNT
            val distance = hypot(
                (lineX - centers[slot]).toDouble(),
                (lineY - centers[slot + POINT_Y_OFFSET]).toDouble(),
            )
            assertTrue("The line sample must sit outside marker $index", distance > radius)
        }
        val line = pixels[lineX.toInt(), lineY.toInt()]
        val expected = Color.Magenta.copy(alpha = SINGLE_SERIES_ALPHA).compositeOver(Color.White)
        assertEquals("Line red", expected.red, line.red, CHANNEL_TOLERANCE)
        assertEquals("Line green", expected.green, line.green, CHANNEL_TOLERANCE)
        assertEquals("Line blue", expected.blue, line.blue, CHANNEL_TOLERANCE)
        assertTrue("A line pixel outside every marker stays off the solid symbol", line != Color.Magenta)
    }

    @Test
    fun anIrregularGapStaysOnItsTimeAndAFixedDomainClipsTheOutlier() {
        showChart(matchGridToSurface = true) { IRREGULAR }
        val pixels = compose.onNodeWithContentDescription(TITLE).captureToImage().toPixelMap()
        val domains = metricChartDomains(IRREGULAR, emptyList(), VALUE_DOMAIN)
        check(domains != null)
        assertEquals(IRREGULAR.first().timestampSeconds, domains.time.start, EXACT_DOMAIN)
        assertEquals(IRREGULAR.last().timestampSeconds, domains.time.endInclusive, EXACT_DOMAIN)
        assertEquals(VALUE_DOMAIN.start, domains.value.start, EXACT_DOMAIN)
        assertEquals(VALUE_DOMAIN.endInclusive, domains.value.endInclusive, EXACT_DOMAIN)
        val diameter = with(compose.density) { POINT_DIAMETER.dp.roundToPx().toFloat() }
        val radius = diameter / POINT_CENTER_DIVISOR
        val width = pixels.width.toFloat()
        val height = pixels.height.toFloat()
        val centers = FloatArray(IRREGULAR.size * POINT_COORDINATE_COUNT)
        IRREGULAR.forEachIndexed { index, sample ->
            writeMetricChartCenter(
                centers,
                index * POINT_COORDINATE_COUNT,
                metricChartPlotX(sample.timestampSeconds, domains.time.start, domains.time.endInclusive, width),
                metricChartPlotY(sample.value, domains.value.start, domains.value.endInclusive, height),
                diameter,
            )
        }
        val earlySlot = POINT_COORDINATE_COUNT
        val marker = pixels[centers[earlySlot].toInt(), centers[earlySlot + POINT_Y_OFFSET].toInt()]
        assertEquals("The closer sample sits on its timestamp", Color.Magenta, marker)
        val outlierSlot = earlySlot + POINT_COORDINATE_COUNT
        assertColumnHasNoMarker(pixels, centers[outlierSlot], radius)
    }

    @Test
    fun aWiderDomainMovesTheSameSampleDownThePlot() {
        showChart(matchGridToSurface = true, yDomain = EXPANDED_DOMAIN) { IRREGULAR }
        val pixels = compose.onNodeWithContentDescription(TITLE).captureToImage().toPixelMap()
        val domains = metricChartDomains(IRREGULAR, emptyList(), EXPANDED_DOMAIN)
        check(domains != null)
        assertEquals(EXPANDED_DOMAIN.start, domains.value.start, EXACT_DOMAIN)
        assertEquals(EXPANDED_DOMAIN.endInclusive, domains.value.endInclusive, EXACT_DOMAIN)
        val diameter = with(compose.density) { POINT_DIAMETER.dp.roundToPx().toFloat() }
        val center = FloatArray(POINT_COORDINATE_COUNT)
        writeMetricChartCenter(
            center,
            0,
            metricChartPlotX(
                IRREGULAR[1].timestampSeconds,
                domains.time.start,
                domains.time.endInclusive,
                pixels.width.toFloat(),
            ),
            metricChartPlotY(
                IN_DOMAIN_VALUE,
                domains.value.start,
                domains.value.endInclusive,
                pixels.height.toFloat(),
            ),
            diameter,
        )
        val moved = pixels[center[0].toInt(), center[POINT_Y_OFFSET].toInt()]
        assertEquals("A wider domain moves the same sample down the plot", Color.Magenta, moved)
    }

    @Test
    fun anEmptySeriesShowsTheCheckBackAndNoPlot() {
        showChart { emptyList() }
        compose.onNodeWithContentDescription(TITLE).assertDoesNotExist()
        compose.onNodeWithText(CHECK_BACK_SNIPPET, substring = true).assertExists()
        compose.onNodeWithText(SINGLE_VALUE_TEXT).assertDoesNotExist()
    }

    @Test
    fun oneSampleShowsItsValueAndNoPlot() {
        showChart { SINGLE }
        compose.onNodeWithContentDescription(TITLE).assertDoesNotExist()
        compose.onAllNodesWithText(SINGLE_VALUE_TEXT).assertCountEquals(SINGLE_VALUE_SURFACES)
        compose.onNodeWithText(CHECK_BACK_SNIPPET, substring = true).assertExists()
    }

    @Test
    fun aSecondSeriesKeepsItsOwnMarker() {
        showChart(matchGridToSurface = true, secondary = PEER_SECONDARY) { PEER_PRIMARY }
        val pixels = compose.onNodeWithContentDescription(TITLE).captureToImage().toPixelMap()
        val domains = metricChartDomains(PEER_PRIMARY, PEER_SECONDARY, VALUE_DOMAIN)
        check(domains != null)
        assertEquals(PEER_SECONDARY.first().timestampSeconds, domains.time.start, EXACT_DOMAIN)
        assertEquals(PEER_PRIMARY.last().timestampSeconds, domains.time.endInclusive, EXACT_DOMAIN)
        assertEquals(VALUE_DOMAIN.start, domains.value.start, EXACT_DOMAIN)
        assertEquals(VALUE_DOMAIN.endInclusive, domains.value.endInclusive, EXACT_DOMAIN)
        val diameter = with(compose.density) { POINT_DIAMETER.dp.roundToPx().toFloat() }
        assertPlotMarker(pixels, PEER_PRIMARY.first(), domains, diameter, Color.Magenta)
        assertPlotMarker(pixels, PEER_SECONDARY[1], domains, diameter, Color.Cyan)
    }

    @Test
    fun aNewSampleReplacesTheAccessibleCurrentValueAndKeepsThePlotTitle() {
        var samples by mutableStateOf(SAMPLES)
        showChart { samples }
        compose.onNodeWithContentDescription(TITLE).assertExists()
        compose.onNodeWithText(CURRENT_VALUE_TEXT).assertExists()
        compose.runOnIdle {
            samples = SAMPLES.dropLast(1) + SAMPLES.last().copy(value = REPLACED_VALUE)
        }
        compose.onNodeWithContentDescription(TITLE).assertExists()
        compose.onNodeWithText(REPLACED_VALUE_TEXT).assertExists()
        compose.onNodeWithText(CURRENT_VALUE_TEXT).assertDoesNotExist()
    }

    @Test
    fun aHiddenChartReturnsOnePlotAndKeepsTheCurrentValue() {
        showChart { SAMPLES }
        compose.onAllNodesWithContentDescription(TITLE).assertCountEquals(ONE_PLOT)
        compose.onNodeWithText(CURRENT_VALUE_TEXT).assertExists()
        compose.runOnIdle { chartShown = false }
        compose.onAllNodesWithContentDescription(TITLE).assertCountEquals(NO_PLOT)
        compose.onNodeWithText(CURRENT_VALUE_TEXT).assertDoesNotExist()
        compose.runOnIdle { chartShown = true }
        compose.onAllNodesWithContentDescription(TITLE).assertCountEquals(ONE_PLOT)
        compose.onNodeWithText(CURRENT_VALUE_TEXT).assertExists()
    }

    @Test
    fun aLongRunOfSamplesKeepsOnePlotAndTheLatestValue() {
        var samples by mutableStateOf(SAMPLES)
        val finalValue = SAMPLES.last().value + PROLONGED_APPENDS
        check(finalValue == PROLONGED_FINAL_VALUE)
        showChart { samples }
        compose.onAllNodesWithContentDescription(TITLE).assertCountEquals(ONE_PLOT)
        compose.onNodeWithText(CURRENT_VALUE_TEXT).assertExists()
        val start = SAMPLES.last()
        repeat(PROLONGED_APPENDS) { index ->
            val step = index + 1
            compose.runOnIdle {
                samples = samples + TelemetryChartPoint(
                    SAMPLE_ID,
                    start.timestampSeconds + step * PROLONGED_STEP_SECONDS,
                    start.value + step,
                )
            }
            if (step == FIRST_PROLONGED_STEP) {
                compose.onNodeWithText(REPLACED_VALUE_TEXT).assertExists()
                compose.onNodeWithText(CURRENT_VALUE_TEXT).assertDoesNotExist()
            }
        }
        compose.onAllNodesWithContentDescription(TITLE).assertCountEquals(ONE_PLOT)
        compose.onNodeWithText(PROLONGED_VALUE_TEXT).assertExists()
        compose.onNodeWithText(CURRENT_VALUE_TEXT).assertDoesNotExist()
    }

    @Test
    fun aNarrowerChartKeepsTheSampleOnItsTime() {
        showChart(matchGridToSurface = true) { SAMPLES }
        val wide = compose.onNodeWithContentDescription(TITLE).captureToImage().toPixelMap()
        val domains = metricChartDomains(SAMPLES, emptyList(), VALUE_DOMAIN)
        check(domains != null)
        val diameter = with(compose.density) { POINT_DIAMETER.dp.roundToPx().toFloat() }
        assertPlotMarker(wide, SAMPLES[MIDDLE_SAMPLE], domains, diameter, Color.Magenta)
        compose.runOnIdle { chartWidth = NARROW_CHART_WIDTH }
        val narrow = compose.onNodeWithContentDescription(TITLE).captureToImage().toPixelMap()
        assertTrue(narrow.width < wide.width)
        assertPlotMarker(narrow, SAMPLES[MIDDLE_SAMPLE], domains, diameter, Color.Magenta)
    }

    @Test
    fun aSingleSeriesLineKeepsItsTreatmentInLightAndDark() {
        showChart(matchGridToSurface = true) { SAMPLES }
        assertShippedSingleSeriesLine(LIGHT_SURFACE)
        compose.runOnIdle { chartDark = true }
        assertShippedSingleSeriesLine(DARK_SURFACE)
        compose.runOnIdle { chartDark = false }
        assertShippedSingleSeriesLine(LIGHT_SURFACE)
    }

    private fun showChart(
        scroll: ChartScrubScrollState? = null,
        matchGridToSurface: Boolean = false,
        yDomain: ClosedRange<Double> = VALUE_DOMAIN,
        secondary: List<TelemetryChartPoint> = emptyList(),
        samples: () -> List<TelemetryChartPoint>,
    ) {
        compose.setContent {
            TimestampFormatting {
                val surface = if (chartDark) DARK_SURFACE else LIGHT_SURFACE
                val scheme = chartScheme(surface, matchGridToSurface, secondary.isNotEmpty(), chartDark)
                MaterialTheme(colorScheme = scheme) {
                    CompositionLocalProvider(LocalChartScrubScrollState provides scroll) {
                        Surface(Modifier.width(chartWidth.dp).testTag(CAPTURE_TAG)) {
                            if (chartShown) {
                                MetricChartView(
                                    TITLE,
                                    samples(),
                                    "V",
                                    secondaryPoints = secondary,
                                    yAxisDomain = yDomain,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun chartScheme(
        surface: Color,
        matchGridToSurface: Boolean,
        hasSecondary: Boolean,
        dark: Boolean,
    ): ColorScheme {
        val primary = Color.Magenta
        val tertiary = Color.Cyan
        return when {
            dark && matchGridToSurface && hasSecondary -> darkColorScheme(
                primary = primary,
                tertiary = tertiary,
                surface = surface,
                outlineVariant = surface,
            )
            dark && matchGridToSurface -> darkColorScheme(
                primary = primary,
                surface = surface,
                outlineVariant = surface,
            )
            dark -> darkColorScheme(primary = primary, surface = surface)
            matchGridToSurface && hasSecondary -> lightColorScheme(
                primary = primary,
                tertiary = tertiary,
                surface = surface,
                outlineVariant = surface,
            )
            matchGridToSurface -> lightColorScheme(
                primary = primary,
                surface = surface,
                outlineVariant = surface,
            )
            else -> lightColorScheme(primary = primary, surface = surface)
        }
    }

    private fun assertShippedSingleSeriesLine(background: Color) {
        val pixels = compose.onNodeWithContentDescription(TITLE).captureToImage().toPixelMap()
        val domains = metricChartDomains(SAMPLES, emptyList(), VALUE_DOMAIN)
        check(domains != null)
        val diameter = with(compose.density) { POINT_DIAMETER.dp.roundToPx().toFloat() }
        val radius = diameter / POINT_CENTER_DIVISOR
        val centers = FloatArray(SAMPLES.size * POINT_COORDINATE_COUNT)
        val width = pixels.width.toFloat()
        val height = pixels.height.toFloat()
        SAMPLES.forEachIndexed { index, sample ->
            writeMetricChartCenter(
                centers,
                index * POINT_COORDINATE_COUNT,
                metricChartPlotX(sample.timestampSeconds, domains.time.start, domains.time.endInclusive, width),
                metricChartPlotY(sample.value, domains.value.start, domains.value.endInclusive, height),
                diameter,
            )
        }
        val interiorSlot = POINT_COORDINATE_COUNT
        val marker = pixels[centers[interiorSlot].toInt(), centers[interiorSlot + POINT_Y_OFFSET].toInt()]
        assertEquals(Color.Magenta, marker)
        val lineX = (centers[0] + centers[interiorSlot]) / 2f
        val lineY = (centers[POINT_Y_OFFSET] + centers[interiorSlot + POINT_Y_OFFSET]) / 2f
        SAMPLES.indices.forEach { index ->
            val slot = index * POINT_COORDINATE_COUNT
            val distance = hypot(
                (lineX - centers[slot]).toDouble(),
                (lineY - centers[slot + POINT_Y_OFFSET]).toDouble(),
            )
            assertTrue(distance > radius)
        }
        val line = pixels[lineX.toInt(), lineY.toInt()]
        val expected = Color.Magenta.copy(alpha = SINGLE_SERIES_ALPHA).compositeOver(background)
        assertEquals(expected.red, line.red, CHANNEL_TOLERANCE)
        assertEquals(expected.green, line.green, CHANNEL_TOLERANCE)
        assertEquals(expected.blue, line.blue, CHANNEL_TOLERANCE)
    }

    private fun assertPlotMarker(
        pixels: PixelMap,
        sample: TelemetryChartPoint,
        domains: MetricChartDomains,
        diameter: Float,
        expected: Color,
    ) {
        val center = FloatArray(POINT_COORDINATE_COUNT)
        writeMetricChartCenter(
            center,
            0,
            metricChartPlotX(
                sample.timestampSeconds,
                domains.time.start,
                domains.time.endInclusive,
                pixels.width.toFloat(),
            ),
            metricChartPlotY(
                sample.value,
                domains.value.start,
                domains.value.endInclusive,
                pixels.height.toFloat(),
            ),
            diameter,
        )
        val x = center[0]
        val y = center[POINT_Y_OFFSET]
        assertTrue(x >= 0f && y >= 0f && x < pixels.width && y < pixels.height)
        assertEquals(expected, pixels[x.toInt(), y.toInt()])
    }

    private fun assertColumnHasNoMarker(pixels: PixelMap, x: Float, radius: Float) {
        val first = (x - radius).toInt().coerceAtLeast(0)
        val last = x.toInt().coerceAtMost(pixels.width - 1)
        assertTrue("The outlier column is inside the plot", first <= last)
        for (column in first..last) {
            for (row in 0 until pixels.height) {
                assertTrue(
                    "The outlier timestamp has no symbol inside the plot",
                    pixels[column, row] != Color.Magenta,
                )
            }
        }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val root = compose.onNodeWithTag(CAPTURE_TAG)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        File(context.cacheDir, "metric-library-$name.txt").writeText(root.printToString())
        val bitmap = root.captureToImage().asAndroidBitmap()
        File(context.cacheDir, "metric-library-$name.png").outputStream().use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, it))
        }
    }

    private companion object {
        const val CAPTURE_TAG = "metric-capture"
        const val PNG_QUALITY = 100
        const val TITLE = "Voltage"
        val LIGHT_SURFACE = Color.White
        val DARK_SURFACE = Color.Black
        const val CHART_WIDTH = 320
        const val NARROW_CHART_WIDTH = 160
        const val MIDDLE_SAMPLE = 1
        const val HOLD_MILLIS = 251L
        const val CHANNEL_TOLERANCE = 2f / 255f
        const val EXACT_DOMAIN = 0.0
        const val MIDDLE_TIME = 1_700_000_060.0
        const val IRREGULAR_GAP_SECONDS = 10.0
        const val IRREGULAR_SPAN_SECONDS = 100.0
        const val IN_DOMAIN_VALUE = 20.0
        const val OUTLIER_VALUE = 80.0
        const val CHECK_BACK_SNIPPET = "Check back after your next visit"
        const val SINGLE_VALUE_TEXT = "20 V"
        const val ONE_PLOT = 1
        const val NO_PLOT = 0
        const val FIRST_PROLONGED_STEP = 1
        const val PROLONGED_APPENDS = 40
        const val PROLONGED_STEP_SECONDS = 60.0
        const val PROLONGED_FINAL_VALUE = 70.0
        const val PROLONGED_VALUE_TEXT = "70 V"
        const val CURRENT_VALUE_TEXT = "30 V"
        const val REPLACED_VALUE = 31.0
        const val REPLACED_VALUE_TEXT = "31 V"
        const val SINGLE_VALUE_SURFACES = 2
        const val PRIMARY_OFFSET_SECONDS = 20.0
        const val SECONDARY_OFFSET_SECONDS = 60.0
        const val PEER_SPAN_SECONDS = 100.0
        const val SECONDARY_VALUE = 10.0
        val VALUE_DOMAIN = 0.0..40.0
        val EXPANDED_DOMAIN = 0.0..OUTLIER_VALUE
        val SAMPLE_ID = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
        val SAMPLES = listOf(
            TelemetryChartPoint(SAMPLE_ID, MIDDLE_TIME - 60.0, 10.0),
            TelemetryChartPoint(SAMPLE_ID, MIDDLE_TIME, 20.0),
            TelemetryChartPoint(SAMPLE_ID, MIDDLE_TIME + 60.0, 30.0),
        )
        val IRREGULAR = listOf(
            TelemetryChartPoint(SAMPLE_ID, MIDDLE_TIME, IN_DOMAIN_VALUE),
            TelemetryChartPoint(SAMPLE_ID, MIDDLE_TIME + IRREGULAR_GAP_SECONDS, IN_DOMAIN_VALUE),
            TelemetryChartPoint(SAMPLE_ID, MIDDLE_TIME + IRREGULAR_SPAN_SECONDS, OUTLIER_VALUE),
        )
        val SINGLE = listOf(TelemetryChartPoint(SAMPLE_ID, MIDDLE_TIME, IN_DOMAIN_VALUE))
        val PEER_PRIMARY = listOf(
            TelemetryChartPoint(SAMPLE_ID, MIDDLE_TIME + PRIMARY_OFFSET_SECONDS, IN_DOMAIN_VALUE),
            TelemetryChartPoint(SAMPLE_ID, MIDDLE_TIME + PEER_SPAN_SECONDS, IN_DOMAIN_VALUE),
        )
        val PEER_SECONDARY = listOf(
            TelemetryChartPoint(SAMPLE_ID, MIDDLE_TIME, SECONDARY_VALUE),
            TelemetryChartPoint(SAMPLE_ID, MIDDLE_TIME + SECONDARY_OFFSET_SECONDS, SECONDARY_VALUE),
        )
    }
}
