package one.meshcore.tools.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.haversineMeters
import one.meshcore.pathedit.PathHop
import one.meshcore.rf.ClearanceStatus
import one.meshcore.rf.PathAnalysisResult
import one.meshcore.tools.LineOfSightUiState
import one.meshcore.tools.LosAnalysisFailure
import one.meshcore.tools.LosAnalysisStatus
import one.meshcore.tools.LosPointId
import one.meshcore.tools.LosSelectedPoint
import one.meshcore.tools.TracePathViewModel
import one.meshcore.trace.TraceHop
import one.meshcore.trace.TracePathBuilder
import one.meshcore.uitesting.TestLifecycleOwner
import one.meshcore.uitesting.ui.testing.runSizedComposeUiTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RxLogCollapsedPathTest {
    @Test
    fun emptyPathSpeaksDirectAndShowsNoChips() {
        val collapsed = rxLogCollapsedPath(pathFacts(pathNodesEmpty = true, hopCount = 0))
        assertEquals(emptyList(), collapsed.chips)
        assertEquals("Direct", collapsed.spoken)
    }

    @Test
    fun unnamedHopsSpeakTheCount() {
        val singular = rxLogCollapsedPath(pathFacts(pathNodesEmpty = false, hopCount = 1))
        val plural = rxLogCollapsedPath(pathFacts(pathNodesEmpty = false, hopCount = 3))
        assertEquals("1 hop", singular.spoken)
        assertEquals("3 hops", plural.spoken)
        assertEquals(emptyList(), plural.chips)
    }

    @Test
    fun longPathsKeepBothEnds() {
        val labels = listOf("a", "b", "c", "d", "e", "f", "g")
        val collapsed = rxLogCollapsedPath(pathFacts(pathNodesEmpty = false, hopCount = 7, pathLabels = labels))
        assertEquals(listOf("a", "b", "c", "…", "e", "f", "g"), collapsed.chips)
        assertEquals("a b c … e f g", collapsed.spoken)
    }

    @Test
    fun previewQuotesDecodedText() {
        assertEquals(
            "\"seen\"",
            rxLogRowPreview(
                decodedText = "seen",
                typeName = "Text",
                version = 1,
                size = 4,
                bytesLabel = "bytes",
            ),
        )
    }

    @Test
    fun previewFallsBackToPayloadType() {
        assertEquals(
            "Advert v2, 12 bytes",
            rxLogRowPreview(
                decodedText = null,
                typeName = "Advert",
                version = 2,
                size = 12,
                bytesLabel = "bytes",
            ),
        )
    }

    @Test
    fun hopCountLabelIsDirectOrACountedHopWord() {
        assertEquals("Direct", rxLogHopCountLabel(pathFacts(pathNodesEmpty = true, hopCount = 0)))
        assertEquals("1 hop", rxLogHopCountLabel(pathFacts(pathNodesEmpty = false, hopCount = 1)))
        assertEquals("2 hops", rxLogHopCountLabel(pathFacts(pathNodesEmpty = false, hopCount = 2)))
    }

    @Test
    fun hexDumpPutsSixteenBytesOnALineAfterTheOffset() {
        val payload = ByteArray(18) { it.toByte() }
        assertEquals(
            "0000  00 01 02 03 04 05 06 07 08 09 0A 0B 0C 0D 0E 0F\n0010  10 11",
            rxLogHexDump(payload),
        )
        assertEquals("", rxLogHexDump(ByteArray(0)))
    }
}

