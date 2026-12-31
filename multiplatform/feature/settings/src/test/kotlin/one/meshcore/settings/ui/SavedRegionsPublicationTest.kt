package one.meshcore.settings.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import one.meshcore.connection.RadioConnectionState
import one.meshcore.core.resources.R
import one.meshcore.navigation.SettingsDestination
import one.meshcore.settings.DeviceSettingsSnapshots
import one.meshcore.settings.NodesAutoAddSnapshot
import one.meshcore.settings.RadioDeviceSnapshot
import one.meshcore.settings.SettingsHubSnapshot
import one.meshcore.uitesting.ui.testing.runSizedComposeUiTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h4000dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class SavedRegionsPublicationTest {
    @Test
    fun advancedShowsRegionsPublishedAfterTheFirstVisit() = runSizedComposeUiTest(size = PAGE_SIZE) {
        val updates = MutableStateFlow(emptyList<String>())
        lateinit var floodHeader: String
        setContent {
            floodHeader = stringResource(R.string.settings_default_flood_scope_header)
            SavedRegionsTheme {
                AdvancedSettingsScreen(
                    viewModel = savedRegionsViewModel(knownRegionsUpdates = updates),
                    onOpenRegionManagement = {},
                    modifier = pageModifier(),
                )
            }
        }
        waitUntil(timeoutMillis = SETTINGS_PUBLISH_WAIT_MS) { placed(floodHeader).isNotEmpty() }
        assertTrue(placed(REGION_NORTH).isEmpty(), "North was visible before publication")
        assertTrue(placed(REGION_SOUTH).isEmpty(), "South was visible before publication")
        updates.value = listOf(REGION_NORTH, REGION_SOUTH)
        waitUntil(timeoutMillis = SETTINGS_PUBLISH_WAIT_MS) {
            placed(REGION_NORTH).isNotEmpty() && placed(REGION_SOUTH).isNotEmpty()
        }
    }

    @Test
    fun manageRegionsShowsRegionsPublishedAfterTheFirstVisit() = runSizedComposeUiTest(size = PAGE_SIZE) {
        val updates = MutableStateFlow(emptyList<String>())
        lateinit var emptyTitle: String
        setContent {
            emptyTitle = stringResource(R.string.chats_channel_info_region_no_regions)
            SavedRegionsTheme {
                ConnectionLinkTestHost(knownRegionsUpdates = updates) {
                    SettingsHubDetail(
                        selected = SettingsDestination.Device.RegionManagement,
                        innerPadding = PaddingValues(),
                        onSelect = {},
                    )
                }
            }
        }
        waitUntil(timeoutMillis = SETTINGS_PUBLISH_WAIT_MS) { placed(emptyTitle).isNotEmpty() }
        assertTrue(placed(REGION_NORTH).isEmpty(), "North was visible before publication")
        updates.value = listOf(REGION_NORTH, REGION_SOUTH)
        waitUntil(timeoutMillis = SETTINGS_PUBLISH_WAIT_MS) {
            placed(REGION_NORTH).isNotEmpty() && placed(REGION_SOUTH).isNotEmpty()
        }
    }

    @Test
    fun missingPublicationKeepsTheCallerList() = runSizedComposeUiTest(size = PAGE_SIZE) {
        lateinit var floodHeader: String
        setContent {
            floodHeader = stringResource(R.string.settings_default_flood_scope_header)
            SavedRegionsTheme {
                AdvancedSettingsScreen(
                    viewModel = savedRegionsViewModel(regions = { listOf(REGION_NORTH) }),
                    onOpenRegionManagement = {},
                    modifier = pageModifier(),
                )
            }
        }
        waitUntil(timeoutMillis = SETTINGS_PUBLISH_WAIT_MS) {
            placed(floodHeader).isNotEmpty() && placed(REGION_NORTH).isNotEmpty()
        }
        assertTrue(placed(REGION_SOUTH).isEmpty(), "South appeared without a published list")
    }

    private fun ComposeUiTest.placed(label: String) =
        onAllNodesWithText(label, useUnmergedTree = true).fetchSemanticsNodes()
            .filter { it.boundsInRoot.height > 0f && it.boundsInRoot.width > 0f }
}

@Composable
internal fun SavedRegionsTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalDensity provides Density(DENSITY_ONE)) {
        MaterialTheme(content = content)
    }
}

private fun pageModifier(): Modifier = Modifier.width(ROW_WIDTH_DP.dp).height(PAGE_HEIGHT_DP.dp)

private fun savedRegionsViewModel(
    regions: () -> List<String> = { emptyList() },
    knownRegionsUpdates: StateFlow<List<String>>? = null,
): AdvancedSettingsViewModel {
    val snapshot = SettingsHubSnapshot(
        device = DeviceSettingsSnapshots(
            radio = RadioDeviceSnapshot(
                frequencyKHz = 910_000,
                bandwidthHz = 250_000,
                spreadingFactor = 10,
                codingRate = 5,
                firmwareVersion = FLOOD_SCOPE_FIRMWARE,
            ),
            nodesAutoAdd = NodesAutoAddSnapshot(
                manualAddContacts = true,
                autoAddConfig = 0,
                autoAddMaxHops = 0,
                firmwareVersionString = "1.14.0",
            ),
        ),
    )
    return AdvancedSettingsViewModel(
        connectionState = MutableStateFlow(RadioConnectionState.Ready("test")),
        initialSettingsState = snapshot,
        settingsStateUpdates = MutableStateFlow(snapshot),
        knownRegions = regions,
        knownRegionsUpdates = knownRegionsUpdates,
    )
}

private const val DENSITY_ONE = 1f
private const val ROW_WIDTH_DP = 400
private const val PAGE_HEIGHT_DP = 3200
private const val FLOOD_SCOPE_FIRMWARE = 11
internal const val SETTINGS_PUBLISH_WAIT_MS = 2_000L
private const val REGION_NORTH = "North"
private const val REGION_SOUTH = "South"
private val PAGE_SIZE = Size(800f, 4000f)
