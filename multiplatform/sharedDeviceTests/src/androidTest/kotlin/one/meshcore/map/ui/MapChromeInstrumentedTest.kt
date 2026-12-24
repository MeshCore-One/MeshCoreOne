package one.meshcore.map.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.LocaleList
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalProvidableLocaleList
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.Paragraph
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.text.resolveDefaults
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import one.meshcore.backup.ContactDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.chat.pathdetail.MessagePathDisplay
import one.meshcore.chat.pathdetail.PathHopRow
import one.meshcore.chat.pathdetail.PathHopType
import one.meshcore.chat.ui.MessagePathPresentation
import one.meshcore.chat.ui.MessagePathSheet
import one.meshcore.chat.ui.TimestampFormatting
import one.meshcore.contact.ui.ContactDetailLocationSection
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.remotenode.ui.NodeHistoryKind
import one.meshcore.remotenode.ui.TelemetryOverviewScreen
import one.meshcore.settings.ui.OfflineRegionPickerSheet
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.theme.LocalUseDarkTheme
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.MapLibre
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.compose.ui.text.intl.LocaleList as ComposeLocaleList
import java.util.Locale as JavaLocale

@RunWith(AndroidJUnit4::class)
class MapAppearancePropagationInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val renderer = MapAppearanceRecordingRenderer()

    @After
    fun cleanup() {
        scope.cancel()
    }

    @Test
    fun pathMapFollowsSavedAppearanceWhileChromeStaysLight() {
        val preferences = MapDisplayPreferencesStore(InMemoryPreferencesStore(), scope)
        preferences.setMapColorScheme(AppColorSchemePreference.DARK)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalMapLibreHostRenderer provides renderer,
                    LocalUseDarkTheme provides false,
                    LocalMapColorSchemePreference provides AppColorSchemePreference.LIGHT,
                ) {
                    MessagePathSheet(
                        presentation = path(),
                        onDismiss = {},
                        mapDisplayPreferences = preferences,
                    )
                }
            }
        }
        compose.onNodeWithTag(MAP).assertIsDisplayed()
        compose.runOnIdle { assertEquals(AppColorSchemePreference.DARK, renderer.preference) }
        compose.runOnIdle { preferences.setMapColorScheme(AppColorSchemePreference.LIGHT) }
        compose.runOnIdle { assertEquals(AppColorSchemePreference.LIGHT, renderer.preference) }
    }

    @Test
    fun pathWithoutStoreInheritsGlobalAppearanceAndOfflineState() {
        compose.setContent {
            TestRoot(AppColorSchemePreference.DARK, offline = true) {
                MessagePathSheet(presentation = path(), onDismiss = {})
            }
        }
        assertMap(AppColorSchemePreference.DARK, offline = true)
    }

    @Test
    fun locationPickerFollowsLiveGlobalAppearanceAndOfflineState() {
        val preference = mutableStateOf(AppColorSchemePreference.DARK)
        val offline = mutableStateOf(false)
        lateinit var title: String
        lateinit var latitude: String
        lateinit var longitude: String
        lateinit var save: String
        compose.setContent {
            title = stringResource(R.string.settings_location_picker_title)
            latitude = stringResource(R.string.settings_location_picker_latitude)
            longitude = stringResource(R.string.settings_location_picker_longitude)
            save = stringResource(R.string.settings_node_set_location)
            TestRoot(preference.value, offline.value) {
                LocationPickerScreen(initial = LatLng(37.77, -122.42), locationService = null, onSave = {
                }, onCancel = {})
            }
        }
        assertMap(AppColorSchemePreference.DARK, offline = false)
        compose.runOnIdle {
            preference.value = AppColorSchemePreference.LIGHT
            offline.value = true
        }
        assertMap(AppColorSchemePreference.LIGHT, offline = true)
        compose.onNode(hasText(title) and !hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText(latitude).assertIsDisplayed()
        compose.onNodeWithText(longitude).assertIsDisplayed()
        compose.onNode(hasText(save) and hasClickAction()).assertIsDisplayed()
        compose.waitForIdle()
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val file =
            File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "map-picker-appearance.png")
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    @Test
    fun offlineRegionPickerInheritsGlobalAppearanceAndOfflineState() {
        compose.setContent {
            TestRoot(AppColorSchemePreference.DARK, offline = true) {
                OfflineRegionPickerSheet(
                    initialCamera = camera(),
                    onConfirm = { _, _, _, _, _ -> },
                    onDismiss = {},
                    nowEpochSeconds = { 0L },
                )
            }
        }
        assertMap(AppColorSchemePreference.DARK, offline = true)
    }

    @Test
    fun offlineRegionPickerExplicitInputsOverrideGlobalDefaults() {
        compose.setContent {
            TestRoot(AppColorSchemePreference.DARK, offline = false) {
                OfflineRegionPickerSheet(
                    initialCamera = camera(),
                    onConfirm = { _, _, _, _, _ -> },
                    onDismiss = {},
                    nowEpochSeconds = { 0L },
                    isNetworkAvailable = false,
                    colorSchemePreference = AppColorSchemePreference.LIGHT,
                )
            }
        }
        assertMap(AppColorSchemePreference.LIGHT, offline = true)
    }

    @Test
    fun contactMiniMapInheritsGlobalAppearanceAndKeepsExplicitOfflineState() {
        compose.setContent {
            TestRoot(AppColorSchemePreference.DARK, offline = false) {
                ContactDetailLocationSection(contact(), isOffline = true, onExpandMap = {}, onOpenInMaps = null)
            }
        }
        assertMap(AppColorSchemePreference.DARK, offline = true)
    }

    @Test
    fun telemetryHistoryMapInheritsGlobalAppearanceAndOfflineState() {
        val snapshot = NodeStatusSnapshotDto(
            id = Uuid.normalized("DDDDDDDD-DDDD-DDDD-DDDD-DDDDDDDDDDDD"),
            timestamp = 1_000.0,
            nodePublicKey = ByteArray(32),
            latitude = 37.77,
            longitude = -122.42,
        )
        compose.setContent {
            TimestampFormatting {
                TestRoot(AppColorSchemePreference.DARK, offline = true) {
                    TelemetryOverviewScreen(
                        snapshots = listOf(snapshot),
                        nowEpochSeconds = 1_000.0,
                        kind = NodeHistoryKind.TELEMETRY,
                    )
                }
            }
        }
        assertMap(AppColorSchemePreference.DARK, offline = true)
    }

    @Composable
    private fun TestRoot(preference: AppColorSchemePreference, offline: Boolean, content: @Composable () -> Unit) {
        MaterialTheme {
            CompositionLocalProvider(
                LocalMapLibreHostRenderer provides renderer,
                LocalUseDarkTheme provides false,
                LocalMapColorSchemePreference provides preference,
                LocalMapOffline provides offline,
                content = content,
            )
        }
    }

    private fun assertMap(preference: AppColorSchemePreference, offline: Boolean) {
        compose.onNodeWithTag(MAP).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(preference, renderer.preference)
            assertEquals(offline, renderer.offline)
        }
    }

    private companion object {
        const val MAP = MapAppearanceRecordingRenderer.MAP_TAG

        fun camera() = MapCameraRegion(LatLng(37.77, -122.42), 0.02, 0.02)

        fun contact() = ContactDto(
            id = Uuid.normalized("CCCCCCCC-CCCC-CCCC-CCCC-CCCCCCCCCCCC"),
            radioID = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA"),
            publicKey = ByteArray(32),
            name = "Alice",
            typeRawValue = 1,
            flags = 1,
            outPathLength = -1,
            outPath = byteArrayOf(),
            lastAdvertTimestamp = 0,
            latitude = 37.77,
            longitude = -122.42,
            lastModified = 0,
            isBlocked = false,
            isMuted = false,
            isFavorite = true,
            unreadCount = 0,
        )

        fun path() = MessagePathPresentation(
            initialDisplay = MessagePathDisplay(
                available = true,
                rows = listOf(
                    PathHopRow(PathHopType.Sender, "Sender", "01", null, LatLng(37.77, -122.42)),
                    PathHopRow(PathHopType.Receiver, "Receiver", null, 5.0, LatLng(37.78, -122.43)),
                ),
                hasIntermediateHops = false,
                pathString = "",
                pathStringForClipboard = "",
            ),
            arrivals = emptyList(),
        )
    }
}