private fun pathFacts(pathNodesEmpty: Boolean, hopCount: Int, pathLabels: List<String> = emptyList()): RxLogPathFacts =
    RxLogPathFacts(
        pathNodesEmpty = pathNodesEmpty,
        hopCount = hopCount,
        pathLabels = pathLabels,
        directLabel = "Direct",
        hopSingular = "hop",
        hopPlural = "hops",
    )

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h4000dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class TraceRunningControlsTest {
    @Test
    fun runningTraceKeepsTheBatchToggleEnabled() {
        runRunningControlTest(
            labelRes = R.string.contacts_trace_list_batch_trace,
            initialState = TracePathViewModel.State(
                isRunning = true,
                batchEnabled = true,
                batchCount = BATCH_COUNT,
            ),
        ) { model, _ ->
            assertFalse(model.state.value.batchEnabled)
            assertTrue(model.state.value.isRunning)
        }
    }

    @Test
    fun runningTraceKeepsTheHashSizePickerEnabled() {
        runRunningControlTest(
            labelRes = R.string.contacts_trace_list_hash_size_two_bytes,
            supportsHashOverride = true,
        ) { model, _ ->
            assertEquals(HASH_SIZE_TWO, model.builder.hashSize)
            assertTrue(model.state.value.isRunning)
        }
    }

    @Test
    fun runningTraceKeepsClearPathEnabled() {
        runRunningControlTest(labelRes = R.string.contacts_trace_clear_path) { model, ui ->
            assertTrue(ui.showingClearPath)
            assertTrue(model.state.value.isRunning)
        }
    }

    @Test
    fun runningTraceKeepsTheAutoReturnToggleEnabled() {
        runRunningControlTest(labelRes = R.string.contacts_trace_list_auto_return) { model, _ ->
            assertFalse(model.state.value.autoReturn)
            assertTrue(model.state.value.isRunning)
        }
    }

    private fun runRunningControlTest(
        labelRes: Int,
        supportsHashOverride: Boolean = false,
        initialState: TracePathViewModel.State = TracePathViewModel.State(isRunning = true),
        verifyAfterClick: (TracePathViewModel, TracePathUiState) -> Unit,
    ) = runSizedComposeUiTest(size = Size(SCENE_WIDTH_PX, SCENE_HEIGHT_PX)) {
        lateinit var targetLabel: String
        lateinit var model: TracePathViewModel
        lateinit var ui: TracePathUiState
        setContent {
            targetLabel = stringResource(labelRes)
            val lifecycleOwner = remember { TestLifecycleOwner() }
            CompositionLocalProvider(
                LocalDensity provides Density(DENSITY_ONE),
                LocalLifecycleOwner provides lifecycleOwner,
            ) {
                MaterialTheme {
                    val scope = rememberCoroutineScope()
                    model = remember { runningModel(scope, initialState) }
                    val state = model.state.collectAsState()
                    ui = remember(model) { TracePathUiState(model, state) }
                    val hop = remember { PathHop(byteArrayOf(HOP_FIRST, HOP_SECOND), resolvedName = HOP_NAME) }
                    Box(Modifier.width(PANE_WIDTH_DP.dp).height(PANE_HEIGHT_DP.dp)) {
                        TracePathListPane(
                            ui = ui,
                            context = TracePathPaneContext(
                                outboundPath = listOf(hop),
                                hashSize = HASH_SIZE_ONE,
                                isRadioReady = true,
                                supportsHashOverride = supportsHashOverride,
                            ),
                            scrollState = rememberScrollState(),
                            runTraceRequester = remember { BringIntoViewRequester() },
                            builder = model.builder,
                            emptyPathHint = EMPTY_HINT,
                            onRun = {},
                            onCancel = {},
                            onSave = {},
                        )
                    }
                }
            }
        }
        val nodes = onAllNodesWithText(targetLabel, substring = false).fetchSemanticsNodes()
        assertTrue(nodes.isNotEmpty(), "Expected control label to exist")
        assertTrue(nodes.none { it.controlDisabled() })
        onNodeWithText(targetLabel, substring = false).performClick()
        verifyAfterClick(model, ui)
    }
}

private fun SemanticsNode.controlDisabled(): Boolean {
    var current: SemanticsNode? = this
    while (current != null) {
        if (current.config.contains(SemanticsProperties.Disabled)) return true
        current = current.parent
    }
    return false
}

