package one.meshcore.tools.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.BottomSheetScaffold
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberBottomSheetScaffoldState
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import one.meshcore.contact.ContactService
import one.meshcore.contact.getContacts
import one.meshcore.contact.mapsGeoUri
import one.meshcore.core.resources.R
import one.meshcore.map.ElevationService
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapStyleSelection
import one.meshcore.map.USER_LOCATE_SPAN_DEG
import one.meshcore.map.haversineMeters
import one.meshcore.map.normalizedWorldLongitude
import one.meshcore.map.ui.LocalMapOffline
import one.meshcore.map.ui.MapDisplayChrome
import one.meshcore.map.ui.MapLibreHost
import one.meshcore.map.ui.MapLocateButton
import one.meshcore.map.ui.MapOptionsMenu
import one.meshcore.map.ui.MapOutlierExclusionPill
import one.meshcore.map.ui.rememberMapDisplayChrome
import one.meshcore.map.ui.rememberNetworkOnlyStyleGate
import one.meshcore.model.Uuid
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.remotenode.FixedRoundingMode
import one.meshcore.remotenode.formatFixed
import one.meshcore.rf.ClearanceStatus
import one.meshcore.rf.formatLineOfSightShareText
import one.meshcore.tools.LineOfSightUiState
import one.meshcore.tools.LineOfSightViewModel
import one.meshcore.tools.LosAnalysisFailure
import one.meshcore.tools.LosAnalysisStatus
import one.meshcore.tools.LosPointId
import one.meshcore.tools.LosSelectedPoint
import one.meshcore.tools.REPEATER_DRAG_HINT_MS
import one.meshcore.tools.acceptUserCameraRegion
import one.meshcore.tools.analyze
import one.meshcore.tools.analyzeWithRepeater
import one.meshcore.tools.clear
import one.meshcore.tools.clearAnalysisResults
import one.meshcore.tools.clearPointA
import one.meshcore.tools.clearPointB
import one.meshcore.tools.consumeCameraTarget
import one.meshcore.tools.dismissOutlierNotice
import one.meshcore.tools.frameOnUser
import one.meshcore.tools.loadRepeaters
import one.meshcore.tools.offPathSegmentArDistanceMeters
import one.meshcore.tools.repeaterVisualizationPathFraction
import one.meshcore.tools.restoreCameraAfterMapRecreation
import one.meshcore.tools.retryFailedElevations
import one.meshcore.tools.seedDeviceFrequency
import one.meshcore.tools.selectPoint
import one.meshcore.tools.setPointA
import one.meshcore.tools.setPointB
import one.meshcore.tools.setRepeaterOffPath
import one.meshcore.tools.shouldShowRepeaterDragHint
import one.meshcore.tools.showAllFromOutlierNotice
import one.meshcore.tools.toggleContact
import one.meshcore.tools.updateAdditionalHeight
import one.meshcore.tools.updateRepeaterPosition
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.icons.CloseIconButton
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.menu.McMenuRole
import one.meshcore.ui.onTint
import one.meshcore.ui.plainTextClipEntry
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.tint

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LineOfSightScreen(
    modifier: Modifier = Modifier,
    elevationService: ElevationService? = null,
    contactService: (() -> one.meshcore.contact.ContactService?)? = null,
    radioId: () -> Uuid? = { null },
    deviceFrequencyKHz: Long? = null,
    shareText: (String) -> Unit = {},
    preferences: one.meshcore.prefs.PreferencesStore? = null,
    mapDisplayPreferences: one.meshcore.map.MapDisplayPreferencesStore? = null,
    isOffline: Boolean = LocalMapOffline.current,
    locationService: LocationService? = null,
    workspace: LineOfSightViewModel? = null,
    onBack: (() -> Unit)? = null,
) {
    val viewModel =
        rememberLineOfSightViewModel(elevationService, contactService, radioId, deviceFrequencyKHz, workspace)

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    var hadRepeater by remember { mutableStateOf(false) }
    var hasSeenDragHint by remember { mutableStateOf(false) }
    var showDragHint by remember { mutableStateOf(false) }
    LaunchedEffect(preferences) {
        hasSeenDragHint = preferences?.getBoolean(PersistenceKeys.HAS_SEEN_REPEATER_DRAG_HINT) == true
    }
    val mapChrome = rememberMapDisplayChrome(mapDisplayPreferences, preferences)
    val (styleDisabled, styleDisabledReason) = rememberNetworkOnlyStyleGate(isNetworkAvailable = !isOffline)
    val liveRepeater = uiState.repeaterPoint
    LaunchedEffect(liveRepeater != null, liveRepeater?.isOnPath) {
        val onPath = liveRepeater?.isOnPath == true
        if (shouldShowRepeaterDragHint(hadRepeater, onPath, hasSeenDragHint)) {
            showDragHint = true
            hasSeenDragHint = true
            preferences?.putBoolean(PersistenceKeys.HAS_SEEN_REPEATER_DRAG_HINT, true)
            delay(REPEATER_DRAG_HINT_MS)
            showDragHint = false
        }
        hadRepeater = liveRepeater != null
    }

    val clearanceLabels = clearanceLabels()

    val target = uiState.cameraTarget
    val targetVersion = uiState.cameraTargetVersion
    LaunchedEffect(viewModel, target, targetVersion) {
        if (target != null) {
            viewModel.consumeCameraTarget(targetVersion)
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            AppNestedTopBar(
                title = stringResource(R.string.tools_line_of_sight),
                onBack = onBack,
            )
        },
    ) { innerPadding ->
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .padding(top = innerPadding.calculateTopPadding()),
        ) {
            if (shouldShowLosSideBySide(maxWidth.value, maxHeight.value)) {
                val panelWidth = losAnalysisPanelWidthDp(maxWidth.value)
                Row(
                    Modifier
                        .fillMaxSize()
                        .padding(bottom = innerPadding.calculateBottomPadding()),
                ) {
                    LosAnalysisPane(
                        viewModel = viewModel,
                        clearanceLabels = clearanceLabels,
                        shareText = shareText,
                        showDragHint = showDragHint,
                        modifier = Modifier.width(panelWidth.dp).fillMaxHeight(),
                    )
                    VerticalDivider(thickness = LOS_DIVIDER_WIDTH_DP.dp)
                    LosMapCanvas(
                        viewModel = viewModel,
                        mapChrome = mapChrome,
                        isOffline = isOffline,
                        locationService = locationService,
                        styleDisabled = styleDisabled,
                        styleDisabledReason = styleDisabledReason,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
            } else {
                val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                val effectivePeekHeight = LOS_COLLAPSED_SHEET_PEEK_HEIGHT + navBarBottom
                val sheetState = rememberBottomSheetState(
                    initialValue = SheetValue.PartiallyExpanded,
                    enabledValues = setOf(SheetValue.PartiallyExpanded, SheetValue.Expanded),
                )
                val scaffoldState = rememberBottomSheetScaffoldState(bottomSheetState = sheetState)
                val scope = rememberCoroutineScope()
                val backState = rememberNavigationEventState(NavigationEventInfo.None)
                NavigationBackHandler(
                    state = backState,
                    isBackEnabled = sheetState.currentValue == SheetValue.Expanded,
                    onBackCompleted = { scope.launch { sheetState.partialExpand() } },
                )
                LaunchedEffect(uiState.relocatingPoint) {
                    if (uiState.relocatingPoint != null && sheetState.currentValue == SheetValue.Expanded) {
                        sheetState.partialExpand()
                    }
                }
                val showExpandedSheet =
                    sheetState.currentValue == SheetValue.Expanded || sheetState.targetValue == SheetValue.Expanded
                BottomSheetScaffold(
                    scaffoldState = scaffoldState,
                    sheetPeekHeight = effectivePeekHeight,
                    sheetShape = BottomSheetDefaults.ExpandedShape,
                    sheetDragHandle = { BottomSheetDefaults.DragHandle() },
                    sheetContent = {
                        val sheetBottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                        Box(Modifier.fillMaxSize()) {
                            if (showExpandedSheet) {
                                LosAnalysisPane(
                                    viewModel = viewModel,
                                    clearanceLabels = clearanceLabels,
                                    shareText = shareText,
                                    showDragHint = showDragHint,
                                    useSurface = false,
                                    bottomInset = sheetBottomInset,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                LosCollapsedSummaryBar(
                                    uiState = uiState,
                                    clearanceLabels = clearanceLabels,
                                    onExpand = { scope.launch { sheetState.expand() } },
                                    onCancelRelocate = { viewModel.relocatingPoint = null },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(LOS_COLLAPSED_SUMMARY_HEIGHT),
                                )
                            }
                        }
                    },
                ) { _ ->
                    LosMapCanvas(
                        viewModel = viewModel,
                        mapChrome = mapChrome,
                        isOffline = isOffline,
                        locationService = locationService,
                        styleDisabled = styleDisabled,
                        styleDisabledReason = styleDisabledReason,
                        overlayBottomInset = effectivePeekHeight,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

@Composable
private fun LosAnalysisPane(
    viewModel: LineOfSightViewModel,
    clearanceLabels: Map<ClearanceStatus, String>,
    shareText: (String) -> Unit,
    showDragHint: Boolean,
    modifier: Modifier = Modifier,
    useSurface: Boolean = true,
    bottomInset: Dp = 0.dp,
) {
    val content: @Composable () -> Unit = {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AnalysisSheetContent(
                viewModel = viewModel,
                clearanceLabels = clearanceLabels,
                shareText = shareText,
                showMapHints = true,
                showDragHint = showDragHint,
            )
            if (bottomInset > 0.dp) {
                Spacer(Modifier.height(bottomInset))
            }
        }
    }
    if (useSurface) {
        Surface(tonalElevation = 3.dp, modifier = modifier) { content() }
    } else {
        androidx.compose.foundation.layout.Box(modifier = modifier) { content() }
    }
}

@Composable
internal fun LosCollapsedSummaryBar(
    uiState: LineOfSightUiState,
    clearanceLabels: Map<ClearanceStatus, String>,
    onExpand: () -> Unit,
    onCancelRelocate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val relocatingPoint = uiState.relocatingPoint
    if (relocatingPoint != null) {
        Row(
            modifier = modifier.padding(horizontal = PreferenceHubCardPadding),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RelocatingBanner(
                pointName = stringResource(relocatingPoint.labelResource()),
                modifier = Modifier.weight(1f),
            )
            CloseIconButton(
                onClick = onCancelRelocate,
                contentDescription = stringResource(losRelocateDismissSpokenResource()),
            )
        }
        return
    }
    val summaryText = resolveLosSummaryText(uiState, clearanceLabels)
    Row(
        modifier = modifier
            .clickable(
                onClickLabel = stringResource(R.string.tools_line_of_sight_points),
                onClick = onExpand,
            )
            .padding(horizontal = PreferenceHubCardPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LOS_SUMMARY_ROW_GAP),
    ) {
        LosSummaryLeading(uiState = uiState)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = summaryText.headline,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = summaryText.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            painter = painterResource(AppIcons.KeyboardArrowUp),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private data class LosSummaryText(val headline: String, val subtitle: String)

@Composable
private fun resolveLosSummaryText(
    uiState: LineOfSightUiState,
    clearanceLabels: Map<ClearanceStatus, String>,
): LosSummaryText {
    val droppedPinLabel = stringResource(R.string.tools_line_of_sight_dropped_pin)
    val pointA = uiState.pointA
    val pointB = uiState.pointB
    return when {
        uiState.isAnalyzing -> LosSummaryText(
            headline = stringResource(R.string.tools_line_of_sight_analyzing),
            subtitle = losSummaryRouteText(pointA, pointB, droppedPinLabel),
        )
        uiState.analysisStatus is LosAnalysisStatus.Result -> {
            val analysis = uiState.analysisStatus.value
            val clearance = clearanceLabels[analysis.clearanceStatus].orEmpty()
            LosSummaryText(
                headline = "$clearance · ${formatLosDistance(analysis.distanceMeters)}",
                subtitle = losSummaryRouteText(pointA, pointB, droppedPinLabel),
            )
        }
        uiState.analysisStatus is LosAnalysisStatus.RelayResult -> {
            val relay = uiState.analysisStatus.value
            val clearance = clearanceLabels[relay.overallStatus].orEmpty()
            LosSummaryText(
                headline = "$clearance · ${formatLosDistance(relay.totalDistanceMeters)}",
                subtitle = losSummaryRouteText(pointA, pointB, droppedPinLabel),
            )
        }
        uiState.analysisStatus is LosAnalysisStatus.Error -> LosSummaryText(
            headline = stringResource(R.string.tools_line_of_sight_analysis_failed),
            subtitle = uiState.analysisStatus.failure.message(),
        )
        pointA != null && pointB != null -> LosSummaryText(
            headline = losSummaryRouteText(pointA, pointB, droppedPinLabel),
            subtitle = formatLosDistance(haversineMeters(pointA.coordinate, pointB.coordinate)),
        )
        pointA != null || pointB != null -> {
            val selected = pointA ?: checkNotNull(pointB)
            val missingLabel = stringResource(
                if (pointA == null) R.string.tools_line_of_sight_point_a else R.string.tools_line_of_sight_point_b,
            )
            val notSelected = stringResource(R.string.tools_line_of_sight_not_selected)
            LosSummaryText(
                headline = selected.displayName(droppedPinLabel),
                subtitle = "$missingLabel: $notSelected",
            )
        }
        else -> LosSummaryText(
            headline = stringResource(R.string.tools_line_of_sight_select_two_points),
            subtitle = stringResource(R.string.tools_line_of_sight_long_press_points_hint),
        )
    }
}

private fun losSummaryRouteText(
    pointA: LosSelectedPoint?,
    pointB: LosSelectedPoint?,
    droppedPinLabel: String,
): String {
    val labelA = pointA?.displayName(droppedPinLabel).orEmpty()
    val labelB = pointB?.displayName(droppedPinLabel).orEmpty()
    return "$labelA → $labelB"
}

@Composable
private fun LosSummaryLeading(uiState: LineOfSightUiState) {
    when {
        uiState.isAnalyzing -> CircularProgressIndicator(
            modifier = Modifier.size(LOS_SUMMARY_ICON_SIZE),
            strokeWidth = LOS_SUMMARY_PROGRESS_STROKE,
        )
        uiState.analysisStatus is LosAnalysisStatus.Result -> {
            val clearance = uiState.analysisStatus.value.clearanceStatus
            Icon(
                painter = painterResource(clearance.statusIcon()),
                contentDescription = null,
                tint = clearance.signalChromeRole().tint(),
                modifier = Modifier.size(LOS_SUMMARY_ICON_SIZE),
            )
        }
        uiState.analysisStatus is LosAnalysisStatus.RelayResult -> {
            val overall = uiState.analysisStatus.value.overallStatus
            Icon(
                painter = painterResource(overall.statusIcon()),
                contentDescription = null,
                tint = overall.signalChromeRole().tint(),
                modifier = Modifier.size(LOS_SUMMARY_ICON_SIZE),
            )
        }
        uiState.analysisStatus is LosAnalysisStatus.Error -> Icon(
            painter = painterResource(AppIcons.Warning),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(LOS_SUMMARY_ICON_SIZE),
        )
        else -> LosSummaryEndpointDots(
            hasPointA = uiState.pointA != null,
            hasPointB = uiState.pointB != null,
        )
    }
}

@Composable
private fun LosSummaryEndpointDots(hasPointA: Boolean, hasPointB: Boolean) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(LOS_SUMMARY_DOT_GAP),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LosSummaryDot(label = TERRAIN_ENDPOINT_A, role = LOS_ENDPOINT_A_ROLE, filled = hasPointA)
        LosSummaryDot(label = TERRAIN_ENDPOINT_B, role = LOS_ENDPOINT_B_ROLE, filled = hasPointB)
    }
}

@Composable
private fun LosSummaryDot(label: String, role: one.meshcore.ui.SignalChromeRole, filled: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val fill = if (filled) role.tint() else losPointMarkerEmptyFill(scheme.onSurface)
    val contentColor = losPointMarkerLabelColor(filled, role.onTint(), scheme.onSurface)
    Box(
        modifier = Modifier
            .size(LOS_SUMMARY_DOT_SIZE)
            .clip(CircleShape)
            .background(fill),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = contentColor,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
        )
    }
}

internal val LOS_ANALYSIS_FAILED_ICON_SIZE = 36.dp

internal val LOS_ELEVATION_UNAVAILABLE_ICON get() = AppIcons.Warning

internal fun toggledLosPoint(current: LosPointId?, tapped: LosPointId): LosPointId? =
    if (current == tapped) null else tapped

private fun runLosAnalysis(viewModel: LineOfSightViewModel) {
    if (viewModel.repeaterPoint != null) {
        viewModel.analyzeWithRepeater()
    } else {
        viewModel.analyze()
    }
}

@Composable
internal fun AnalysisSheetContent(
    viewModel: LineOfSightViewModel,
    clearanceLabels: Map<ClearanceStatus, String>,
    shareText: (String) -> Unit,
    showMapHints: Boolean,
    showDragHint: Boolean,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LosPointsSection(
        viewModel = viewModel,
        shareText = shareText,
        showMapHints = showMapHints,
        showDragHint = showDragHint,
    )
    val hasResult = uiState.analysisStatus is LosAnalysisStatus.Result ||
        uiState.analysisStatus is LosAnalysisStatus.RelayResult
    val isError = uiState.analysisStatus is LosAnalysisStatus.Error
    val terrainTitle = stringResource(R.string.tools_line_of_sight_terrain_profile)

    if (shouldShowLosAnalyzeButton(uiState.canAnalyze, hasResult, isError)) {
        Box(Modifier.padding(horizontal = PreferenceHubCardPadding)) {
            AnalyzeLosButton(
                isAnalyzing = uiState.isAnalyzing,
                onClick = { runLosAnalysis(viewModel) },
            )
        }
    }
    if (shouldShowLosRfSettingsBeforeResult(uiState.canAnalyze, hasResult, isError)) {
        RfSettingsSection(viewModel = viewModel)
    }

    when (val status = uiState.analysisStatus) {
        LosAnalysisStatus.Idle -> Unit
        is LosAnalysisStatus.Error -> LosAnalysisError(status, viewModel)
        is LosAnalysisStatus.Result -> LosAnalysisResult(
            status = status,
            viewModel = viewModel,
            clearanceLabels = clearanceLabels,
            terrainTitle = terrainTitle,
            shareText = shareText,
            showDragHint = showDragHint,
        )
        is LosAnalysisStatus.RelayResult -> LosAnalysisRelay(
            status = status,
            viewModel = viewModel,
            terrainTitle = terrainTitle,
            showDragHint = showDragHint,
        )
    }

    if (hasResult) {
        OutlinedButton(
            onClick = { viewModel.clear() },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PreferenceHubCardPadding),
        ) {
            Text(stringResource(R.string.tools_line_of_sight_clear))
        }
    }
}

@Composable
private fun LosPointsSection(
    viewModel: LineOfSightViewModel,
    shareText: (String) -> Unit,
    showMapHints: Boolean,
    showDragHint: Boolean,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    var editingPoint by remember { mutableStateOf<LosPointId?>(null) }
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.tools_line_of_sight_points),
    ) {
        val relocatingPoint = uiState.relocatingPoint
        if (relocatingPoint != null) {
            row(key = "relocating") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(PreferenceHubCardPadding),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RelocatingBanner(
                        pointName = stringResource(relocatingPoint.labelResource()),
                        modifier = Modifier.weight(1f),
                    )
                    CloseIconButton(
                        onClick = { viewModel.relocatingPoint = null },
                        contentDescription = stringResource(losRelocateDismissSpokenResource()),
                    )
                }
            }
        } else {
            row(key = "point_a") {
                PointSummaryRow(
                    title = stringResource(R.string.tools_line_of_sight_point_a),
                    markerLabel = TERRAIN_ENDPOINT_A,
                    markerRole = LOS_ENDPOINT_A_ROLE,
                    point = uiState.pointA,
                    shareText = shareText,
                    isEditing = editingPoint == LosPointId.POINT_A,
                    onToggleEdit = { editingPoint = toggledLosPoint(editingPoint, LosPointId.POINT_A) },
                    onClear = { viewModel.clearPointA() },
                    onRelocate = {
                        viewModel.relocatingPoint = toggledLosPoint(uiState.relocatingPoint, LosPointId.POINT_A)
                    },
                    relocateEnabled = uiState.relocatingPoint == null ||
                        uiState.relocatingPoint == LosPointId.POINT_A,
                    onHeight = { viewModel.updateAdditionalHeight(LosPointId.POINT_A, it) },
                )
            }
            if (uiState.shouldShowRepeaterRow) {
                row(key = "repeater") {
                    RepeaterSection(
                        viewModel = viewModel,
                        shareText = shareText,
                        showDragHint = showDragHint,
                        isEditing = editingPoint == LosPointId.REPEATER,
                        onToggleEdit = { editingPoint = toggledLosPoint(editingPoint, LosPointId.REPEATER) },
                    )
                }
            }
            row(key = "point_b") {
                PointSummaryRow(
                    title = stringResource(R.string.tools_line_of_sight_point_b),
                    markerLabel = TERRAIN_ENDPOINT_B,
                    markerRole = LOS_ENDPOINT_B_ROLE,
                    point = uiState.pointB,
                    shareText = shareText,
                    isEditing = editingPoint == LosPointId.POINT_B,
                    onToggleEdit = { editingPoint = toggledLosPoint(editingPoint, LosPointId.POINT_B) },
                    onClear = { viewModel.clearPointB() },
                    onRelocate = {
                        viewModel.relocatingPoint = toggledLosPoint(uiState.relocatingPoint, LosPointId.POINT_B)
                    },
                    relocateEnabled = uiState.relocatingPoint == null ||
                        uiState.relocatingPoint == LosPointId.POINT_B,
                    onHeight = { viewModel.updateAdditionalHeight(LosPointId.POINT_B, it) },
                )
            }
            if (showMapHints && (uiState.pointA == null || uiState.pointB == null)) {
                row(key = "long_press_hint") {
                    Text(
                        text = stringResource(R.string.tools_line_of_sight_long_press_points_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(PreferenceHubCardPadding),
                    )
                }
            }
            if (uiState.elevationFetchFailed) {
                row(key = "elevation_failed") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(PreferenceHubCardPadding),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(LOS_SECTION_ICON_GAP),
                    ) {
                        Icon(
                            painter = painterResource(LOS_ELEVATION_UNAVAILABLE_ICON),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(LOS_SECTION_ICON_DP.dp),
                        )
                        Text(
                            text = stringResource(R.string.localizable_common_error_no_elevation_data),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { viewModel.retryFailedElevations() }) {
                            Text(stringResource(R.string.tools_line_of_sight_retry))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LosAnalysisError(status: LosAnalysisStatus.Error, viewModel: LineOfSightViewModel) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PreferenceHubCardPadding),
    ) {
        Icon(
            painter = painterResource(AppIcons.Warning),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(LOS_ANALYSIS_FAILED_ICON_SIZE),
        )
        Text(
            text = stringResource(R.string.tools_line_of_sight_analysis_failed),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = status.failure.message(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FilledTonalButton(
            onClick = { runLosAnalysis(viewModel) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.tools_line_of_sight_retry))
        }
    }
}

@Composable
private fun LosAnalysisResult(
    status: LosAnalysisStatus.Result,
    viewModel: LineOfSightViewModel,
    clearanceLabels: Map<ClearanceStatus, String>,
    terrainTitle: String,
    shareText: (String) -> Unit,
    showDragHint: Boolean,
) {
    val shareLabels = lineOfSightShareLabels()
    ResultsCard(status.value)
    LosTerrainProfile(
        viewModel = viewModel,
        title = terrainTitle,
        showDragHint = showDragHint,
    )
    OutlinedButton(
        onClick = {
            val clearance = clearanceLabels[status.value.clearanceStatus].orEmpty()
            shareText(
                formatLineOfSightShareText(
                    analysis = status.value,
                    clearanceLabel = clearance,
                    elevationNote = terrainTitle,
                    labels = shareLabels,
                ),
            )
        },
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PreferenceHubCardPadding),
    ) {
        Text(stringResource(R.string.tools_line_of_sight_share))
    }
    RfSettingsSection(viewModel = viewModel)
}

@Composable
private fun LosAnalysisRelay(
    status: LosAnalysisStatus.RelayResult,
    viewModel: LineOfSightViewModel,
    terrainTitle: String,
    showDragHint: Boolean,
) {
    RelayResultsCard(status.value)
    LosTerrainProfile(
        viewModel = viewModel,
        title = terrainTitle,
        showDragHint = showDragHint,
    )
    RfSettingsSection(viewModel = viewModel)
}

@Composable
private fun LosTerrainProfile(viewModel: LineOfSightViewModel, title: String, showDragHint: Boolean) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    val onPathRepeater = uiState.repeaterPoint?.takeIf { it.isOnPath }
    val visualizationFraction = repeaterVisualizationPathFraction(
        uiState.repeaterPoint,
        uiState.elevationProfileAr,
        uiState.elevationProfileRb,
    )
    val junctionDistanceMeters = offPathSegmentArDistanceMeters(
        uiState.repeaterPoint,
        uiState.analysisStatus,
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PreferenceHubCardPadding),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TerrainProfileHeader(title, uiState.refractionK)
        FresnelTerrainChart(
            samples = uiState.terrainProfileSamples,
            terrainColor = MaterialTheme.colorScheme.outline,
            losColor = MaterialTheme.colorScheme.onSurface,
            fresnelColor = LOS_FRESNEL_CLEAR_ROLE.tint(),
            obstructedColor = LOS_FRESNEL_OBSTRUCTED_ROLE.tint().copy(alpha = FRESNEL_OBSTRUCTED_ALPHA),
            repeaterPathFraction = visualizationFraction,
            junctionDistanceMeters = junctionDistanceMeters,
            onRepeaterDrag = if (onPathRepeater != null) {
                viewModel::updateRepeaterPosition
            } else {
                null
            },
            showDragHint = showDragHint && onPathRepeater != null,
        )
        TerrainProfileLegend(showRepeater = uiState.repeaterPoint != null)
        IndirectRouteCaption(offPath = uiState.repeaterPoint?.isOnPath == false)
    }
}

@StringRes fun LosAnalysisFailure.messageResource(): Int? = when (this) {
    LosAnalysisFailure.InvalidResponse -> R.string.localizable_common_error_invalid_response
    LosAnalysisFailure.NoData -> R.string.localizable_common_error_no_elevation_data
    LosAnalysisFailure.RateLimited -> R.string.localizable_common_error_rate_limited
    is LosAnalysisFailure.NetworkError, is LosAnalysisFailure.ApiError, is LosAnalysisFailure.Unknown -> null
}

@Composable
fun LosAnalysisFailure.message(): String = when (this) {
    is LosAnalysisFailure.NetworkError ->
        stringResource(R.string.localizable_common_error_network_error, reason)
    is LosAnalysisFailure.ApiError -> stringResource(R.string.localizable_common_error_api_error, detail)
    is LosAnalysisFailure.Unknown -> detail
    else -> stringResource(checkNotNull(messageResource()))
}

internal val LOS_COLLAPSED_SUMMARY_HEIGHT = 68.dp
internal val LOS_COLLAPSED_SHEET_PEEK_HEIGHT = 116.dp
private val LOS_SUMMARY_ROW_GAP = 12.dp
private val LOS_SUMMARY_ICON_SIZE = 24.dp
private val LOS_SUMMARY_PROGRESS_STROKE = 2.dp
private val LOS_SUMMARY_DOT_SIZE = 22.dp
private val LOS_SUMMARY_DOT_GAP = 4.dp

internal const val LOS_MIN_ANALYSIS_WIDTH_DP = 320
internal const val LOS_PREFERRED_ANALYSIS_WIDTH_DP = 400
internal const val LOS_MIN_MAP_WIDTH_DP = 320
internal const val LOS_MIN_ANALYSIS_HEIGHT_DP = 420
internal const val LOS_MIN_MAP_HEIGHT_DP = 280
internal const val LOS_DIVIDER_WIDTH_DP = 1

internal fun shouldShowLosSideBySide(widthDp: Float, heightDp: Float): Boolean =
    widthDp >= LOS_MIN_ANALYSIS_WIDTH_DP + LOS_MIN_MAP_WIDTH_DP + LOS_DIVIDER_WIDTH_DP &&
        heightDp >= maxOf(LOS_MIN_ANALYSIS_HEIGHT_DP, LOS_MIN_MAP_HEIGHT_DP)

internal fun losAnalysisPanelWidthDp(containerWidthDp: Float): Int =
    (containerWidthDp - LOS_MIN_MAP_WIDTH_DP - LOS_DIVIDER_WIDTH_DP).toInt()
        .coerceIn(LOS_MIN_ANALYSIS_WIDTH_DP, LOS_PREFERRED_ANALYSIS_WIDTH_DP)

internal fun shouldShowLosAnalyzeButton(canAnalyze: Boolean, hasResult: Boolean, isError: Boolean): Boolean =
    !isError && (canAnalyze || hasResult)

internal fun shouldShowLosRfSettingsBeforeResult(canAnalyze: Boolean, hasResult: Boolean, isError: Boolean): Boolean =
    canAnalyze && !hasResult && !isError

internal fun losRelocateDismissSpokenResource() = R.string.android_localizable_common_close

@Composable
internal fun rememberLineOfSightViewModel(
    elevationService: ElevationService?,
    contactService: (() -> ContactService?)?,
    radioId: () -> Uuid?,
    deviceFrequencyKHz: Long?,
    workspace: LineOfSightViewModel? = null,
): LineOfSightViewModel {
    val currentContactService by rememberUpdatedState(contactService)
    val currentRadioId by rememberUpdatedState(radioId)
    val contactServiceIdentity = contactService?.invoke()
    val radioIdentity = radioId()
    val viewModel = workspace ?: remember(elevationService) {
        LineOfSightViewModel(
            elevationService = elevationService,
            fetchContacts = { id -> currentContactService?.invoke()?.getContacts(id) ?: emptyList() },
            radioIdProvider = { currentRadioId() },
        )
    }
    DisposableEffect(viewModel, workspace) {
        onDispose { if (workspace == null) viewModel.close() }
    }
    LaunchedEffect(viewModel, contactServiceIdentity, radioIdentity, deviceFrequencyKHz) {
        viewModel.seedDeviceFrequency(deviceFrequencyKHz)
        viewModel.loadRepeaters()
    }
    return viewModel
}

@Composable
internal fun RelocatingBanner(pointName: String, modifier: Modifier = Modifier) {
    val relocating = stringResource(R.string.tools_line_of_sight_relocating, pointName)
    val instruction = stringResource(R.string.tools_line_of_sight_tap_map_instruction)
    Column(
        modifier = modifier.semantics(mergeDescendants = true) {
            contentDescription = "$relocating $instruction"
        },
        horizontalAlignment = Alignment.Start,
    ) {
        Text(relocating, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Text(
            text = instruction,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

internal fun LosPointId.labelResource() = when (this) {
    LosPointId.POINT_A -> R.string.tools_line_of_sight_point_a
    LosPointId.POINT_B -> R.string.tools_line_of_sight_point_b
    LosPointId.REPEATER -> R.string.tools_line_of_sight_repeater
}

@Composable
internal fun LosMapCanvas(
    viewModel: LineOfSightViewModel,
    mapChrome: MapDisplayChrome,
    isOffline: Boolean,
    locationService: LocationService?,
    styleDisabled: (MapStyleSelection) -> Boolean,
    styleDisabledReason: (MapStyleSelection) -> String?,
    overlayBottomInset: Dp = 0.dp,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel) { viewModel.restoreCameraAfterMapRecreation() }
    DisposableEffect(viewModel) {
        onDispose { viewModel.dismissOutlierNotice() }
    }
    Box(modifier) {
        MapLibreHost(
            points = uiState.mapPoints,
            lines = uiState.mapLines,
            style = mapChrome.style,
            initialCamera = uiState.cameraRegion,
            cameraTarget = uiState.cameraTarget,
            cameraTargetVersion = uiState.cameraTargetVersion,
            colorSchemePreference = mapChrome.colorScheme,
            isOffline = isOffline,
            showLabels = mapChrome.showLabels,
            showsGrid = mapChrome.showGrid,
            clusteringEnabled = mapChrome.clusteringEnabled,
            northLocked = mapChrome.northLocked,
            showsUserLocation = true,
            showsScale = true,
            onCameraIdle = { region ->
                viewModel.acceptUserCameraRegion(region)
            },
            onPointClick = { id ->
                val contact = uiState.repeatersWithLocation.firstOrNull { it.id.value == id }
                if (contact != null) {
                    viewModel.toggleContact(contact)
                }
            },
            onMapClick = { latLng -> placeOrRelocate(viewModel, latLng) },
            onMapLongPress = { latLng -> placeOrRelocate(viewModel, latLng) },
            modifier = Modifier.fillMaxSize(),
        )
        MapOutlierExclusionPill(
            notice = uiState.outlierNotice,
            onShowAll = { viewModel.showAllFromOutlierNotice() },
            onDismiss = { viewModel.dismissOutlierNotice() },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(
                    end = 12.dp,
                    bottom = overlayBottomInset + LOS_MAP_FAB_BOTTOM_GAP,
                ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.End,
        ) {
            if (locationService != null) {
                MapLocateButton(
                    locationService = locationService,
                    knownLocation = { null },
                    onFrame = { region -> viewModel.frameOnUser(region.center) },
                    freshFixOnly = true,
                    spanDeg = USER_LOCATE_SPAN_DEG,
                )
            }
            MapOptionsMenu(
                chrome = mapChrome,
                styleDisabled = styleDisabled,
                styleDisabledReason = styleDisabledReason,
            )
        }
        FilledTonalButton(
            onClick = {
                val target = placementCoordinate(
                    center = viewModel.cameraRegion?.center ?: DEFAULT_MAP_CENTER,
                    pointA = viewModel.pointA?.coordinate,
                    placingB = viewModel.pointA != null &&
                        viewModel.pointB == null &&
                        viewModel.relocatingPoint == null,
                )
                placeOrRelocate(viewModel, target)
            },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = overlayBottomInset + LOS_DROP_PIN_BOTTOM_GAP),
        ) {
            Text(stringResource(R.string.settings_location_picker_drop_pin))
        }
    }
}

private fun placeOrRelocate(viewModel: LineOfSightViewModel, latLng: LatLng) {
    val coordinate = latLng.normalizedWorldLongitude()
    val relocating = viewModel.relocatingPoint
    if (relocating != null) {
        handleRelocation(viewModel, relocating, coordinate)
    } else {
        viewModel.selectPoint(at = coordinate)
        viewModel.shouldAutoZoomOnNextResult = true
    }
}

private fun placementCoordinate(center: LatLng, pointA: LatLng?, placingB: Boolean): LatLng {
    val normalizedCenter = center.normalizedWorldLongitude()
    val same = placingB &&
        pointA != null &&
        kotlin.math.abs(normalizedCenter.latitude - pointA.latitude) < COORD_SAME_EPSILON &&
        kotlin.math.abs(normalizedCenter.longitude - pointA.longitude) < COORD_SAME_EPSILON
    return if (same) {
        LatLng(
            latitude = (pointA.latitude + POINT_B_NUDGE_DEG).coerceIn(-LATITUDE_MAX, LATITUDE_MAX),
            longitude = (pointA.longitude + POINT_B_NUDGE_DEG).coerceIn(-LONGITUDE_MAX, LONGITUDE_MAX),
        )
    } else {
        normalizedCenter
    }
}

private fun handleRelocation(viewModel: LineOfSightViewModel, pointId: LosPointId, latLng: LatLng) {
    when (pointId) {
        LosPointId.POINT_A -> viewModel.setPointA(latLng)
        LosPointId.POINT_B -> viewModel.setPointB(latLng)
        LosPointId.REPEATER -> viewModel.setRepeaterOffPath(latLng)
    }
    viewModel.clearAnalysisResults()
    viewModel.relocatingPoint = null
}

@Composable
internal fun ManualCoordinateFields(viewModel: LineOfSightViewModel) {
    var lat by remember { mutableStateOf("37.7749") }
    var lon by remember { mutableStateOf("-122.4194") }
    AppOutlinedTextField(
        value = lat,
        onValueChange = { lat = it },
        label = { Text(stringResource(R.string.settings_location_picker_latitude)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    AppOutlinedTextField(
        value = lon,
        onValueChange = { lon = it },
        label = { Text(stringResource(R.string.settings_location_picker_longitude)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Button(
        onClick = {
            val la = lat.toDoubleOrNull() ?: return@Button
            val lo = lon.toDoubleOrNull() ?: return@Button
            viewModel.selectPoint(LatLng(la, lo))
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            stringResource(R.string.tools_line_of_sight_point_a) + " / " +
                stringResource(R.string.tools_line_of_sight_point_b),
        )
    }
}

internal const val LOS_DROP_PIN_BOTTOM_GAP_DP = 12f
internal const val LOS_MAP_FAB_BOTTOM_GAP_DP = 64f
private val LOS_DROP_PIN_BOTTOM_GAP = LOS_DROP_PIN_BOTTOM_GAP_DP.dp
private val LOS_MAP_FAB_BOTTOM_GAP = LOS_MAP_FAB_BOTTOM_GAP_DP.dp

private const val COORD_SAME_EPSILON = 1e-6
private const val POINT_B_NUDGE_DEG = 0.5
private const val LATITUDE_MAX = 90.0
private const val LONGITUDE_MAX = 180.0

private val DEFAULT_MAP_CENTER = LatLng(20.0, 0.0)

@Composable
internal fun PointActionButtons(
    pointLabel: String,
    coordinate: LatLng,
    shareText: (String) -> Unit,
    isEditing: Boolean,
    relocateEnabled: Boolean,
    onRelocate: () -> Unit,
    onToggleEdit: () -> Unit,
    onClear: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val uiBridge = LocalActivityUiHost.current
    val haptics = rememberAppHaptics()
    val coordinateText = losCoordinateText(coordinate)
    Box {
        LosPointIconButton(
            icon = AppIcons.MoreVert,
            contentDescription = stringResource(R.string.android_overflow_menu),
            onClick = { expanded = true },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            McMenuItem(
                text = stringResource(R.string.tools_line_of_sight_open_in_maps),
                leadingIcon = AppIcons.Map,
                onClick = {
                    expanded = false
                    uiBridge.openExternalUrl(
                        mapsGeoUri(
                            latitude = coordinate.latitude,
                            longitude = coordinate.longitude,
                            label = pointLabel,
                        ),
                    )
                },
            )
            McMenuItem(
                text = stringResource(R.string.tools_line_of_sight_copy_coordinates),
                leadingIcon = AppIcons.ContentCopy,
                onClick = {
                    expanded = false
                    scope.launch {
                        clipboard.setClipEntry(plainTextClipEntry(coordinateText))
                        haptics.success()
                    }
                },
            )
            McMenuItem(
                text = stringResource(R.string.tools_line_of_sight_share),
                leadingIcon = LOS_POINT_SHARE_ICON,
                onClick = {
                    expanded = false
                    shareText(coordinateText)
                },
            )
            McMenuItem(
                text = stringResource(R.string.tools_line_of_sight_relocate),
                leadingIcon = LOS_POINT_RELOCATE_ICON,
                enabled = relocateEnabled,
                onClick = {
                    expanded = false
                    onRelocate()
                },
            )
            McMenuItem(
                text = stringResource(
                    if (isEditing) {
                        R.string.localizable_common_save
                    } else {
                        R.string.tools_line_of_sight_edit
                    },
                ),
                leadingIcon = if (isEditing) LOS_POINT_DONE_ICON else LOS_POINT_EDIT_ICON,
                onClick = {
                    expanded = false
                    onToggleEdit()
                },
            )
            McMenuItem(
                text = stringResource(R.string.tools_line_of_sight_clear),
                leadingIcon = LOS_POINT_CLEAR_ICON,
                role = McMenuRole.Destructive,
                onClick = {
                    expanded = false
                    onClear()
                },
            )
        }
    }
}

@Composable
private fun LosPointIconButton(
    @DrawableRes icon: Int,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    rotateDegrees: Float = 0f,
) {
    AppIconButton(
        icon = icon,
        contentDescription = contentDescription,
        onClick = onClick,
        enabled = enabled,
        iconModifier = Modifier
            .size(LOS_POINT_ACTION_ICON_DP.dp)
            .rotate(rotateDegrees),
    )
}

internal fun losCoordinateText(coordinate: LatLng): String =
    "${formatCoord(coordinate.latitude)}, ${formatCoord(coordinate.longitude)}"

private fun formatCoord(value: Double): String = formatFixed(
    value = value,
    fractionDigits = COORD_DISPLAY_DIGITS,
    rounding = FixedRoundingMode.TRUNCATE_TOWARD_ZERO,
    preserveNegativeZero = true,
)

private const val COORD_DISPLAY_DIGITS = 5

internal val LOS_POINT_SHARE_ICON get() = AppIcons.Share
internal val LOS_POINT_RELOCATE_ICON get() = AppIcons.LocationOn
internal val LOS_POINT_EDIT_ICON get() = AppIcons.Straighten
internal val LOS_POINT_DONE_ICON get() = AppIcons.Check
internal val LOS_POINT_CLEAR_ICON get() = AppIcons.Close
private const val LOS_POINT_ACTION_ICON_DP = 22
