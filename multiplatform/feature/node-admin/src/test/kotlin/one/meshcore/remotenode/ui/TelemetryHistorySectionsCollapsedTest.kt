package one.meshcore.remotenode.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import one.meshcore.backup.NeighborSnapshotEntry
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.TelemetrySnapshotEntry
import one.meshcore.model.Uuid
import one.meshcore.remotenode.LPPSensorType
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class TelemetryHistorySectionsCollapsedTest {
    @Test
    fun collapsedOverviewHidesSensorAndNeighborCharts() = runComposeUiTest {
        setContent {
            MaterialTheme {
                Column(Modifier.width(ROW_WIDTH_DP.dp)) {
                    TelemetryOverviewScreen(
                        snapshots = listOf(historySnapshot()),
                        nowEpochSeconds = NOW_EPOCH_SECONDS,
                        neighborNameResolver = { NEIGHBOR_NAME },
                    )
                }
            }
        }
        assertEquals(1, onAllNodesWithText(RADIO_LABEL).fetchSemanticsNodes().size)
        assertEquals(1, onAllNodesWithText(BATTERY_TITLE).fetchSemanticsNodes().size)
        assertEquals(1, onAllNodesWithText(SENSORS_LABEL).fetchSemanticsNodes().size)
        assertEquals(1, onAllNodesWithText(NEIGHBORS_LABEL).fetchSemanticsNodes().size)
        assertEquals(0, onAllNodesWithText(TEMPERATURE_TITLE).fetchSemanticsNodes().size)
        assertEquals(0, onAllNodesWithText(NEIGHBOR_NAME).fetchSemanticsNodes().size)
        openHistorySection(SENSORS_LABEL)
        assertEquals(1, onAllNodesWithText(TEMPERATURE_TITLE).fetchSemanticsNodes().size)
        assertEquals(1, onAllNodesWithText(BATTERY_TITLE).fetchSemanticsNodes().size)
        assertEquals(0, onAllNodesWithText(NEIGHBOR_NAME).fetchSemanticsNodes().size)
        openHistorySection(NEIGHBORS_LABEL)
        assertEquals(1, onAllNodesWithText(NEIGHBOR_NAME).fetchSemanticsNodes().size)
        assertEquals(1, onAllNodesWithText(SENSORS_LABEL).fetchSemanticsNodes().size)
    }

    @Test
    fun sensorsStayOpenWhenNeighborsAreHidden() = runComposeUiTest {
        setContent {
            MaterialTheme {
                Column(Modifier.width(ROW_WIDTH_DP.dp)) {
                    TelemetryOverviewScreen(
                        snapshots = listOf(historySnapshot()),
                        nowEpochSeconds = NOW_EPOCH_SECONDS,
                        showNeighbors = false,
                    )
                }
            }
        }
        assertEquals(1, onAllNodesWithText(RADIO_LABEL).fetchSemanticsNodes().size)
        assertEquals(1, onAllNodesWithText(BATTERY_TITLE).fetchSemanticsNodes().size)
        assertEquals(1, onAllNodesWithText(TEMPERATURE_TITLE).fetchSemanticsNodes().size)
        assertEquals(0, onAllNodesWithText(NEIGHBORS_LABEL).fetchSemanticsNodes().size)
    }

    @Test
    fun radioChartsHideWhenTheSectionCloses() = runComposeUiTest {
        setContent {
            MaterialTheme {
                Column(Modifier.width(ROW_WIDTH_DP.dp)) {
                    TelemetryOverviewScreen(
                        snapshots = listOf(historySnapshot()),
                        nowEpochSeconds = NOW_EPOCH_SECONDS,
                    )
                }
            }
        }
        assertEquals(1, onAllNodesWithText(RADIO_LABEL).fetchSemanticsNodes().size)
        assertEquals(1, onAllNodesWithText(BATTERY_TITLE).fetchSemanticsNodes().size)
        assertEquals(1, clickableSectionCount(RADIO_LABEL))
        openHistorySection(RADIO_LABEL)
        assertEquals(0, onAllNodesWithText(BATTERY_TITLE).fetchSemanticsNodes().size)
        assertEquals(1, onAllNodesWithText(RADIO_LABEL).fetchSemanticsNodes().size)
    }

    @Test
    fun locationSectionStaysAboveNeighbors() = runComposeUiTest {
        setContent {
            MaterialTheme {
                Column(Modifier.width(ROW_WIDTH_DP.dp)) {
                    TelemetryOverviewScreen(
                        snapshots = listOf(historySnapshot()),
                        nowEpochSeconds = NOW_EPOCH_SECONDS,
                        neighborNameResolver = { NEIGHBOR_NAME },
                    )
                }
            }
        }
        assertTrue(sectionTop(LOCATION_LABEL) < sectionTop(NEIGHBORS_LABEL))
    }

    @Test
    fun emptyWindowWithExistingHistoryKeepsTimeRangeChipsVisible() = runComposeUiTest {
        setContent {
            MaterialTheme {
                Column(Modifier.width(ROW_WIDTH_DP.dp)) {
                    TelemetryOverviewScreen(
                        snapshots = emptyList(),
                        hasAnyHistory = true,
                        nowEpochSeconds = NOW_EPOCH_SECONDS,
                    )
                }
            }
        }
        assertEquals(1, onAllNodesWithText(ALL_RANGE_LABEL).fetchSemanticsNodes().size)
    }

    @Test
    fun zeroHistoryHidesTimeRangeChips() = runComposeUiTest {
        setContent {
            MaterialTheme {
                Column(Modifier.width(ROW_WIDTH_DP.dp)) {
                    TelemetryOverviewScreen(
                        snapshots = emptyList(),
                        hasAnyHistory = false,
                        nowEpochSeconds = NOW_EPOCH_SECONDS,
                    )
                }
            }
        }
        assertEquals(0, onAllNodesWithText(ALL_RANGE_LABEL).fetchSemanticsNodes().size)
    }
}