internal class MapAppearanceRecordingRenderer : MapLibreHostRenderer {
    var preference: AppColorSchemePreference? = null
    var offline: Boolean? = null
    var bottomOverlayClearance: Dp? = null

    @Composable
    override fun Host(config: MapHostConfig, modifier: Modifier) {
        preference = config.colorSchemePreference
        offline = config.isOffline
        bottomOverlayClearance = config.bottomOverlayClearance
        Box(modifier.testTag(MAP_TAG))
    }
    companion object {
        const val MAP_TAG = "recorded-map"
    }
}

@RunWith(AndroidJUnit4::class)
class MapLibreNativeChromeInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun nativeCreditsUseMeasuredClearanceAndReturnToBaseline() {
        val nativeMap = AtomicReference<MapLibreMap?>()
        var density = 0f
        compose.setContent {
            val context = LocalContext.current
            val view = remember(context) {
                MapLibre.getInstance(context.applicationContext)
                MapView(context).apply { onCreate(null) }
            }
            DisposableEffect(view) {
                view.onStart()
                view.onResume()
                onDispose {
                    view.onPause()
                    view.onStop()
                    view.onDestroy()
                }
            }
            AndroidView(
                factory = {
                    density = view.resources.displayMetrics.density
                    view.getMapAsync { nativeMap.set(it) }
                    view
                },
                modifier = Modifier.width(VIEWPORT_WIDTH.dp).height(VIEWPORT_HEIGHT.dp),
            )
        }
        compose.waitUntil(MAP_READY_TIMEOUT_MS) { nativeMap.get() != null }
        compose.runOnIdle {
            val map = nativeMap.get()!!
            val state = MapLibreHostState(onCameraIdle = {}, onPointClick = {}, onMapClick = {}, onMapLongPress = {})
            val settings = map.uiSettings
            val originalLogo = listOf(settings.logoMarginLeft, settings.logoMarginTop, settings.logoMarginRight)
            val originalAttribution = listOf(
                settings.attributionMarginLeft,
                settings.attributionMarginTop,
                settings.attributionMarginRight,
            )
            val clearancePixels = (OVERLAY_CLEARANCE_DP * density).roundToInt()
            state.applyChrome(map, interactive = true, density = density, bottomOverlayClearancePx = clearancePixels)
            assertEquals(clearancePixels, settings.logoMarginBottom)
            assertEquals(clearancePixels, settings.attributionMarginBottom)
            assertTrue(settings.isCompassEnabled)
            assertEquals(
                originalLogo,
                listOf(settings.logoMarginLeft, settings.logoMarginTop, settings.logoMarginRight),
            )
            assertEquals(
                originalAttribution,
                listOf(
                    settings.attributionMarginLeft,
                    settings.attributionMarginTop,
                    settings.attributionMarginRight,
                ),
            )
            state.applyChrome(map, interactive = false, density = density, bottomOverlayClearancePx = 0)
            val baseline = (MapLibreChrome.ATTRIBUTION_MARGIN_BOTTOM_DP * density).toInt()
            assertEquals(baseline, settings.logoMarginBottom)
            assertEquals(baseline, settings.attributionMarginBottom)
            assertFalse(settings.isCompassEnabled)
            val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
            File(cache, "native-chrome.json").writeText(
                JSONObject().put("density", density.toDouble()).put("raisedLogoAndAttributionPixels", clearancePixels)
                    .put("baselinePixels", baseline).put("actualLogoBottomPixels", settings.logoMarginBottom)
                    .put("actualAttributionBottomPixels", settings.attributionMarginBottom)
                    .put("horizontalMarginsPreserved", true).toString(),
            )
        }
    }

    companion object {
        private const val VIEWPORT_WIDTH = 360
        private const val VIEWPORT_HEIGHT = 180
        private const val OVERLAY_CLEARANCE_DP = 96
        private const val MAP_READY_TIMEOUT_MS = 10_000L
    }
}

