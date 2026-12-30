package one.meshcore.tools.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import one.meshcore.backup.SavedTracePathDto
import one.meshcore.backup.TracePathRunDto
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.chat.ui.chatDayLabel
import one.meshcore.chat.ui.chatMonthDayLabel
import one.meshcore.core.resources.R
import one.meshcore.map.CENTER_ON_USER_SPAN_DEG
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapCameraFit
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapFilterHost
import one.meshcore.map.MapFilterState
import one.meshcore.map.MapLine
import one.meshcore.map.MapPoint
import one.meshcore.map.SnrBadgeFormatter
import one.meshcore.map.boundingRegion
import one.meshcore.map.snrQuality
import one.meshcore.map.ui.LocalMapOffline
import one.meshcore.map.ui.MapDisplayChrome
import one.meshcore.map.ui.MapFilterButton
import one.meshcore.map.ui.MapLibreHost
import one.meshcore.map.ui.MapLocateButton
import one.meshcore.map.ui.MapOptionsMenu
import one.meshcore.map.ui.MapOutlierExclusionPill
import one.meshcore.map.ui.MapOutlierNotice
import one.meshcore.map.ui.PathDistanceBanner
import one.meshcore.map.ui.rememberNetworkOnlyStyleGate
import one.meshcore.map.ui.rememberSnrBadgeFormatter
import one.meshcore.map.ui.tracePathBannerHopCount
import one.meshcore.model.Uuid
import one.meshcore.pathedit.PickerNode
import one.meshcore.pathedit.ui.PATH_EDIT_ADD_HOP_ICON
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.ui.formatValue
import one.meshcore.runExceptionFallback
import one.meshcore.trace.HopSnrStats
import one.meshcore.trace.RttTrend
import one.meshcore.trace.SavedTracePathStore
import one.meshcore.trace.TraceHashModeError
import one.meshcore.trace.TraceHashWidth
import one.meshcore.trace.TraceHop
import one.meshcore.trace.TracePathBuilder
import one.meshcore.trace.TracePathMapBuilder
import one.meshcore.trace.TraceResult
import one.meshcore.trace.averageRtt
import one.meshcore.trace.batchSuccessPercent
import one.meshcore.trace.findMatchingSavedPath
import one.meshcore.trace.hopStats
import one.meshcore.trace.isDistanceUsingDeviceLocationFallback
import one.meshcore.trace.latestHopSnr
import one.meshcore.trace.maxRtt
import one.meshcore.trace.minRtt
import one.meshcore.trace.previousSuccessfulRun
import one.meshcore.trace.recentRTTs
import one.meshcore.trace.repeatersWithoutLocation
import one.meshcore.trace.rttComparison
import one.meshcore.trace.runCount
import one.meshcore.trace.savedPathDetailPoints
import one.meshcore.trace.savedPathDetailRttTicks
import one.meshcore.trace.savedPathDetailXTickFractions
import one.meshcore.trace.sparklineDescription
import one.meshcore.trace.sparklinePoints
import one.meshcore.trace.successCount
import one.meshcore.trace.totalPathDistanceMeters
import one.meshcore.trace.traceHashModeForSize
import one.meshcore.ui.AppHaptics
import one.meshcore.ui.ButtonIconLabel
import one.meshcore.ui.CHART_GRID_ALPHA
import one.meshcore.ui.ChartAxisFrame
import one.meshcore.ui.ChartAxisTick
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.PreferenceHubBulletRow
import one.meshcore.ui.PreferenceHubBulletRowGap
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubTopPadding
import one.meshcore.ui.SignalBarMeter
import one.meshcore.ui.barTint
import one.meshcore.ui.drawChartGrid
import one.meshcore.ui.durationMsLabel
import one.meshcore.ui.filledBarCount
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.metricChartXTickInstants
import one.meshcore.ui.metricChartYFraction
import one.meshcore.ui.plainTextClipEntry
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.tint
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TracePathListPane(
    ui: TracePathUiState,
    context: TracePathPaneContext,
    scrollState: ScrollState,
    runTraceRequester: BringIntoViewRequester,
    builder: TracePathBuilder,
    emptyPathHint: String,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(top = PreferenceHubTopPadding, bottom = PreferenceHubSectionGap),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TraceHopListSection(
            hops = context.outboundPath,
            enabled = !ui.isRunning,
            emptyPathHint = emptyPathHint,
            onMoveUp = { index -> ui.afterHopEdit { builder.moveHop(index, index - 1) } },
            onMoveDown = { index -> ui.afterHopEdit { builder.moveHop(index, index + 2) } },
            onRemove = { index -> ui.afterHopEdit { builder.removeHop(index) } },
        )
        OutlinedButton(
            onClick = { ui.showHopPicker = true },
            enabled = !ui.isRunning,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PreferenceHubHorizontalPadding),
        ) {
            ButtonIconLabel(
                title = stringResource(R.string.contacts_path_edit_add_hop),
                icon = PATH_EDIT_ADD_HOP_ICON,
            )
        }
        if (context.outboundPath.isNotEmpty()) {
            PreferenceHubCard {
                TraceAutoReturnRow(
                    autoReturn = ui.autoReturn,
                    enabled = true,
                    onChange = { ui.autoReturn = it },
                )
            }
            PreferenceHubCard {
                TraceBatchRow(
                    enabled = true,
                    batchEnabled = ui.batchEnabled,
                    batchCount = ui.batchCount,
                    onBatchEnabledChange = { ui.batchEnabled = it },
                    onBatchCountChange = { ui.batchCount = it },
                )
            }
            if (context.supportsHashOverride) {
                val unresolvedHopError = stringResource(R.string.contacts_path_management_error_hop_resize_required)
                TraceHashSizeRow(
                    hashSize = context.hashSize,
                    enabled = true,
                    onSelect = { size ->
                        if (builder.setTraceHashMode(traceHashModeForSize(size))) {
                            ui.errorMessage = null
                        } else if (builder.hashModeError.value == TraceHashModeError.UNRESOLVED_HOP) {
                            ui.errorMessage = unresolvedHopError
                        }
                    },
                )
            }
            Text(
                text = builder.fullPathString(ui.autoReturn),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding),
            )
            OutlinedButton(
                onClick = {
                    val text = builder.fullPathString(ui.autoReturn)
                    scope.launch {
                        clipboard.setClipEntry(plainTextClipEntry(text))
                        haptics.success()
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubHorizontalPadding),
            ) {
                Text(stringResource(R.string.contacts_trace_list_copy_path))
            }
            OutlinedButton(
                onClick = { ui.showingClearPath = true },
                enabled = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubHorizontalPadding),
            ) {
                Text(
                    text = stringResource(R.string.contacts_trace_clear_path),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (context.outboundPath.isNotEmpty()) {
            PreferenceHubFooter(
                stringResource(R.string.contacts_trace_list_range_warning),
            )
        }
        TraceRunButton(
            isRunning = ui.isRunning,
            batchProgress = ui.batchProgress,
            enabled = context.canRunTrace,
            isRadioReady = context.isRadioReady,
            batchEnabled = ui.batchEnabled,
            batchSize = ui.batchCount,
            onClick = onRun,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PreferenceHubHorizontalPadding)
                .bringIntoViewRequester(runTraceRequester)
                .onGloballyPositioned { coordinates ->
                    val root = coordinates.findRootCoordinates().size
                    val visible = isLaidOutInWindow(
                        bounds = coordinates.boundsInWindow(),
                        windowWidth = root.width.toFloat(),
                        windowHeight = root.height.toFloat(),
                    )
                    ui.showJumpToPath = !visible
                },
        )
        if (ui.isRunning) {
            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubHorizontalPadding),
            ) {
                Text(stringResource(R.string.contacts_common_cancel))
            }
        }
        if (
            traceListShowsInlineResult(
                showingSheet = ui.showingListResults,
                resultSucceeded = ui.result?.success == true,
                resultMatchesPath = context.resultMatchesPath,
            )
        ) {
            TraceResultSection(
                result = ui.result.takeIf { context.resultMatchesPath },
                batchResults = ui.batchResults,
                isBatchInProgress = ui.isRunning,
                onShowDistanceInfo = { ui.showingDistanceInfo = true },
                batchProgress = ui.batchProgress,
                batchEnabled = ui.batchEnabled,
                batchCount = ui.batchCount,
                matchingSaved = context.matchingSaved,
                onOpenSavedDetail = { context.matchingSaved?.let { ui.detailPath = it } },
            )
        }
        if (context.savedPathStore != null && context.hasRadio) {
            OutlinedButton(
                onClick = onSave,
                enabled = !ui.isRunning && context.canSave,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubHorizontalPadding),
            ) {
                Text(stringResource(R.string.contacts_results_save_path))
            }
        }
        ui.result?.takeIf { it.success }?.let { success ->
            PreferenceHubCard(
                title = stringResource(R.string.contacts_trace_list_round_trip_path),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PreferenceHubHorizontalPadding),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = success.tracedPathString,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = {
                            val text = success.tracedPathString
                            scope.launch {
                                clipboard.setClipEntry(plainTextClipEntry(text))
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.contacts_trace_list_copy_path))
                    }
                }
            }
        }
    }
}

