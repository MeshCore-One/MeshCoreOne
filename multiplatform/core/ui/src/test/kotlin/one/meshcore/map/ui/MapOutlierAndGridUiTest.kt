@file:OptIn(ExperimentalTestApi::class)

package one.meshcore.map.ui

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.test.core.app.ApplicationProvider
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.MaidenheadLocator
import one.meshcore.map.MapCameraFit
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h400dp-mdpi")
class MapOutlierAndGridUiTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private val localRegion = MapCameraRegion(LatLng(37.33, -122.03), spanLatDeg = 1.0, spanLonDeg = 1.0)
    private val fullRegion = MapCameraRegion(LatLng(44.0, -61.0), spanLatDeg = 30.0, spanLonDeg = 130.0)

    @Test
    fun fromFitReturnsNullWhenNoOutliersAndBuildsNoticeWhenExcluded() {
        assertNull(MapOutlierNotice.fromFit(null))
        val clean = MapCameraFit.Result(
            region = localRegion,
            fullRegion = localRegion,
            inlierCoordinates = listOf(LatLng(37.33, -122.03)),
            excludedCount = 0,
        )
        assertNull(MapOutlierNotice.fromFit(clean))

        val excluded = MapCameraFit.Result(
            region = localRegion,
            fullRegion = fullRegion,
            inlierCoordinates = listOf(LatLng(37.33, -122.03)),
            excludedCount = 2,
        )
        val notice = assertNotNull(MapOutlierNotice.fromFit(excluded))
        assertEquals(2, notice.excludedCount)
        assertEquals(fullRegion, notice.fullRegion)
    }

    @Test
    fun outlierPillTriggersShowAllAndDismissCallbacks() = runComposeUiTest {
        val notice = MapOutlierNotice(id = "n1", excludedCount = 1, fullRegion = fullRegion)
        var shownRegion: MapCameraRegion? = null
        var dismissed = 0

        setContent {
            MaterialTheme {
                MapOutlierExclusionPill(
                    notice = notice,
                    onShowAll = { shownRegion = it },
                    onDismiss = { dismissed += 1 },
                )
            }
        }

        val showAllText = context.getString(R.string.map_outlier_show_all)
        val dismissLabel = context.getString(R.string.map_outlier_dismiss)

        onNodeWithText(showAllText).assertIsDisplayed().performClick()
        assertEquals(fullRegion, shownRegion)

        onNodeWithContentDescription(dismissLabel).assertIsDisplayed().performClick()
        assertEquals(1, dismissed)
    }

    @Test
    fun outlierPillAutoDismissesAfterFiveSeconds() = runComposeUiTest {
        var dismissed = false
        setContent {
            MaterialTheme {
                var current by remember {
                    mutableStateOf<MapOutlierNotice?>(
                        MapOutlierNotice(id = "n2", excludedCount = 3, fullRegion = fullRegion),
                    )
                }
                MapOutlierExclusionPill(
                    notice = current,
                    onShowAll = {},
                    onDismiss = {
                        dismissed = true
                        current = null
                    },
                )
            }
        }

        mainClock.advanceTimeBy(4_000L)
        waitForIdle()
        assertFalse(dismissed)

        mainClock.advanceTimeBy(1_500L)
        waitForIdle()
        assertTrue(dismissed)
    }

    @Test
    fun gridSquareRowUsesSpelledAccessibilityDescription() = runComposeUiTest {
        val square = "CM87wj"
        val title = context.getString(R.string.map_detail_grid_square)
        val expectedSpoken = "$title, ${MaidenheadLocator.spelledOutForAccessibility(square)}"

        setContent {
            MaterialTheme {
                MaidenheadGridSquareRow(square = square)
            }
        }

        onNodeWithText(square).assertIsDisplayed()
        onNodeWithContentDescription(expectedSpoken).assertIsDisplayed()
    }

    @Test
    fun mapOptionsMenuGridTogglePersistsPreference() = runComposeUiTest {
        val prefs = InMemoryPreferencesStore()
        var store: MapDisplayPreferencesStore? = null

        setContent {
            val scope = rememberCoroutineScope()
            val rememberStore = remember { MapDisplayPreferencesStore(prefs, scope) }
            store = rememberStore
            val chrome = rememberMapDisplayChrome(store = rememberStore, preferences = prefs)
            MaterialTheme {
                MapOptionsMenu(
                    chrome = chrome,
                    styleDisabled = { false },
                    styleDisabledReason = { null },
                )
            }
        }

        val layersLabel = context.getString(R.string.map_style_accessibility_label)
        val gridLabel = context.getString(R.string.map_controls_grid)

        onNodeWithContentDescription(layersLabel).performClick()
        onNodeWithText(gridLabel).assertIsDisplayed().performClick()
        waitForIdle()

        assertTrue(assertNotNull(store).mapShowGrid.value)
        assertEquals(true, prefs.getBoolean(PersistenceKeys.MAP_SHOW_GRID))
    }
}