@RunWith(AndroidJUnit4::class)
class MapScaleBarGeometryInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()
    private val originalLocale = JavaLocale.getDefault()
    private val originalLocales = LocaleList.getDefault()
    private var processLocaleChanged = false

    @After
    fun restoreProcessLocale() {
        if (!processLocaleChanged) return
        LocaleList.setDefault(originalLocales)
        assertEquals(originalLocale, JavaLocale.getDefault())
        assertEquals(originalLocales, LocaleList.getDefault())
    }

    @Test
    fun imperialLargeFontKeepsFullViewportDistanceLine() = verifyGeometry(
        language = "en-US",
        label = "2000 mi",
        width = COMPACT_WIDTH,
        fontScale = LARGE_FONT,
        fraction = IMPERIAL_FRACTION,
    )

    @Test
    fun russianMetricLargeFontKeepsFullViewportDistanceLine() = verifyGeometry(
        language = "ru-RU",
        label = "5000 км",
        width = COMPACT_WIDTH,
        fontScale = LARGE_FONT,
        fraction = METRIC_FRACTION,
    )

    @Test
    fun rightToLeftLayoutKeepsFullViewportDistanceLine() = verifyGeometry(
        language = "en-US",
        label = "2000 mi",
        width = COMPACT_WIDTH,
        fontScale = LARGE_FONT,
        fraction = IMPERIAL_FRACTION,
        direction = LayoutDirection.Rtl,
    )

    @Test
    fun narrowLargeFontPreservesEveryLocalizedGlyph() = verifyGeometry(
        language = "ru-RU",
        label = "5000 км",
        width = NARROW_WIDTH,
        fontScale = EXTRA_LARGE_FONT,
        fraction = METRIC_FRACTION,
    )

    @Test
    fun clearanceTracksMeasuredScaleAndResetsWhenHiddenOrInvalid() {
        useLocale("en-US")
        val renderer = MapAppearanceRecordingRenderer()
        val visible = mutableStateOf(true)
        val region = mutableStateOf<MapCameraRegion?>(REGION)
        val fontScale = mutableStateOf(NORMAL_FONT)
        var pixelsPerDp = 0f
        compose.setContent {
            val density = LocalDensity.current
            pixelsPerDp = density.density
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, fontScale.value),
                LocalMapLibreHostRenderer provides renderer,
            ) {
                MaterialTheme {
                    MapLibreHost(
                        points = emptyList(),
                        modifier = Modifier.width(COMPACT_WIDTH.dp).height(VIEWPORT_HEIGHT.dp).testTag(VIEWPORT),
                        initialCamera = region.value,
                        showsScale = visible.value,
                    )
                }
            }
        }
        assertClearance(renderer, pixelsPerDp)
        val initial = compose.runOnIdle { renderer.bottomOverlayClearance!! }
        compose.runOnIdle { fontScale.value = LARGE_FONT }
        assertClearance(renderer, pixelsPerDp)
        compose.runOnIdle { assertTrue(renderer.bottomOverlayClearance!! > initial) }
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(0.dp, renderer.bottomOverlayClearance) }
        compose.runOnIdle { visible.value = true }
        assertClearance(renderer, pixelsPerDp)
        compose.runOnIdle { region.value = null }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(0.dp, renderer.bottomOverlayClearance) }
        compose.runOnIdle { region.value = REGION }
        assertClearance(renderer, pixelsPerDp)
    }

    private fun verifyGeometry(
        language: String,
        label: String,
        width: Int,
        fontScale: Float,
        fraction: Double,
        direction: LayoutDirection = LayoutDirection.Ltr,
    ) {
        useLocale(language)
        var stripeColor = 0
        compose.setContent {
            assertEquals(language.substringAfter('-'), Locale.current.region)
            val density = LocalDensity.current
            val baseContext = LocalContext.current
            val baseConfiguration = LocalConfiguration.current
            val localizedContext = remember(baseContext, baseConfiguration, language) {
                val localizedConfiguration = Configuration(baseConfiguration).apply {
                    setLocales(LocaleList.forLanguageTags(language))
                }
                baseContext.createConfigurationContext(localizedConfiguration)
            }
            CompositionLocalProvider(
                LocalContext provides localizedContext,
                LocalConfiguration provides localizedContext.resources.configuration,
                LocalResources provides localizedContext.resources,
                LocalProvidableLocaleList provides ComposeLocaleList(language),
                LocalDensity provides Density(density.density, fontScale),
                LocalLayoutDirection provides direction,
            ) {
                MaterialTheme {
                    stripeColor = MaterialTheme.colorScheme.inverseOnSurface.toArgb()
                    Box(Modifier.width(width.dp).height(VIEWPORT_HEIGHT.dp).testTag(VIEWPORT)) {
                        MapScaleBar(REGION, Modifier.align(Alignment.BottomStart))
                    }
                }
            }
        }
        val scale = compose.onNodeWithContentDescription(label, useUnmergedTree = true).fetchSemanticsNode()
        val text = compose.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().single()
        val viewport = compose.onNodeWithTag(VIEWPORT)
        val frame = viewport.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { assertCompleteGlyphs(text, label, frame) }
        val bitmap = viewport.captureToImage().asAndroidBitmap()
        val row = (scale.boundsInRoot.bottom - frame.top).roundToInt() - 1
        val left = (scale.boundsInRoot.left - frame.left).roundToInt()
        val right = (scale.boundsInRoot.right - frame.left).roundToInt() - 1
        val start = if (direction == LayoutDirection.Ltr) left else right
        val step = if (direction == LayoutDirection.Ltr) 1 else -1
        var painted = 0
        var x = start
        while (x in left..right && bitmap.getPixel(x, row) == stripeColor) {
            painted++
            x += step
        }
        val expected = (frame.width * fraction).roundToInt()
        val name = "scale-$language-$width-$fontScale-${direction.name}"
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        File(cache, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        File(cache, "$name.json").writeText(
            JSONObject().put("label", label).put("fontScale", fontScale.toDouble())
                .put("viewportWidthPixels", frame.width.toDouble()).put("paintedLinePixels", painted)
                .put("expectedLinePixels", expected).put("pixelTolerance", PIXEL_TOLERANCE).toString(),
        )
        assertTrue(
            "Painted line $painted px, expected full-viewport $expected px",
            abs(painted - expected) <= PIXEL_TOLERANCE,
        )
    }

    private fun assertClearance(renderer: MapAppearanceRecordingRenderer, pixelsPerDp: Float) {
        compose.waitForIdle()
        val scale = compose.onNodeWithContentDescription("2000 mi", useUnmergedTree = true).fetchSemanticsNode()
        val viewport = compose.onNodeWithTag(VIEWPORT).fetchSemanticsNode().boundsInRoot
        val required = viewport.bottom - scale.boundsInRoot.top + CHIP_VERTICAL_PADDING_DP * pixelsPerDp
        compose.runOnIdle {
            val actual = renderer.bottomOverlayClearance!!.value * pixelsPerDp
            assertTrue(
                "Native credits must clear visible scale top",
                actual >= required + CHROME_GAP_DP * pixelsPerDp - PIXEL_TOLERANCE,
            )
        }
    }

    private fun assertCompleteGlyphs(node: SemanticsNode, expected: String, viewport: Rect) {
        val results = mutableListOf<TextLayoutResult>()
        assertTrue(node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results))
        val input = results.single().layoutInput
        val size = node.layoutInfo.coordinates.size
        val paragraph = Paragraph(
            text = input.text.text,
            style = resolveDefaults(input.style, input.layoutDirection),
            constraints = Constraints(maxWidth = size.width),
            density = input.density,
            fontFamilyResolver = input.fontFamilyResolver,
            spanStyles = input.text.spanStyles,
            placeholders = input.placeholders,
            maxLines = input.maxLines,
            overflow = input.overflow,
        )
        assertEquals(expected, input.text.text)
        assertFalse(paragraph.didExceedMaxLines)
        assertEquals(expected.length, paragraph.getLineEnd(paragraph.lineCount - 1))
        assertTrue(paragraph.height <= size.height + PIXEL_TOLERANCE)
        repeat(paragraph.lineCount) { line ->
            assertFalse(paragraph.isLineEllipsized(line))
            assertTrue(paragraph.getLineLeft(line) >= -PIXEL_TOLERANCE)
            assertTrue(paragraph.getLineRight(line) <= size.width + PIXEL_TOLERANCE)
            val coordinates = node.layoutInfo.coordinates
            val top = coordinates.localToRoot(Offset(paragraph.getLineLeft(line), paragraph.getLineTop(line)))
            val bottom = coordinates.localToRoot(Offset(paragraph.getLineRight(line), paragraph.getLineBottom(line)))
            assertTrue(top.x >= viewport.left - PIXEL_TOLERANCE && top.y >= viewport.top - PIXEL_TOLERANCE)
            assertTrue(bottom.x <= viewport.right + PIXEL_TOLERANCE && bottom.y <= viewport.bottom + PIXEL_TOLERANCE)
        }
    }

    private fun useLocale(tag: String) {
        check(originalLocales[0] == originalLocale) { "Fixture requires aligned initial process locale defaults" }
        processLocaleChanged = true
        val locale = JavaLocale.forLanguageTag(tag)
        JavaLocale.setDefault(locale)
        LocaleList.setDefault(LocaleList(locale))
    }

    companion object {
        private val REGION = MapCameraRegion(LatLng(0.0, 0.0), spanLatDeg = 120.0, spanLonDeg = 215.0)
        private const val VIEWPORT_METERS = 215.0 * 111_320.0
        private const val IMPERIAL_FRACTION = 2000.0 * 1609.344 / VIEWPORT_METERS
        private const val METRIC_FRACTION = 5_000_000.0 / VIEWPORT_METERS
        private const val COMPACT_WIDTH = 360
        private const val NARROW_WIDTH = 160
        private const val VIEWPORT_HEIGHT = 180
        private const val NORMAL_FONT = 1f
        private const val LARGE_FONT = 2f
        private const val EXTRA_LARGE_FONT = 3.5f
        private const val PIXEL_TOLERANCE = 2
        private const val CHIP_VERTICAL_PADDING_DP = 4
        private const val CHROME_GAP_DP = 4
        private const val VIEWPORT = "scale-geometry-viewport"
    }
}