private inline fun TracePathUiState.afterHopEdit(edit: () -> Unit) {
    edit()
    errorMessage = null
}

@Composable
internal fun TracePathMapPane(
    ui: TracePathUiState,
    context: TracePathPaneContext,
    snrFormatter: SnrBadgeFormatter,
    isOffline: Boolean,
    mapChrome: MapDisplayChrome,
    locationService: LocationService?,
    deviceLocation: () -> LatLng?,
    builder: TracePathBuilder,
    haptics: AppHaptics,
    preferences: PreferencesStore?,
    scope: CoroutineScope,
    onRun: () -> Unit,
    onClear: () -> Unit,
    onViewResults: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val overlay = TracePathMapBuilder.displayedOverlay(
        result = ui.result,
        resultMatchesPath = context.resultMatchesPath,
        resultPlot = context.mapPlot,
        candidates = TracePathMapBuilder.Plot(context.candidatePoints, context.candidateLines),
        formatter = snrFormatter,
    )
    val points = overlay.points
    val lines = overlay.lines
    val overlayResult = ui.result?.takeIf { it.success && context.resultMatchesPath }
    if (points.isNotEmpty()) {
        Box(modifier.fillMaxSize()) {
            TracePathInteractiveMap(
                ui = ui,
                points = points,
                lines = lines,
                hopCoordinates = context.hopCoordinates,
                hasPath = context.outboundPath.isNotEmpty(),
                canRunTrace = context.canRunTrace,
                isRadioReady = context.isRadioReady,
                bannerHopCount = overlayResult?.let { tracePathBannerHopCount(it.hops.size) },
                bannerDistanceMeters = overlayResult?.let { totalPathDistanceMeters(it.hops) },
                isOffline = isOffline,
                mapChrome = mapChrome,
                locationService = locationService,
                deviceLocation = deviceLocation,
                onPointTap = { id ->
                    applyTracePathMapTap(
                        TracePathMapTap(
                            id = id,
                            isRunning = ui.isRunning,
                            contacts = context.visibleContacts,
                            discovered = context.visibleDiscovered,
                            pathState = context.mapPathState,
                            onAppendContact = { contact ->
                                haptics.tap()
                                builder.appendHop(PickerNode.Contact(contact))
                            },
                            onAppendDiscovered = { node ->
                                haptics.tap()
                                builder.appendHop(PickerNode.Discovered(node))
                            },
                            onRemoveLast = {
                                haptics.tap()
                                builder.removeHop(context.outboundPath.lastIndex)
                            },
                            onRejected = { haptics.warning() },
                            onApplied = { ui.errorMessage = null },
                        ),
                    )
                },
                onFilterChange = { next ->
                    val sanitized = next.sanitized(MapFilterHost.TRACE_PATH)
                    ui.mapFilter = sanitized
                    val prefs = preferences
                    if (prefs != null) {
                        scope.launch {
                            prefs.putString(
                                PersistenceKeys.MAP_FILTER_TRACE_PATH,
                                sanitized.toStorageString(),
                            )
                        }
                    }
                },
                onRunTrace = onRun,
                onClear = onClear,
                onViewResults = onViewResults,
                modifier = Modifier.fillMaxSize(),
            )
        }
    } else {
        Column(
            modifier = modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        ) {
            Icon(
                painter = painterResource(TRACE_PATH_EMPTY_ICON),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
            )
            Text(
                text = stringResource(R.string.contacts_path_edit_empty_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.contacts_trace_list_empty_path),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun TracePathInteractiveMap(
    ui: TracePathUiState,
    points: List<MapPoint>,
    lines: List<MapLine>,
    hopCoordinates: List<LatLng>,
    hasPath: Boolean,
    canRunTrace: Boolean,
    isRadioReady: Boolean = true,
    onPointTap: (String) -> Unit,
    onRunTrace: () -> Unit,
    onClear: () -> Unit,
    onViewResults: () -> Unit,
    bannerHopCount: Int? = null,
    bannerDistanceMeters: Double? = null,
    isOffline: Boolean = LocalMapOffline.current,
    locationService: LocationService? = null,
    deviceLocation: () -> LatLng? = { null },
    onFilterChange: ((MapFilterState) -> Unit)? = null,
    mapChrome: MapDisplayChrome,
    modifier: Modifier = Modifier,
) {
    val isRunning = ui.isRunning
    val batchProgress = ui.batchProgress
    val batchEnabled = ui.batchEnabled
    val batchSize = ui.batchCount
    val showViewResults = ui.result?.success == true
    val filter = ui.mapFilter
    var cameraTarget by remember { mutableStateOf<MapCameraRegion?>(null) }
    var cameraTargetVersion by remember { mutableStateOf(0) }
    var showClearConfirm by remember { mutableStateOf(false) }
    val (styleDisabled, styleDisabledReason) = rememberNetworkOnlyStyleGate(isNetworkAvailable = !isOffline)
    val userFix = deviceLocation()
    val candidateFit = remember(points, hopCoordinates, userFix) {
        if (hopCoordinates.isNotEmpty()) null else traceCandidateFit(points, userFix)
    }
    var outlierNotice by remember(candidateFit) { mutableStateOf(MapOutlierNotice.fromFit(candidateFit)) }
    val initialCamera = remember(hopCoordinates, candidateFit) {
        hopCoordinates.takeIf { it.isNotEmpty() }?.boundingRegion() ?: candidateFit?.region
    }

    DisposableEffect(Unit) {
        onDispose { outlierNotice = null }
    }

    fun frameOnPath() {
        outlierNotice = null
        val fitted = traceCameraFit(hopCoordinates, points, deviceLocation()) ?: return
        cameraTarget = fitted
        cameraTargetVersion += 1
    }

    Box(modifier.fillMaxSize()) {
        MapLibreHost(
            points = points,
            lines = lines,
            style = mapChrome.style,
            initialCamera = initialCamera,
            cameraTarget = cameraTarget,
            cameraTargetVersion = cameraTargetVersion,
            isOffline = isOffline,
            colorSchemePreference = mapChrome.colorScheme,
            showLabels = mapChrome.showLabels,
            showsGrid = mapChrome.showGrid,
            clusteringEnabled = mapChrome.clusteringEnabled,
            northLocked = mapChrome.northLocked,
            showsUserLocation = true,
            showsScale = true,
            onCameraIdle = { outlierNotice = null },
            onPointClick = onPointTap,
            modifier = Modifier.fillMaxSize(),
        )

        if (bannerHopCount != null || outlierNotice != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(horizontal = FAB_INSET, vertical = BUTTON_GAP),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(BUTTON_GAP),
            ) {
                if (bannerHopCount != null) {
                    PathDistanceBanner(
                        hopCount = bannerHopCount,
                        totalPathDistanceMeters = bannerDistanceMeters,
                    )
                }
                MapOutlierExclusionPill(
                    notice = outlierNotice,
                    onShowAll = { fullRegion ->
                        outlierNotice = null
                        cameraTarget = fullRegion
                        cameraTargetVersion += 1
                    },
                    onDismiss = { outlierNotice = null },
                )
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(start = FAB_INSET, end = FAB_INSET, top = FAB_INSET, bottom = ACTION_ROW_CLEARANCE),
            verticalArrangement = Arrangement.spacedBy(BUTTON_GAP),
        ) {
            MapLocateButton(
                locationService = locationService,
                knownLocation = deviceLocation,
                onFrame = { region ->
                    outlierNotice = null
                    cameraTarget = region
                    cameraTargetVersion += 1
                },
                spanDeg = CENTER_ON_USER_SPAN_DEG,
            )
            if (onFilterChange != null) {
                MapFilterButton(
                    host = MapFilterHost.TRACE_PATH,
                    filter = filter,
                    onFilterChange = { next ->
                        outlierNotice = null
                        onFilterChange(next)
                    },
                )
            }
            if (hasPath) {
                SmallFloatingActionButton(
                    onClick = { frameOnPath() },
                    containerColor = FloatingActionButtonDefaults.containerColor,
                ) {
                    Icon(
                        painter = painterResource(AppIcons.LocationOn),
                        contentDescription = stringResource(R.string.contacts_trace_map_center_on_path),
                    )
                }
            }
            MapOptionsMenu(
                chrome = mapChrome,
                styleDisabled = styleDisabled,
                styleDisabledReason = styleDisabledReason,
            )
        }

        if (hasPath) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(start = FAB_INSET, end = FAB_INSET, bottom = FAB_INSET),
                verticalArrangement = Arrangement.spacedBy(BUTTON_GAP),
            ) {
                TraceRunButton(
                    isRunning = isRunning,
                    batchProgress = batchProgress,
                    enabled = canRunTrace,
                    isRadioReady = isRadioReady,
                    batchEnabled = batchEnabled,
                    batchSize = batchSize,
                    onClick = {
                        frameOnPath()
                        onRunTrace()
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(BUTTON_GAP),
                ) {
                    OutlinedButton(
                        onClick = { showClearConfirm = true },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.contacts_trace_map_clear))
                    }
                    if (showViewResults) {
                        FilledTonalButton(
                            onClick = onViewResults,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.contacts_trace_map_view_results))
                        }
                    }
                }
            }
        }
    }

    if (showClearConfirm) {
        ConfirmAlertDialog(
            title = stringResource(R.string.contacts_trace_clear_path),
            message = stringResource(R.string.contacts_trace_clear_path_message),
            confirmLabel = stringResource(R.string.contacts_trace_clear_path),
            dismissLabel = stringResource(R.string.contacts_common_cancel),
            onConfirm = {
                showClearConfirm = false
                onClear()
            },
            onDismiss = { showClearConfirm = false },
        )
    }
}