private fun runningModel(scope: CoroutineScope, initialState: TracePathViewModel.State): TracePathViewModel =
    TracePathViewModel(
        scope,
        TracePathViewModel.Dependencies(
            runner = { null },
            builder = TracePathBuilder.Dependencies(contactService = { null }, radioId = { null }),
            deviceHashMode = { null },
            deviceLocation = { null },
            savedPathStore = null,
            messages = { TracePathViewModel.Messages(EMPTY_HINT, EMPTY_HINT, EMPTY_HINT, EMPTY_HINT) },
        ),
        initialState = initialState,
    )

private const val HOP_NAME = "Relay"
private const val HOP_FIRST = 0x0A.toByte()
private const val HOP_SECOND = 0x1B.toByte()
private const val HASH_SIZE_ONE = 1
private const val HASH_SIZE_TWO = 2
private const val BATCH_COUNT = 3
private const val EMPTY_HINT = "Empty"
private const val DENSITY_ONE = 1f
private const val SCENE_WIDTH_PX = 800f
private const val SCENE_HEIGHT_PX = 4000f
private const val PANE_WIDTH_DP = 480
private const val PANE_HEIGHT_DP = 2400

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w392dp-h851dp-xxhdpi")
@OptIn(ExperimentalTestApi::class)
class LosCollapsedSummaryBarTest {
    @Test
    fun emptyStateShowsSelectTwoPointsAndExpandsOnClick() =
        runSummaryBarTest(LineOfSightUiState()) { labels, expandClicks, _ ->
            onNodeWithText(labels.selectTwoPoints).assertIsDisplayed()
            onNodeWithText(labels.longPressHint).assertIsDisplayed()
            onNodeWithText(labels.selectTwoPoints).performClick()
            assertEquals(1, expandClicks())
        }

    @Test
    fun singlePointShowsPointNameAndMissingOtherPoint() = runSummaryBarTest(
        LineOfSightUiState(pointA = LosSelectedPoint(POINT_A_COORD)),
    ) { labels, _, _ ->
        onNodeWithText(labels.droppedPin).assertIsDisplayed()
        onNodeWithText("${labels.pointB}: ${labels.notSelected}").assertIsDisplayed()
    }

    @Test
    fun twoPointsShowRouteAndDirectDistance() = runSummaryBarTest(
        LineOfSightUiState(
            pointA = LosSelectedPoint(POINT_A_COORD),
            pointB = LosSelectedPoint(POINT_B_COORD),
        ),
    ) { labels, _, _ ->
        onNodeWithText("${labels.droppedPin} → ${labels.droppedPin}").assertIsDisplayed()
        onNodeWithText(labels.expectedTwoPointDistance).assertIsDisplayed()
    }

    @Test
    fun relocatingBannerAppearsAndCancelsRelocateMode() = runSummaryBarTest(
        LineOfSightUiState(
            pointA = LosSelectedPoint(POINT_A_COORD),
            relocatingPoint = LosPointId.POINT_A,
        ),
    ) { labels, expandClicks, cancelClicks ->
        onNodeWithText(labels.relocatingA).assertIsDisplayed()
        onNodeWithContentDescription(labels.closeDesc).performClick()
        assertEquals(0, expandClicks())
        assertEquals(1, cancelClicks())
    }

    @Test
    fun resultStateShowsClearanceAndDistance() = runSummaryBarTest(
        LineOfSightUiState(
            pointA = LosSelectedPoint(POINT_A_COORD),
            pointB = LosSelectedPoint(POINT_B_COORD),
            analysisStatus = LosAnalysisStatus.Result(
                PathAnalysisResult(
                    distanceMeters = RESULT_DISTANCE_METERS,
                    freeSpacePathLoss = FREE_SPACE_LOSS_DB,
                    peakDiffractionLoss = 0.0,
                    totalPathLoss = FREE_SPACE_LOSS_DB,
                    clearanceStatus = ClearanceStatus.Clear,
                    worstClearancePercent = CLEARANCE_FULL_PERCENT,
                    obstructionPoints = emptyList(),
                    frequencyMHz = FREQUENCY_MHZ,
                    refractionK = STANDARD_REFRACTION_K,
                ),
            ),
        ),
    ) { labels, _, _ ->
        onNodeWithText("${labels.clearStatus} · ${labels.expectedResultDistance}").assertIsDisplayed()
        onNodeWithText("${labels.droppedPin} → ${labels.droppedPin}").assertIsDisplayed()
    }