private fun SemanticsNodeInteractionsProvider.openHistorySection(label: String) {
    onAllNodesWithText(label)
        .fetchSemanticsNodes()
        .first { SemanticsActions.OnClick in it.config }
        .config[SemanticsActions.OnClick]
        .action
        ?.invoke()
}

private fun SemanticsNodeInteractionsProvider.clickableSectionCount(label: String): Int = onAllNodesWithText(label)
    .fetchSemanticsNodes()
    .count { SemanticsActions.OnClick in it.config }

private fun SemanticsNodeInteractionsProvider.sectionTop(label: String): Float = onAllNodesWithText(label)
    .fetchSemanticsNodes()
    .minOf { it.boundsInRoot.top }

private fun historySnapshot() = NodeStatusSnapshotDto(
    id = Uuid.normalized(SNAPSHOT_ID),
    timestamp = NOW_EPOCH_SECONDS,
    nodePublicKey = ByteArray(PUBLIC_KEY_LENGTH) { PUBLIC_KEY_BYTE },
    batteryMillivolts = BATTERY_MILLIVOLTS,
    neighborSnapshots = listOf(
        NeighborSnapshotEntry(
            publicKeyPrefix = ByteArray(PREFIX_LENGTH) { PREFIX_BYTE },
            snr = NEIGHBOR_SNR,
            secondsAgo = SECONDS_AGO,
        ),
    ),
    telemetryEntries = listOf(
        TelemetrySnapshotEntry(channel = CHANNEL, sensorType = LPPSensorType.TEMPERATURE, value = TEMPERATURE_VALUE),
    ),
)

private const val ROW_WIDTH_DP = 400
private const val RADIO_LABEL = "Radio"
private const val BATTERY_TITLE = "Battery"
private const val SENSORS_LABEL = "Sensors"
private const val NEIGHBORS_LABEL = "Neighbors"
private const val LOCATION_LABEL = "Location"
private const val ALL_RANGE_LABEL = "All"
private const val TEMPERATURE_TITLE = "Temperature"
private const val NEIGHBOR_NAME = "North"
private const val NOW_EPOCH_SECONDS = 1_700_000_000.0
private const val SNAPSHOT_ID = "A0000000-0000-0000-0000-000170000000"
private const val PUBLIC_KEY_LENGTH = 32
private const val PUBLIC_KEY_BYTE: Byte = 1
private const val PREFIX_LENGTH = 6
private const val PREFIX_BYTE: Byte = 10
private const val BATTERY_MILLIVOLTS = 3700
private const val NEIGHBOR_SNR = 4.5
private const val SECONDS_AGO = 10
private const val CHANNEL = 0
private const val TEMPERATURE_VALUE = 21.0