internal fun traceCandidateFit(points: List<MapPoint>, userLocation: LatLng? = null): MapCameraFit.Result? {
    val coords = points.map { it.coordinate }
    if (coords.isEmpty()) return null
    val anchor = userLocation?.let { MapCameraFit.AnchorMode.Soft(it, includeInRegion = false) }
        ?: MapCameraFit.AnchorMode.None
    return MapCameraFit.fit(coords, anchor = anchor)
}

internal fun traceCameraFit(
    hopCoordinates: List<LatLng>,
    points: List<MapPoint>,
    userLocation: LatLng? = null,
): MapCameraRegion? = hopCoordinates.takeIf { it.isNotEmpty() }?.boundingRegion()
    ?: traceCandidateFit(points, userLocation)?.region

private val FAB_INSET = 16.dp
private val ACTION_ROW_CLEARANCE = 120.dp
private val BUTTON_GAP = 8.dp

internal fun traceHopSignalSnr(
    hop: TraceHop,
    index: Int,
    batchResults: List<TraceResult>,
    isBatchInProgress: Boolean,
    batchEnabled: Boolean,
): Double = when {
    !batchEnabled && !isBatchInProgress -> hop.snr
    isBatchInProgress -> latestHopSnr(batchResults, index) ?: hop.snr
    batchResults.size >= MIN_RESULTS_FOR_HOP_STATS -> hopStats(batchResults, index)?.avg ?: hop.snr
    else -> hop.snr
}