    @Test
    fun errorStateShowsFailureTitleAndDetail() = runSummaryBarTest(
        LineOfSightUiState(
            pointA = LosSelectedPoint(POINT_A_COORD),
            pointB = LosSelectedPoint(POINT_B_COORD),
            analysisStatus = LosAnalysisStatus.Error(LosAnalysisFailure.NoData),
        ),
    ) { labels, _, _ ->
        onNodeWithText(labels.analysisFailed).assertIsDisplayed()
        onNodeWithText(labels.noDataError).assertIsDisplayed()
    }

    private fun runSummaryBarTest(
        uiState: LineOfSightUiState,
        verify: androidx.compose.ui.test.ComposeUiTest.(
            labels: SummaryLabels,
            expandClicks: () -> Int,
            cancelClicks: () -> Int,
        ) -> Unit,
    ) = runSizedComposeUiTest(size = Size(SUMMARY_SCENE_WIDTH_PX, SUMMARY_SCENE_HEIGHT_PX)) {
        var expandClicks = 0
        var cancelClicks = 0
        lateinit var labels: SummaryLabels
        setContent {
            val clearances = clearanceLabels()
            val directMeters = if (uiState.pointA != null && uiState.pointB != null) {
                haversineMeters(uiState.pointA.coordinate, uiState.pointB.coordinate)
            } else {
                0.0
            }
            labels = SummaryLabels(
                selectTwoPoints = stringResource(R.string.tools_line_of_sight_select_two_points),
                longPressHint = stringResource(R.string.tools_line_of_sight_long_press_points_hint),
                droppedPin = stringResource(R.string.tools_line_of_sight_dropped_pin),
                pointB = stringResource(R.string.tools_line_of_sight_point_b),
                notSelected = stringResource(R.string.tools_line_of_sight_not_selected),
                relocatingA = stringResource(
                    R.string.tools_line_of_sight_relocating,
                    stringResource(R.string.tools_line_of_sight_point_a),
                ),
                closeDesc = stringResource(losRelocateDismissSpokenResource()),
                clearStatus = clearances[ClearanceStatus.Clear].orEmpty(),
                analysisFailed = stringResource(R.string.tools_line_of_sight_analysis_failed),
                noDataError = stringResource(R.string.localizable_common_error_no_elevation_data),
                expectedTwoPointDistance = formatLosDistance(directMeters),
                expectedResultDistance = formatLosDistance(RESULT_DISTANCE_METERS),
            )
            MaterialTheme {
                Box(Modifier.width(SUMMARY_BAR_WIDTH_DP.dp).height(LOS_COLLAPSED_SUMMARY_HEIGHT)) {
                    LosCollapsedSummaryBar(
                        uiState = uiState,
                        clearanceLabels = clearances,
                        onExpand = { expandClicks += 1 },
                        onCancelRelocate = { cancelClicks += 1 },
                        modifier = Modifier.width(SUMMARY_BAR_WIDTH_DP.dp).height(LOS_COLLAPSED_SUMMARY_HEIGHT),
                    )
                }
            }
        }
        verify(labels, { expandClicks }, { cancelClicks })
    }

    private data class SummaryLabels(
        val selectTwoPoints: String,
        val longPressHint: String,
        val droppedPin: String,
        val pointB: String,
        val notSelected: String,
        val relocatingA: String,
        val closeDesc: String,
        val clearStatus: String,
        val analysisFailed: String,
        val noDataError: String,
        val expectedTwoPointDistance: String,
        val expectedResultDistance: String,
    )