@Composable
internal fun TraceResultSection(
    result: TraceResult?,
    batchResults: List<TraceResult>,
    isBatchInProgress: Boolean,
    onShowDistanceInfo: () -> Unit,
    batchProgress: Pair<Int, Int>? = null,
    wrapInCard: Boolean = true,
    matchingSaved: SavedTracePathDto? = null,
    onOpenSavedDetail: () -> Unit = {},
    batchEnabled: Boolean = false,
    batchCount: Int = MIN_BATCH_COUNT,
) {
    val current = result ?: return
    val body: @Composable () -> Unit = {
        Column {
            if (!current.success) {
                val error = current.errorMessage ?: stringResource(R.string.contacts_trace_failed)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = TRACE_RESULT_ERROR_VERTICAL_PADDING),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(TRACE_RESULT_ERROR_ICON_GAP),
                ) {
                    Icon(
                        painter = painterResource(TRACE_RESULT_ERROR_ICON),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(TRACE_RESULT_ERROR_ICON_SIZE),
                    )
                    Text(
                        text = error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else {
                current.hops.forEachIndexed { index, hop ->
                    val stats = if (batchEnabled) hopStats(batchResults, index) else null
                    TraceResultHopRow(
                        hop = hop,
                        index = index,
                        stats = stats,
                        batchResults = batchResults,
                        isBatchInProgress = isBatchInProgress,
                        batchEnabled = batchEnabled,
                    )
                }
                BatchSummarySection(
                    results = batchResults,
                    batchProgress = batchProgress,
                    isBatchInProgress = isBatchInProgress,
                    batchEnabled = batchEnabled,
                    batchCount = batchCount,
                )
                val batchOwnsRoundTrip = batchEnabled && successCount(batchResults) > 0
                if (!batchOwnsRoundTrip) {
                    val saved = matchingSaved
                    if (saved != null) {
                        ComparisonAndSparkline(
                            currentMs = current.durationMs,
                            saved = saved,
                            onOpenDetail = onOpenSavedDetail,
                        )
                    } else {
                        ListItem(
                            trailingContent = {
                                Text(durationMsLabel(current.durationMs), fontFamily = FontFamily.Monospace)
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(R.string.contacts_path_detail_round_trip),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                TotalDistanceRow(result = current, onShowInfo = onShowDistanceInfo)
            }
        }
    }
    if (wrapInCard) {
        PreferenceHubCard(
            title = stringResource(R.string.contacts_results_title),
        ) {
            body()
        }
    } else {
        body()
    }
}

@Composable
private fun TraceResultHopRow(
    hop: TraceHop,
    index: Int,
    stats: HopSnrStats?,
    batchResults: List<TraceResult>,
    isBatchInProgress: Boolean,
    batchEnabled: Boolean,
) {
    val myDevice = stringResource(R.string.contacts_results_hop_my_device)
    val name = hop.resolvedName ?: myDevice
    val snrCaption = hopSnrCaption(
        isStartNode = hop.isStartNode,
        hopSnr = hop.snr,
        stats = stats,
        snrTemplate = stringResource(R.string.contacts_results_hop_snr),
        avgTemplate = stringResource(R.string.contacts_results_hop_avg_snr),
    )
    val avgSpoken = stats?.let {
        formatTemplate(
            stringResource(R.string.contacts_results_hop_avg_snr_label),
            listOf(
                formatOneDecimalSigned(it.avg),
                formatOneDecimalSigned(it.min),
                formatOneDecimalSigned(it.max),
            ),
        )
    }
    val roleLabel = traceHopRoleLabel(hop)
    ListItem(
        supportingContent = {
            Column {
                Text(roleLabel)
                if (snrCaption != null) {
                    Text(
                        text = snrCaption,
                        modifier = avgSpoken?.let { spoken ->
                            Modifier.semantics { contentDescription = spoken }
                        } ?: Modifier,
                    )
                }
            }
        },
        trailingContent = if (!hop.isStartNode) {
            {
                val quality = snrQuality(
                    traceHopSignalSnr(hop, index, batchResults, isBatchInProgress, batchEnabled),
                )
                SignalBarMeter(
                    filledBars = quality.filledBarCount,
                    tint = quality.barTint(),
                )
            }
        } else {
            null
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) { TraceResultHopHeadline(hop, name) }
}

@Composable
private fun TotalDistanceRow(result: TraceResult, onShowInfo: () -> Unit) {
    val distance = remember(result) { totalPathDistanceMeters(result.hops) }
    val isFallback = remember(result) { isDistanceUsingDeviceLocationFallback(result.hops) }
    val showInfo = distance == null || isFallback
    ListItem(
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (distance != null) {
                    Text(text = rememberSnrBadgeFormatter().formatDistance(distance))
                } else {
                    Text(
                        text = stringResource(R.string.contacts_results_unavailable),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (showInfo) {
                    val infoLabel = if (distance == null) {
                        stringResource(R.string.contacts_results_distance_unavailable_label)
                    } else {
                        stringResource(R.string.contacts_results_partial_distance_label)
                    }
                    val infoHint = if (distance == null) {
                        stringResource(R.string.contacts_results_distance_info_hint)
                    } else {
                        stringResource(R.string.contacts_results_partial_distance_hint)
                    }
                    AppIconButton(
                        icon = AppIcons.Info,
                        contentDescription = infoLabel,
                        onClick = onShowInfo,
                        modifier = Modifier
                            .size(DISTANCE_INFO_BUTTON_SIZE.dp)
                            .semantics {
                                stateDescription = infoHint
                            },
                    )
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = stringResource(R.string.contacts_results_total_distance),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

internal fun formatSnr(snr: Double, unit: String): String = "${formatOneDecimalSigned(snr)} $unit"
internal const val MIN_RESULTS_FOR_HOP_STATS = 2
private const val DISTANCE_INFO_BUTTON_SIZE = 20

internal val TRACE_RESULT_ERROR_ICON get() = AppIcons.Warning
private val TRACE_RESULT_ERROR_ICON_SIZE = 18.dp
private val TRACE_RESULT_ERROR_ICON_GAP = 8.dp
private val TRACE_RESULT_ERROR_VERTICAL_PADDING = 4.dp

@Composable
internal fun BatchSummarySection(
    results: List<TraceResult>,
    batchProgress: Pair<Int, Int>?,
    isBatchInProgress: Boolean,
    batchEnabled: Boolean,
    batchCount: Int,
) {
    val progress = batchProgress?.takeIf { batchEnabled && isBatchInProgress }
    val countMatches = batchCount > 0 && results.size == batchCount
    val isCompleteBatch = batchEnabled && !isBatchInProgress && countMatches
    val showsRoundTrip = batchEnabled && successCount(results) > 0
    if (progress == null && !isCompleteBatch && !showsRoundTrip) return
    val avg = averageRtt(results)
    val min = minRtt(results)
    val max = maxRtt(results)
    PreferenceHubSegmentedGroup {
        if (progress != null) {
            row(key = "progress") {
                val (current, total) = progress
                val caption = formatTemplate(
                    stringResource(R.string.contacts_results_batch_progress),
                    listOf(current, total),
                )
                val spoken = formatTemplate(
                    stringResource(R.string.contacts_results_batch_progress_label),
                    listOf(current, total),
                )
                ListItem(
                    leadingContent = {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = spoken },
                ) {
                    Text(caption, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else if (isCompleteBatch) {
            row(key = "complete") {
                val okCount = successCount(results)
                val percent = batchSuccessPercent(okCount, results.size)
                val caption = formatTemplate(
                    stringResource(R.string.contacts_results_batch_success),
                    listOf(okCount, results.size, percent),
                )
                val spoken = formatTemplate(
                    stringResource(R.string.contacts_results_batch_complete_label),
                    listOf(okCount, results.size, percent),
                )
                ListItem(
                    leadingContent = {
                        Icon(
                            painter = painterResource(AppIcons.CheckCircle),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = spoken },
                ) {
                    Text(caption, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (avg != null && min != null && max != null) {
            row(key = "rtt") {
                val rttSpoken = formatTemplate(
                    stringResource(R.string.contacts_results_avg_rtt_label),
                    listOf(avg, min, max),
                )
                ListItem(
                    trailingContent = {
                        Column(horizontalAlignment = Alignment.End) {
                            Text(durationMsLabel(avg), fontFamily = FontFamily.Monospace)
                            Text(
                                "($min – $max)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = rttSpoken },
                ) {
                    Text(
                        text = stringResource(R.string.contacts_results_avg_round_trip),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ComparisonAndSparkline(currentMs: Int, saved: SavedTracePathDto, onOpenDetail: () -> Unit) {
    val previous = saved.previousSuccessfulRun
    PreferenceHubCard(
        title = stringResource(R.string.contacts_path_detail_round_trip),
    ) {
        if (previous != null) {
            val comparison = rttComparison(currentMs, previous.roundTripMs)
            ListItem(
                supportingContent = {
                    Text(
                        text = traceComparisonCaption(
                            template = stringResource(R.string.contacts_results_comparison),
                            roundTripMs = previous.roundTripMs,
                            dateLabel = chatDayLabel(previous.date, LocalTimestampFormatter.current).absolute,
                        ),
                    )
                },
                trailingContent = if (comparison.trend != RttTrend.UNCHANGED) {
                    {
                        val color = when (val tint = traceComparisonChangeTint(comparison.trend)) {
                            null -> MaterialTheme.colorScheme.onSurface
                            else -> tint.chromeRole().tint()
                        }
                        val a11y = if (comparison.trend == RttTrend.INCREASED) {
                            stringResource(R.string.contacts_results_comparison_increased)
                        } else {
                            stringResource(R.string.contacts_results_comparison_decreased)
                        }
                        val visible = traceComparisonChangeVisibleText(comparison.trend, comparison.percentChange)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.clearAndSetSemantics { contentDescription = "$visible, $a11y" },
                        ) {
                            Icon(
                                painter = painterResource(
                                    if (traceComparisonChangeIsIncrease(comparison.trend)) {
                                        AppIcons.KeyboardArrowUp
                                    } else {
                                        AppIcons.KeyboardArrowDown
                                    },
                                ),
                                contentDescription = null,
                                tint = color,
                                modifier = Modifier.size(TRACE_COMPARISON_TREND_ICON_SIZE),
                            )
                            Text(
                                text = visible,
                                color = color,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                } else {
                    null
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(durationMsLabel(currentMs), fontFamily = FontFamily.Monospace)
            }
        } else {
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(durationMsLabel(currentMs), fontFamily = FontFamily.Monospace)
            }
        }
        val rtts = saved.recentRTTs
        if (rtts.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubCardPadding, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MiniSparkline(values = rtts, modifier = Modifier.weight(1f).height(SPARKLINE_HEIGHT.dp))
                OutlinedButton(onClick = onOpenDetail) {
                    Text(
                        formatTemplate(
                            stringResource(R.string.contacts_results_view_runs),
                            listOf(saved.runCount),
                        ),
                    )
                }
            }
        }
    }
}

@Composable
internal fun MiniSparkline(values: List<Int>, modifier: Modifier = Modifier) {
    val strokeColor = MaterialTheme.colorScheme.primary
    val density = LocalDensity.current
    val strokePx = with(density) { SPARKLINE_STROKE_DP.toPx() }
    val strokeStyle = remember(strokePx) { Stroke(width = strokePx, cap = StrokeCap.Round) }
    val path = remember { Path() }
    val description = sparklineDescription(values)
    Canvas(modifier = modifier.semantics { contentDescription = description }) {
        val pts = sparklinePoints(values, size.width.toDouble(), size.height.toDouble())
        if (pts.size >= 2) {
            path.reset()
            path.moveTo(pts.first().x.toFloat(), pts.first().y.toFloat())
            for (i in 1 until pts.size) {
                path.lineTo(pts[i].x.toFloat(), pts[i].y.toFloat())
            }
            drawPath(
                path = path,
                color = strokeColor,
                style = strokeStyle,
            )
        } else if (pts.size == 1) {
            drawCircle(
                color = strokeColor,
                radius = strokePx,
                center = Offset(pts[0].x.toFloat(), pts[0].y.toFloat()),
            )
        }
    }
}

@Composable
internal fun SavedPathRunChart(runs: List<TracePathRunDto>, modifier: Modifier = Modifier) {
    val formatter = LocalTimestampFormatter.current
    val strokeColor = MaterialTheme.colorScheme.primary
    val axisColor = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = axisColor.copy(alpha = CHART_GRID_ALPHA)
    val density = LocalDensity.current
    val strokePx = with(density) { SPARKLINE_STROKE_DP.toPx() }
    val strokeStyle = remember(strokePx) { Stroke(width = strokePx, cap = StrokeCap.Round) }
    val pointRadiusPx = with(density) { SAVED_PATH_POINT_RADIUS_DP.toPx() }
    val path = remember { Path() }
    val dates = remember(runs) { runs.map { it.date } }
    val roundTrips = remember(runs) { runs.map { it.roundTripMs } }
    val description = sparklineDescription(roundTrips)
    val xFractions = remember(dates) { savedPathDetailXTickFractions(dates) }
    val xFractionsFloat = remember(xFractions) { xFractions.map { it.toFloat() } }
    val yValues = remember(roundTrips) { savedPathDetailRttTicks(roundTrips) }
    val xTicks = remember(dates, xFractions, formatter) {
        if (dates.isEmpty()) {
            emptyList()
        } else {
            xFractions.zip(metricChartXTickInstants(dates.min(), dates.max())) { fraction, instant ->
                ChartAxisTick(fraction = fraction.toFloat(), label = chatMonthDayLabel(instant, formatter))
            }
        }
    }
    val yMin = yValues.firstOrNull() ?: 0.0
    val yMax = yValues.lastOrNull() ?: yMin
    val yFractionsFloat = remember(yValues, yMin, yMax) {
        yValues.map { metricChartYFraction(it, yMin, yMax).toFloat() }
    }
    ChartAxisFrame(
        yLabelsTopToBottom = yValues.asReversed().map { formatValue(it) },
        xTicks = xTicks,
        plotHeight = DETAIL_PLOT_HEIGHT.dp,
        axisColor = axisColor,
        modifier = modifier,
    ) {
        Canvas(Modifier.fillMaxSize().semantics { contentDescription = description }) {
            drawChartGrid(
                xFractions = xFractionsFloat,
                yFractions = yFractionsFloat,
                color = gridColor,
            )
            val pts = savedPathDetailPoints(runs, size.width.toDouble(), size.height.toDouble())
            if (pts.size < 2) return@Canvas
            path.reset()
            path.moveTo(pts.first().x.toFloat(), pts.first().y.toFloat())
            for (index in 1 until pts.size) {
                path.lineTo(pts[index].x.toFloat(), pts[index].y.toFloat())
            }
            clipRect {
                drawPath(
                    path = path,
                    color = strokeColor,
                    style = strokeStyle,
                )
                pts.forEach { point ->
                    drawCircle(
                        color = strokeColor,
                        radius = pointRadiusPx,
                        center = Offset(point.x.toFloat(), point.y.toFloat()),
                    )
                }
            }
        }
    }
}

private const val SPARKLINE_HEIGHT = 20
private val SPARKLINE_STROKE_DP = 2.5.dp
private val SAVED_PATH_POINT_RADIUS_DP = 3.dp
private const val DETAIL_PLOT_HEIGHT = 150

internal fun traceComparisonCaption(template: String, roundTripMs: Int, dateLabel: String): String =
    formatTemplate(template, listOf(roundTripMs, dateLabel))

internal fun traceComparisonChangeVisibleText(trend: RttTrend, percentChange: Double): String {
    if (trend == RttTrend.UNCHANGED) return ""
    return "${kotlin.math.abs(percentChange).toInt()}%"
}

internal fun traceComparisonChangeIsIncrease(trend: RttTrend): Boolean = trend == RttTrend.INCREASED
private val TRACE_COMPARISON_TREND_ICON_SIZE = 16.dp

@Immutable
internal data class CompletedTracePath(
    val radioID: Uuid,
    val name: String,
    val hashSize: Int,
    val batchResults: List<TraceResult>,
    val result: TraceResult?,
    val isAutoReturn: Boolean = false,
)

internal fun canSaveTracePath(
    currentPathBytes: ByteArray,
    result: TraceResult?,
    batchResults: List<TraceResult>,
    batchEnabled: Boolean,
    savedPaths: List<SavedTracePathDto> = emptyList(),
    radioId: Uuid? = null,
    hashWidth: TraceHashWidth? = null,
): Boolean {
    val reference = if (batchEnabled) {
        batchResults.firstOrNull { it.success }
    } else {
        result?.takeIf { it.success }
    }
    if (currentPathBytes.isEmpty() || !currentPathBytes.contentEquals(reference?.tracedPathBytes)) return false
    val resolvedRadio = radioId ?: savedPaths.firstOrNull()?.radioID ?: return true
    val resolvedWidth = hashWidth ?: reference?.hashSize?.let(TraceHashWidth::fromByteCount) ?: TraceHashWidth.ONE_BYTE
    return findMatchingSavedPath(savedPaths, resolvedRadio, currentPathBytes, resolvedWidth) == null
}

internal suspend fun recordRunsOnMatchingSavedPath(
    store: SavedTracePathStore,
    savedPaths: List<SavedTracePathDto>,
    radioId: Uuid,
    pathBytes: ByteArray,
    hashWidth: TraceHashWidth,
    outcomes: List<TraceResult>,
): Boolean {
    val match = findMatchingSavedPath(savedPaths, radioId, pathBytes, hashWidth) ?: return false
    return runExceptionFallback({ false }) {
        outcomes.forEachIndexed { index, outcome ->
            store.appendTracePathRun(match.id, outcome.toRunDto(secondsOffset = index))
        }
        outcomes.isNotEmpty()
    }
}

internal suspend fun loadSavedTracePath(store: SavedTracePathStore, id: Uuid): SavedTracePathDto? =
    runSavedTraceStore(null) { store.fetchSavedTracePath(id) }

internal suspend fun <T> runSavedTraceStore(fallback: T, read: suspend () -> T): T =
    runExceptionFallback({ fallback }, read)

internal suspend fun persistCompletedTracePath(
    store: SavedTracePathStore,
    path: CompletedTracePath,
    isCurrentOwner: () -> Boolean = { true },
): Boolean {
    currentCoroutineContext().ensureActive()
    if (!isCurrentOwner()) return false
    return if (path.batchResults.isNotEmpty()) {
        persistCompletedTraceBatch(store, path, isCurrentOwner)
    } else {
        persistCompletedTraceSingle(store, path)
    }
}

private suspend fun persistCompletedTraceBatch(
    store: SavedTracePathStore,
    path: CompletedTracePath,
    isCurrentOwner: () -> Boolean,
): Boolean {
    val firstSuccess = path.batchResults.firstOrNull { it.success } ?: return false
    val hashWidth = TraceHashWidth.fromByteCount(path.hashSize) ?: return false
    val saved = store.createSavedTracePath(
        radioID = path.radioID,
        name = path.name,
        pathBytes = firstSuccess.tracedPathBytes,
        hashWidth = hashWidth,
        isAutoReturn = path.isAutoReturn,
        initialRun = firstSuccess.toRunDto(),
    )
    path.batchResults.forEachIndexed { index, outcome ->
        currentCoroutineContext().ensureActive()
        check(isCurrentOwner())
        if (outcome !== firstSuccess) store.appendTracePathRun(saved.id, outcome.toRunDto(secondsOffset = index))
    }
    return true
}

private suspend fun persistCompletedTraceSingle(store: SavedTracePathStore, path: CompletedTracePath): Boolean {
    val single = path.result?.takeIf { it.success } ?: return false
    val hashWidth = TraceHashWidth.fromByteCount(path.hashSize) ?: return false
    store.createSavedTracePath(
        radioID = path.radioID,
        name = path.name,
        pathBytes = single.tracedPathBytes,
        hashWidth = hashWidth,
        isAutoReturn = path.isAutoReturn,
        initialRun = single.toRunDto(),
    )
    return true
}

@OptIn(kotlin.time.ExperimentalTime::class)
internal fun TraceResult.toRunDto(
    secondsOffset: Int = 0,
    nowEpochMillis: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
): TracePathRunDto = TracePathRunDto(
    id = Uuid.random(),
    date = nowEpochMillis().toDouble() / MILLIS_PER_SECOND + secondsOffset,
    success = success,
    roundTripMs = durationMs,
    // hopsSNR retains intermediate-hop arity for cross-platform .mc1backup compatibility; endSnr holds final_snr.
    hopsSNR = hops.mapNotNull { hop -> hop.snr.takeUnless { hop.isStartNode || hop.isEndNode } },
    endSnr = endNodeSnr,
)

internal val TraceResult.endNodeSnr: Double?
    get() = hops.lastOrNull { it.isEndNode }?.snr

private const val MILLIS_PER_SECOND = 1000.0
private const val MIN_REPEATERS_FOR_DISTANCE = 2

@Composable
internal fun DistanceInfoDialog(result: TraceResult, isFallback: Boolean, onDismiss: () -> Unit) {
    val intermediateCount = result.hops.count { !it.isStartNode && !it.isEndNode }
    val missing = remember(result) { repeatersWithoutLocation(result.hops) }
    val title = if (isFallback) {
        stringResource(R.string.contacts_results_distance_info_title_partial)
    } else {
        stringResource(R.string.contacts_results_distance_info_title)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(PreferenceHubSectionGap),
            ) {
                when {
                    isFallback -> {
                        Text(
                            text = stringResource(R.string.contacts_results_partial_distance_header),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(stringResource(R.string.contacts_results_partial_distance_explanation))
                        Text(
                            text = stringResource(R.string.contacts_results_full_path_header),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(stringResource(R.string.contacts_results_full_path_tip))
                    }

                    intermediateCount < MIN_REPEATERS_FOR_DISTANCE -> {
                        Text(stringResource(R.string.contacts_results_needs_repeaters))
                    }

                    missing.isEmpty() -> {
                        Text(stringResource(R.string.contacts_results_distance_error))
                    }

                    else -> {
                        Text(stringResource(R.string.contacts_results_missing_locations))
                        Text(
                            text = stringResource(R.string.contacts_results_repeaters_without_locations),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(PreferenceHubBulletRowGap)) {
                            missing.forEach { PreferenceHubBulletRow(it) }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.localizable_common_ok))
            }
        },
    )
}

internal fun traceRunFailureMessage(
    outcomes: List<TraceResult>,
    allFailedTemplate: String,
    failedLabel: String,
): String? {
    if (outcomes.any { it.success }) return null
    return if (outcomes.size > 1) {
        formatTemplate(allFailedTemplate, listOf(outcomes.size))
    } else {
        outcomes.lastOrNull()?.errorMessage ?: failedLabel
    }
}

internal fun traceListShowsInlineResult(
    showingSheet: Boolean,
    resultSucceeded: Boolean,
    resultMatchesPath: Boolean,
): Boolean = !(showingSheet && resultSucceeded && resultMatchesPath)

internal suspend fun reloadTracePathScreenSaved(
    store: SavedTracePathStore?,
    radio: Uuid?,
    onLoaded: (List<SavedTracePathDto>) -> Unit,
    onFailed: () -> Unit,
) {
    currentCoroutineContext().ensureActive()
    if (store == null || radio == null) {
        onLoaded(emptyList())
        return
    }
    try {
        val paths = store.fetchSavedTracePaths(radio)
        currentCoroutineContext().ensureActive()
        onLoaded(paths)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        onLoaded(emptyList())
        onFailed()
    }
}

internal fun persistTracePathViewMode(scope: CoroutineScope, preferences: PreferencesStore?, enabled: Boolean) {
    scope.launch {
        preferences?.putString(
            PersistenceKeys.TRACE_PATH_VIEW_MODE,
            if (enabled) {
                PersistenceKeys.TRACE_PATH_VIEW_MODE_MAP
            } else {
                PersistenceKeys.TRACE_PATH_VIEW_MODE_LIST
            },
        )
    }
}