    private companion object {
        val POINT_A_COORD = LatLng(42.8805, -8.5457)
        val POINT_B_COORD = LatLng(42.8156, -7.0189)
        const val RESULT_DISTANCE_METERS = 5_000.0
        const val FREE_SPACE_LOSS_DB = 105.0
        const val CLEARANCE_FULL_PERCENT = 100.0
        const val FREQUENCY_MHZ = 906.875
        const val STANDARD_REFRACTION_K = 1.33
        const val SUMMARY_SCENE_WIDTH_PX = 800f
        const val SUMMARY_SCENE_HEIGHT_PX = 400f
        const val SUMMARY_BAR_WIDTH_DP = 392
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w392dp-h851dp-xxhdpi")
@OptIn(ExperimentalTestApi::class)
class TraceResultHopHeadlineTest {
    @Test
    fun ambiguousRepeatedHopShowsPossibleMatchMarkerAndOpensDialog() =
        runHeadlineTest(isAmbiguous = true) { markerLabel, dialogTitle, dialogBody ->
            val markerNodes = onAllNodesWithContentDescription(markerLabel).fetchSemanticsNodes()
            assertEquals(1, markerNodes.size)
            onNodeWithContentDescription(markerLabel).assertIsDisplayed()
            onNodeWithContentDescription(markerLabel).performClick()
            onNodeWithText(dialogTitle).assertIsDisplayed()
            onNodeWithText(dialogBody).assertIsDisplayed()
        }

    @Test
    fun unambiguousRepeatedHopOmitsPossibleMatchMarker() = runHeadlineTest(isAmbiguous = false) { markerLabel, _, _ ->
        onNodeWithText(HOP_NAME).assertIsDisplayed()
        val markerNodes = onAllNodesWithContentDescription(markerLabel).fetchSemanticsNodes()
        assertTrue(markerNodes.isEmpty())
    }

    @Test
    fun longAmbiguousRepeatedHopKeepsPossibleMatchMarkerVisibleInNarrowRow() =
        runSizedComposeUiTest(size = Size(HEADLINE_SCENE_WIDTH_PX, HEADLINE_SCENE_HEIGHT_PX)) {
            lateinit var markerLabel: String
            var maxRightPx = 0f
            setContent {
                markerLabel = stringResource(R.string.remotenodes_remote_nodes_status_possible_match)
                maxRightPx = with(LocalDensity.current) { CONSTRAINED_ROW_WIDTH_DP.dp.roundToPx().toFloat() }
                MaterialTheme {
                    Box(Modifier.width(CONSTRAINED_ROW_WIDTH_DP.dp)) {
                        TraceResultHopHeadline(
                            hop = TraceHop(
                                hashBytes = EIGHT_BYTE_HASH,
                                resolvedName = LONG_HOP_NAME,
                                snr = HOP_SNR,
                                isStartNode = false,
                                isEndNode = false,
                                isAmbiguous = true,
                            ),
                            name = LONG_HOP_NAME,
                        )
                    }
                }
            }
            val markerNode = onNodeWithContentDescription(markerLabel).assertIsDisplayed().fetchSemanticsNode()
            val bounds = markerNode.boundsInRoot
            assertTrue(bounds.width > 0f, "Expected positive marker width, got $bounds")
            assertTrue(
                bounds.right <= maxRightPx,
                "Expected marker right ${bounds.right} <= $maxRightPx",
            )
        }

    private fun runHeadlineTest(
        isAmbiguous: Boolean,
        verify: androidx.compose.ui.test.ComposeUiTest.(
            markerLabel: String,
            dialogTitle: String,
            dialogBody: String,
        ) -> Unit,
    ) = runSizedComposeUiTest(size = Size(HEADLINE_SCENE_WIDTH_PX, HEADLINE_SCENE_HEIGHT_PX)) {
        lateinit var markerLabel: String
        lateinit var dialogTitle: String
        lateinit var dialogBody: String
        setContent {
            markerLabel = stringResource(R.string.remotenodes_remote_nodes_status_possible_match)
            dialogTitle = stringResource(R.string.remotenodes_remote_nodes_status_possible_match_title)
            dialogBody = stringResource(R.string.remotenodes_remote_nodes_status_possible_match_explanation)
            MaterialTheme {
                TraceResultHopHeadline(
                    hop = TraceHop(
                        hashBytes = byteArrayOf(HOP_FIRST, HOP_SECOND),
                        resolvedName = HOP_NAME,
                        snr = HOP_SNR,
                        isStartNode = false,
                        isEndNode = false,
                        isAmbiguous = isAmbiguous,
                    ),
                    name = HOP_NAME,
                )
            }
        }
        verify(markerLabel, dialogTitle, dialogBody)
    }

    private companion object {
        const val HOP_SNR = 5.5
        const val HEADLINE_SCENE_WIDTH_PX = 800f
        const val HEADLINE_SCENE_HEIGHT_PX = 400f
        const val CONSTRAINED_ROW_WIDTH_DP = 260
        const val LONG_HOP_NAME = "NorthRidgeRepeaterStationAlpha1"
        val EIGHT_BYTE_HASH = byteArrayOf(
            0x01,
            0x23,
            0x45,
            0x67,
            0x89.toByte(),
            0xAB.toByte(),
            0xCD.toByte(),
            0xEF.toByte(),
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr-rFR-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class TraceHashSizeRowLayoutTest {
    @Test
    fun verboseLocaleLabelsFitWithoutOverflowAtNarrowWidthAndScaledFont() =
        runSizedComposeUiTest(size = Size(NARROW_SCENE_WIDTH_PX, NARROW_SCENE_HEIGHT_PX)) {
            lateinit var labels: List<String>
            setContent {
                labels = listOf(
                    stringResource(R.string.contacts_trace_list_hash_size_one_byte),
                    stringResource(R.string.contacts_trace_list_hash_size_two_bytes),
                    stringResource(R.string.contacts_trace_list_hash_size_four_bytes),
                    stringResource(R.string.contacts_trace_list_hash_size_eight_bytes),
                )
                CompositionLocalProvider(
                    LocalDensity provides Density(density = 1f, fontScale = SCALED_FONT),
                ) {
                    MaterialTheme {
                        Box(Modifier.width(NARROW_WIDTH_DP.dp)) {
                            androidx.compose.foundation.layout.Column {
                                TraceHashSizeRow(hashSize = HASH_SIZE_ONE, enabled = true, onSelect = {})
                            }
                        }
                    }
                }
            }

            assertEquals("8 octets", labels.last())
            labels.forEach { label ->
                val node = onNodeWithText(label, substring = false).assertIsDisplayed().fetchSemanticsNode()
                val layouts = mutableListOf<TextLayoutResult>()
                val resolved = node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) == true
                assertTrue(resolved && layouts.isNotEmpty(), "Expected TextLayoutResult for '$label'")
                layouts.forEach { layout ->
                    val diag = "label='$label' bounds=${node.boundsInRoot} " +
                        "size=${layout.size} lineRight=${layout.getLineRight(0)} " +
                        "maxIntrinsic=${layout.multiParagraph.maxIntrinsicWidth} " +
                        "constraints=${layout.layoutInput.constraints} lines=${layout.lineCount}"
                    assertFalse(layout.isLineEllipsized(0), "Expected no ellipsis: $diag")
                    assertFalse(layout.didOverflowHeight, "Expected no height overflow: $diag")
                    assertEquals(1, layout.lineCount, "Expected single line: $diag")
                    assertTrue(
                        layout.getLineRight(0) <= layout.size.width,
                        "Expected rendered text to fit within allocated width: $diag",
                    )
                    assertTrue(
                        layout.multiParagraph.maxIntrinsicWidth <= layout.layoutInput.constraints.maxWidth,
                        "Expected intrinsic width to fit within constraints: $diag",
                    )
                }
            }
        }

    private companion object {
        const val NARROW_SCENE_WIDTH_PX = 360f
        const val NARROW_SCENE_HEIGHT_PX = 800f
        const val NARROW_WIDTH_DP = 360
        const val SCALED_FONT = 1.15f
    }
}
