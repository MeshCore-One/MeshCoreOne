package one.meshcore.tools.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.backup.SavedTracePathDto
import one.meshcore.contact.ContactService
import one.meshcore.contact.hasLocation
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapFilterHost
import one.meshcore.map.MapFilterState
import one.meshcore.map.MapLine
import one.meshcore.map.MapPoint
import one.meshcore.map.ui.LocalMapOffline
import one.meshcore.map.ui.rememberMapDisplayChrome
import one.meshcore.map.ui.rememberSnrBadgeFormatter
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.pathedit.DiscoveredNode
import one.meshcore.pathedit.PathHop
import one.meshcore.pathedit.RecentHopsStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.settings.RadioDeviceSnapshot
import one.meshcore.settings.ui.SettingsToggleRow
import one.meshcore.settings.ui.gatedContentColor
import one.meshcore.tools.TracePathViewModel
import one.meshcore.tools.TracePathWorkspace
import one.meshcore.tools.attach
import one.meshcore.tools.cancelRun
import one.meshcore.tools.clearPath
import one.meshcore.tools.consumeStoredResult
import one.meshcore.tools.detach
import one.meshcore.tools.load
import one.meshcore.tools.run
import one.meshcore.tools.setAutoReturn
import one.meshcore.tools.setBatchCount
import one.meshcore.tools.setBatchEnabled
import one.meshcore.tools.setError
import one.meshcore.tools.setMapFilter
import one.meshcore.tools.setMapMode
import one.meshcore.trace.RepeaterPathInfo
import one.meshcore.trace.RepeaterTapOutcome
import one.meshcore.trace.SavedTracePathStore
import one.meshcore.trace.TraceHashWidth
import one.meshcore.trace.TracePathCandidateMapBuilder
import one.meshcore.trace.TracePathHopSelection
import one.meshcore.trace.TracePathMapBuilder
import one.meshcore.trace.TracePathMapPinFilter
import one.meshcore.trace.effectiveTraceMode
import one.meshcore.trace.findMatchingSavedPath
import one.meshcore.trace.generateTracePathName
import one.meshcore.trace.traceHashSize
import one.meshcore.ui.AppHaptics
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.ConnectedToggleGroup
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.LocalShellOverlayNavigator
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubSegmentedRadioRow
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.radioConnectionHint
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.rememberMinuteTickSeconds
import one.meshcore.ui.tint
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalMaterial3Api::class, ExperimentalTime::class, ExperimentalFoundationApi::class)
@Composable
fun TracePathScreen(
    runTrace: TracePathRunner?,
    isRadioReady: Boolean,
    workspace: TracePathWorkspace,
    deviceLocation: () -> LatLng?,
    modifier: Modifier = Modifier,
    savedPathStore: SavedTracePathStore? = null,
    radioId: () -> Uuid? = { null },
    contactService: () -> ContactService? = { null },
    radioSnapshot: () -> RadioDeviceSnapshot? = { null },
    devicePathHashMode: suspend () -> Int? = { null },
    discoveredNodes: suspend (Uuid) -> List<DiscoveredNode> = { emptyList() },
    recentHopsStore: RecentHopsStore? = null,
    preferences: PreferencesStore? = null,
    mapDisplayPreferences: one.meshcore.map.MapDisplayPreferencesStore? = null,
    isOffline: Boolean = LocalMapOffline.current,
    locationService: LocationService? = null,
    onBack: () -> Unit = {},
) {
    @Suppress("UNUSED_EXPRESSION")
    devicePathHashMode
    @Suppress("UNUSED_EXPRESSION")
    discoveredNodes
    @Suppress("UNUSED_EXPRESSION")
    recentHopsStore

    val scope = rememberCoroutineScope()
    val overlayNavigator = LocalShellOverlayNavigator.current
    val mapChrome = rememberMapDisplayChrome(mapDisplayPreferences, preferences)
    val haptics = rememberAppHaptics()
    val nowSeconds by rememberMinuteTickSeconds()
    val emptyPathHint = stringResource(R.string.contacts_trace_list_empty_path)
    val failedLabel = stringResource(R.string.contacts_trace_failed)
    val allFailedTemplate = stringResource(R.string.contacts_trace_error_all_failed)
    val loadFailedMessage = stringResource(R.string.tools_saved_paths_load_failed)
    val pathNamePrefixTemplate = stringResource(R.string.contacts_path_name_prefix)
    val pathNameTwoTemplate = stringResource(R.string.contacts_path_name_two_endpoints)
    val pathNameMultiTemplate = stringResource(R.string.contacts_path_name_multiple_endpoints)
    val currentRadioId = radioId()
    val currentContactService = contactService()
    val messages = TracePathWorkspace.Messages(emptyPathHint, failedLabel, allFailedTemplate, loadFailedMessage)
    val model = workspace.bind(messages)
    val modelState = model.state.collectAsStateWithLifecycle()
    val ui = remember(model, modelState.value.ownerGeneration) { TracePathUiState(model, modelState) }
    val builder = model.builder
    val builderState by builder.state.collectAsStateWithLifecycle()
    val resetPath = { model.clearPath() }
    LaunchedEffect(preferences) {
        ui.mapMode = preferences?.getString(PersistenceKeys.TRACE_PATH_VIEW_MODE) ==
            PersistenceKeys.TRACE_PATH_VIEW_MODE_MAP
        val raw = preferences?.getString(PersistenceKeys.MAP_FILTER_TRACE_PATH)
        ui.mapFilter = MapFilterState.fromRaw(raw, MapFilterHost.TRACE_PATH)
    }
    DisposableEffect(model, ui) {
        val token = model.attach()
        onDispose { model.detach(token, ui.showingListResults) }
    }
    LaunchedEffect(model, ui, modelState.value.successId, modelState.value.isRunning, ui.mapMode) {
        if (model.consumeStoredResult()) ui.showingListResults = true
    }
    val hashOverride by builder.traceHashMode.collectAsStateWithLifecycle()
    val effectiveMode = effectiveTraceMode(hashOverride, ui.deviceHashMode)
    val hashSize = traceHashSize(effectiveMode)
    val traceHashWidth = TraceHashWidth.fromByteCount(hashSize) ?: TraceHashWidth.ONE_BYTE
    val outboundPath = builderState.editablePath
    val currentPathBytes = remember(outboundPath, ui.autoReturn) { builder.fullPathBytes(ui.autoReturn) }
    val snrFormatter = rememberSnrBadgeFormatter()
    val mapPlot = remember(ui.result, snrFormatter) {
        ui.result?.let { TracePathMapBuilder.buildFromResult(it, formatter = snrFormatter) }
    }
    val matchingSaved = remember(ui.result, ui.savedPaths, currentRadioId, traceHashWidth) {
        val radio = currentRadioId ?: return@remember null
        val success = ui.result?.takeIf { it.success } ?: return@remember null
        findMatchingSavedPath(ui.savedPaths, radio, success.tracedPathBytes, traceHashWidth)
    }
    LaunchedEffect(model, currentRadioId, currentContactService) { model.load() }
    LaunchedEffect(ui.errorMessage) {
        if (ui.errorMessage != null) haptics.failure()
    }

    val locatedMapCandidates = remember(builderState.availableNodes) {
        builderState.availableNodes.filter { it.hasLocation }
    }
    val discoveredRepeaters = builderState.discoveredRepeaters
    val pathMemberIds = remember(outboundPath, locatedMapCandidates, discoveredRepeaters) {
        TracePathMapPinFilter.pathMemberIds(outboundPath, locatedMapCandidates, discoveredRepeaters)
    }
    val visibleContacts = remember(locatedMapCandidates, pathMemberIds, ui.mapFilter) {
        TracePathMapPinFilter.visibleContacts(locatedMapCandidates, pathMemberIds, ui.mapFilter)
    }
    val visibleDiscovered = remember(
        discoveredRepeaters,
        builderState.availableNodes,
        pathMemberIds,
        ui.mapFilter,
    ) {
        val contactKeys = builderState.availableNodes.map { it.publicKey.toUppercaseHex() }.toSet()
        TracePathMapPinFilter.visibleDiscovered(
            discovered = discoveredRepeaters,
            contactKeys = contactKeys,
            pathMemberIds = pathMemberIds,
            filter = ui.mapFilter,
        )
    }
    val mapPathState = remember(outboundPath, locatedMapCandidates, discoveredRepeaters) {
        TracePathHopSelection.pathState(outboundPath, locatedMapCandidates, discoveredRepeaters)
    }
    val candidatePoints = remember(visibleContacts, visibleDiscovered, mapPathState) {
        TracePathCandidateMapBuilder.points(visibleContacts, mapPathState, showLabels = true) +
            TracePathCandidateMapBuilder.discoveredPoints(visibleDiscovered, mapPathState, showLabels = true)
    }
    val startLocation = deviceLocation()
    val indexedHopCoordinates = remember(outboundPath, locatedMapCandidates, discoveredRepeaters, startLocation) {
        TracePathCandidateMapBuilder.indexedHopCoordinates(
            outboundPath,
            locatedMapCandidates,
            discoveredRepeaters,
            start = startLocation,
        )
    }
    val hopCoordinates = remember(indexedHopCoordinates) { indexedHopCoordinates.map { it.coordinate } }
    val candidateLines = remember(indexedHopCoordinates) {
        TracePathCandidateMapBuilder.indexedLines(indexedHopCoordinates)
    }
    val canRunTrace = isRadioReady && !ui.isRunning && runTrace != null && outboundPath.isNotEmpty()
    val resultMatchesPath = remember(ui.result, currentPathBytes) {
        ui.result?.tracedPathBytes?.contentEquals(currentPathBytes) == true
    }
    val canSave = remember(
        currentPathBytes,
        ui.result,
        ui.batchResults,
        ui.batchEnabled,
        ui.savedPaths,
        currentRadioId,
        traceHashWidth,
    ) {
        canSaveTracePath(
            currentPathBytes = currentPathBytes,
            result = ui.result,
            batchResults = ui.batchResults,
            batchEnabled = ui.batchEnabled,
            savedPaths = ui.savedPaths,
            radioId = currentRadioId,
            hashWidth = traceHashWidth,
        )
    }
    val paneContext = TracePathPaneContext(
        outboundPath = outboundPath,
        hashSize = hashSize,
        isRadioReady = isRadioReady,
        canRunTrace = canRunTrace,
        canSave = canSave,
        resultMatchesPath = resultMatchesPath,
        matchingSaved = matchingSaved,
        mapPlot = mapPlot,
        candidatePoints = candidatePoints,
        candidateLines = candidateLines,
        hopCoordinates = hopCoordinates,
        visibleContacts = visibleContacts,
        visibleDiscovered = visibleDiscovered,
        mapPathState = mapPathState,
        supportsHashOverride = radioSnapshot()?.supportsTraceHashSizeOverride == true,
        nowSeconds = nowSeconds,
        savedPathStore = savedPathStore,
        hasRadio = currentRadioId != null,
    )
    val performRun: () -> Unit = { model.run() }
    val cancelRun: () -> Unit = { model.cancelRun() }
    val scrollState = rememberScrollState()
    val runTraceRequester = remember { BringIntoViewRequester() }

    TracePathChrome(
        modifier = modifier,
        onBack = onBack,
        savedPathStore = savedPathStore,
        radioId = radioId,
        mapMode = ui.mapMode,
        onMapMode = { enabled ->
            ui.mapMode = enabled
            persistTracePathViewMode(scope, preferences, enabled)
        },
        onShowSavedPaths = {
            if (overlayNavigator != null) {
                overlayNavigator.push(ShellOverlayRoute.SavedPathsList)
            } else {
                ui.showingSavedPaths = true
            }
        },
        showJumpToPath = ui.showJumpToPath,
        onJumpToPath = {
            ui.showJumpToPath = false
            scope.launch { runTraceRequester.bringIntoView() }
        },
        haptics = haptics,
        list = {
            TracePathListPane(
                ui = ui,
                context = paneContext,
                scrollState = scrollState,
                runTraceRequester = runTraceRequester,
                builder = builder,
                emptyPathHint = emptyPathHint,
                onRun = performRun,
                onCancel = cancelRun,
                onSave = {
                    ui.saveNameDraft = generateTracePathName(
                        resolvedNames = outboundPath.mapNotNull { it.resolvedName },
                        fallbackHex = builder.outboundPathString,
                        prefix = { formatTemplate(pathNamePrefixTemplate, listOf(it)) },
                        twoEndpoints = { a, b -> formatTemplate(pathNameTwoTemplate, listOf(a, b)) },
                        multipleEndpoints = { a, b ->
                            formatTemplate(pathNameMultiTemplate, listOf(a, b))
                        },
                    )
                },
            )
        },
        map = {
            TracePathMapPane(
                ui = ui,
                context = paneContext,
                snrFormatter = snrFormatter,
                isOffline = isOffline,
                mapChrome = mapChrome,
                locationService = locationService,
                deviceLocation = deviceLocation,
                builder = builder,
                haptics = haptics,
                preferences = preferences,
                scope = scope,
                onRun = performRun,
                onClear = resetPath,
                onViewResults = {
                    ui.mapMode = false
                    persistTracePathViewMode(scope, preferences, enabled = false)
                },
            )
        },
    )
    TracePathCovers(
        ui = ui,
        context = paneContext,
        builder = builder,
        scope = scope,
        haptics = haptics,
        resetPath = resetPath,
    )
}

internal const val JUMP_FAB_EDGE = 16

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TracePathChrome(
    modifier: Modifier,
    onBack: () -> Unit,
    savedPathStore: SavedTracePathStore?,
    radioId: () -> Uuid?,
    mapMode: Boolean,
    onMapMode: (Boolean) -> Unit,
    onShowSavedPaths: () -> Unit,
    showJumpToPath: Boolean,
    onJumpToPath: () -> Unit,
    haptics: AppHaptics,
    list: @Composable () -> Unit,
    map: @Composable () -> Unit,
) {
    Scaffold(
        modifier = modifier,
        topBar = {
            AppNestedTopBar(
                title = stringResource(R.string.contacts_trace_title),
                onBack = onBack,
                actions = {
                    if (savedPathStore != null && radioId() != null) {
                        val savedLabel = stringResource(R.string.contacts_trace_saved)
                        AppIconButton(
                            icon = AppIcons.Bookmark,
                            contentDescription = savedLabel,
                            onClick = onShowSavedPaths,
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(Modifier.fillMaxSize().padding(innerPadding)) {
            ConnectedToggleGroup(
                items = listOf(false, true),
                selected = mapMode,
                onSelect = onMapMode,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                label = { isMap ->
                    stringResource(
                        if (isMap) R.string.contacts_trace_mode_map else R.string.contacts_trace_mode_list,
                    )
                },
            )
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (!mapMode) {
                    list()
                } else {
                    map()
                }
                if (!mapMode && showJumpToPath) {
                    JumpToPathButton(
                        onClick = {
                            haptics.selection()
                            onJumpToPath()
                        },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = JUMP_FAB_EDGE.dp, bottom = JUMP_FAB_EDGE.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun TracePathSaveNameDialog(
    name: String,
    onNameChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.contacts_trace_map_save_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.contacts_trace_map_save_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                AppOutlinedTextField(
                    value = name,
                    onValueChange = onNameChange,
                    singleLine = true,
                    label = { Text(stringResource(R.string.contacts_trace_map_path_name)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                onClick = onConfirm,
                enabled = name.isNotBlank(),
            ) {
                Text(stringResource(R.string.contacts_common_save))
            }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.localizable_common_cancel))
            }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TraceHashSizeRow(hashSize: Int, enabled: Boolean, onSelect: (Int) -> Unit) {
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.contacts_trace_list_hash_size),
        contentModifier = Modifier.selectableGroup(),
    ) {
        TraceHashWidth.entries.forEach { width ->
            val size = width.byteCount
            item { shapes ->
                PreferenceHubSegmentedRadioRow(
                    label = hashSizeLabel(size),
                    selected = hashSize == size,
                    shapes = shapes,
                    enabled = enabled,
                    onSelect = { if (hashSize != size) onSelect(size) },
                )
            }
        }
    }
    if (traceHashSizeFooterVisible(hashSize)) {
        PreferenceHubFooter(
            text = stringResource(R.string.contacts_trace_list_hash_size_footer),
        )
    }
}

internal fun traceHashSizeFooterVisible(hashSize: Int): Boolean = hashSize > HASH_SIZE_ONE

@Composable
private fun hashSizeLabel(size: Int): String = when (TraceHashWidth.fromByteCount(size)) {
    TraceHashWidth.ONE_BYTE -> stringResource(R.string.contacts_trace_list_hash_size_one_byte)
    TraceHashWidth.TWO_BYTE -> stringResource(R.string.contacts_trace_list_hash_size_two_bytes)
    TraceHashWidth.FOUR_BYTE -> stringResource(R.string.contacts_trace_list_hash_size_four_bytes)
    TraceHashWidth.EIGHT_BYTE -> stringResource(R.string.contacts_trace_list_hash_size_eight_bytes)
    null -> "$size B"
}

@Composable
internal fun TraceAutoReturnRow(autoReturn: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    SettingsToggleRow(
        label = stringResource(R.string.contacts_trace_list_auto_return),
        supporting = stringResource(R.string.contacts_trace_list_auto_return_description),
        checked = autoReturn,
        enabled = enabled,
        onCheckedChange = onChange,
    )
}

@Composable
internal fun TraceBatchRow(
    enabled: Boolean,
    batchEnabled: Boolean,
    batchCount: Int,
    onBatchEnabledChange: (Boolean) -> Unit,
    onBatchCountChange: (Int) -> Unit,
) {
    SettingsToggleRow(
        label = stringResource(R.string.contacts_trace_list_batch_trace),
        supporting = stringResource(R.string.contacts_trace_list_batch_trace_description),
        checked = batchEnabled,
        enabled = enabled,
        onCheckedChange = onBatchEnabledChange,
    )
    if (batchEnabled) {
        Column(
            Modifier.padding(PreferenceHubCardPadding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.contacts_trace_list_traces),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ConnectedToggleGroup(
                items = TRACE_BATCH_SIZE_OPTIONS,
                selected = batchCount,
                onSelect = onBatchCountChange,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
                label = { traceBatchSizeChipLabel(it) },
            )
        }
    }
}

@Composable
internal fun TraceRunButton(
    isRunning: Boolean,
    batchProgress: Pair<Int, Int>?,
    enabled: Boolean,
    onClick: () -> Unit,
    isRadioReady: Boolean = true,
    batchEnabled: Boolean = false,
    batchSize: Int = 0,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    val spoken = traceRunButtonAccessibility(isRunning, batchEnabled, batchSize, batchProgress)
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .radioConnectionHint(isRadioReady)
            .semantics { contentDescription = spoken },
    ) {
        if (isRunning) {
            FilledButtonProgress()
            val label = batchProgress?.takeIf { batchEnabled }?.let { (current, total) ->
                formatTemplate(
                    stringResource(R.string.contacts_trace_list_running_batch),
                    listOf(current, total),
                )
            } ?: stringResource(R.string.contacts_trace_list_running_trace)
            Text(label)
        } else {
            Text(stringResource(R.string.contacts_trace_list_run_trace))
        }
    }
}

@Composable
private fun traceRunButtonAccessibility(
    isRunning: Boolean,
    batchEnabled: Boolean,
    batchSize: Int,
    batchProgress: Pair<Int, Int>?,
): String {
    val label: String
    val hint: String
    if (isRunning) {
        label = batchProgress?.takeIf { batchEnabled }?.let { (current, total) ->
            formatTemplate(
                stringResource(R.string.contacts_trace_list_running_batch_label),
                listOf(current, total),
            )
        } ?: stringResource(R.string.contacts_trace_list_running_label)
        hint = stringResource(R.string.contacts_trace_list_running_hint)
    } else {
        label = stringResource(R.string.contacts_trace_list_run_trace_label)
        hint = if (batchEnabled) {
            formatTemplate(stringResource(R.string.contacts_trace_list_batch_hint), listOf(batchSize))
        } else {
            stringResource(R.string.contacts_trace_list_single_hint)
        }
    }
    return "$label. $hint"
}

private const val HASH_SIZE_ONE = 1
internal const val MIN_BATCH_COUNT = 3
internal const val MAX_BATCH_COUNT = 5

internal val TRACE_BATCH_SIZE_OPTIONS = listOf(3, 5)

internal fun traceBatchSizeChipLabel(size: Int): String = "$size×"

internal const val INTER_TRACE_BUFFER_MS = 500L

@Composable
internal fun TraceHopListSection(
    hops: List<PathHop>,
    enabled: Boolean,
    emptyPathHint: String,
    onMoveUp: (Int) -> Unit,
    onMoveDown: (Int) -> Unit,
    onRemove: (Int) -> Unit,
) {
    val sectionTitle = stringResource(R.string.contacts_trace_list_round_trip_path)
    if (hops.isEmpty()) {
        PreferenceHubCard(title = sectionTitle) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(PreferenceHubCardPadding),
                horizontalAlignment = Alignment.CenterHorizontally,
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
                    text = emptyPathHint,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    } else {
        PreferenceHubSegmentedGroup(title = sectionTitle) {
            hops.forEachIndexed { index, hop ->
                row(key = "${hop.hashHex}_$index") {
                    TraceHopRow(
                        hop = hop,
                        index = index,
                        total = hops.size,
                        enabled = enabled,
                        onMoveUp = { onMoveUp(index) },
                        onMoveDown = { onMoveDown(index) },
                        onRemove = { onRemove(index) },
                    )
                }
            }
        }
    }
}

@Composable
private fun TraceHopRow(
    hop: PathHop,
    index: Int,
    total: Int,
    enabled: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
) {
    val spokenHop = formatTemplate(
        stringResource(R.string.contacts_trace_list_hop_label),
        listOf(index + 1, hop.resolvedName ?: hop.hashHex),
    )
    ListItem(
        leadingContent = {
            Text("${index + 1}.", modifier = Modifier.clearAndSetSemantics { })
        },
        trailingContent = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppIconButton(
                    icon = AppIcons.KeyboardArrowUp,
                    contentDescription = stringResource(R.string.android_path_edit_move_hop_up),
                    onClick = onMoveUp,
                    enabled = enabled && index > 0,
                    tint = gatedContentColor(enabled && index > 0, LocalContentColor.current),
                )
                AppIconButton(
                    icon = AppIcons.KeyboardArrowDown,
                    contentDescription = stringResource(R.string.android_path_edit_move_hop_down),
                    onClick = onMoveDown,
                    enabled = enabled && index < total - 1,
                    tint = gatedContentColor(enabled && index < total - 1, LocalContentColor.current),
                )
                AppIconButton(
                    icon = AppIcons.Close,
                    contentDescription = stringResource(R.string.android_path_edit_remove_hop),
                    onClick = onRemove,
                    enabled = enabled,
                    tint = gatedContentColor(enabled, LocalContentColor.current),
                )
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.semantics(mergeDescendants = true) {
                contentDescription = spokenHop
            },
        ) {
            val name = hop.resolvedName
            if (name != null) {
                Text(name)
                Text(
                    hop.hashHex,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(hop.hashHex, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

internal val TRACE_PATH_EMPTY_ICON get() = AppIcons.Route

internal data class TracePathDeleteRequest(
    val store: SavedTracePathStore,
    val pathId: Uuid,
    val radioId: () -> Uuid?,
    val loadFailedMessage: String,
    val deleteFailedMessage: String,
    val onSavedPaths: (List<SavedTracePathDto>) -> Unit,
    val onError: (String) -> Unit,
    val onDetailPath: (SavedTracePathDto?) -> Unit,
    val isCurrentOwner: () -> Boolean = { true },
)

internal suspend fun confirmSavedTracePathDelete(request: TracePathDeleteRequest) {
    try {
        currentCoroutineContext().ensureActive()
        if (!request.isCurrentOwner()) return
        request.store.deleteSavedTracePath(request.pathId)
        currentCoroutineContext().ensureActive()
        if (!request.isCurrentOwner()) return
        reloadTracePathScreenSaved(
            store = request.store,
            radio = request.radioId(),
            onLoaded = request.onSavedPaths,
            onFailed = {
                request.onSavedPaths(emptyList())
                if (request.isCurrentOwner()) request.onError(request.loadFailedMessage)
            },
        )
        if (request.isCurrentOwner()) request.onDetailPath(null)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        if (request.isCurrentOwner()) request.onError(request.deleteFailedMessage)
    }
}

internal fun isLaidOutInWindow(bounds: Rect, windowWidth: Float, windowHeight: Float): Boolean {
    if (bounds.width <= 0f || bounds.height <= 0f) return false
    return bounds.overlaps(Rect(left = 0f, top = 0f, right = windowWidth, bottom = windowHeight))
}

@Composable
internal fun JumpToPathButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(R.string.contacts_trace_jump_label)
    val hint = stringResource(R.string.contacts_trace_jump_hint)
    ExtendedFloatingActionButton(
        onClick = onClick,
        icon = { Icon(painter = painterResource(AppIcons.KeyboardArrowDown), contentDescription = null) },
        text = { Text(stringResource(R.string.contacts_trace_run_below)) },
        modifier = modifier.semantics { contentDescription = "$label. $hint" },
    )
}

@Immutable
internal data class TracePathMapTap(
    val id: String,
    val isRunning: Boolean,
    val contacts: List<ContactDto>,
    val discovered: List<DiscoveredNode>,
    val pathState: Map<Uuid, RepeaterPathInfo>,
    val onAppendContact: (ContactDto) -> Unit,
    val onAppendDiscovered: (DiscoveredNode) -> Unit,
    val onRemoveLast: () -> Unit,
    val onRejected: () -> Unit,
    val onApplied: () -> Unit,
)

internal fun applyTracePathMapTap(tap: TracePathMapTap) {
    if (tap.isRunning) return
    val contact = tap.contacts.firstOrNull { it.id.value == tap.id }
    val discovered = tap.discovered.firstOrNull { it.id.value == tap.id }
    val tapId = contact?.id ?: discovered?.id ?: return
    val outcome = TracePathHopSelection.handleTap(tapId, tap.pathState)
    when (outcome) {
        RepeaterTapOutcome.ADDED -> {
            if (contact != null) {
                tap.onAppendContact(contact)
            } else if (discovered != null) {
                tap.onAppendDiscovered(discovered)
            }
        }
        RepeaterTapOutcome.REMOVED -> tap.onRemoveLast()
        RepeaterTapOutcome.REJECTED_MIDDLE_HOP -> tap.onRejected()
    }
    if (outcome != RepeaterTapOutcome.REJECTED_MIDDLE_HOP) tap.onApplied()
}

internal data class TracePathRenameRequest(
    val store: SavedTracePathStore,
    val pathId: Uuid,
    val name: String,
    val radioId: () -> Uuid?,
    val detailPathId: Uuid?,
    val loadFailedMessage: String,
    val renameFailedMessage: String,
    val onSavedPaths: (List<SavedTracePathDto>) -> Unit,
    val onError: (String) -> Unit,
    val onDetailPath: (SavedTracePathDto?) -> Unit,
    val isCurrentOwner: () -> Boolean = { true },
)

internal suspend fun renameSavedTracePath(request: TracePathRenameRequest) {
    try {
        currentCoroutineContext().ensureActive()
        if (!request.isCurrentOwner()) return
        request.store.updateSavedTracePathName(request.pathId, request.name)
        currentCoroutineContext().ensureActive()
        if (!request.isCurrentOwner()) return
        reloadTracePathScreenSaved(
            store = request.store,
            radio = request.radioId(),
            onLoaded = request.onSavedPaths,
            onFailed = {
                request.onSavedPaths(emptyList())
                if (request.isCurrentOwner()) request.onError(request.loadFailedMessage)
            },
        )
        if (request.isCurrentOwner() && request.detailPathId == request.pathId) {
            val detail = loadSavedTracePath(request.store, request.pathId)
            currentCoroutineContext().ensureActive()
            if (request.isCurrentOwner()) request.onDetailPath(detail)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        if (request.isCurrentOwner()) request.onError(request.renameFailedMessage)
    }
}

internal class TracePathUiState(val model: TracePathViewModel, private val state: State<TracePathViewModel.State>) {
    var autoReturn: Boolean
        get() = state.value.autoReturn
        set(value) = model.setAutoReturn(value)
    var batchEnabled: Boolean
        get() = state.value.batchEnabled
        set(value) = model.setBatchEnabled(value)
    var batchCount: Int
        get() = state.value.batchCount
        set(value) = model.setBatchCount(value)
    val isRunning get() = state.value.isRunning
    val batchProgress get() = state.value.batchProgress
    val result get() = state.value.result
    val batchResults get() = state.value.batchResults
    var errorMessage: String?
        get() = state.value.errorMessage
        set(value) = model.setError(value)
    val savedPaths get() = state.value.savedPaths
    var mapMode: Boolean
        get() = state.value.mapMode
        set(value) = model.setMapMode(value)
    var mapFilter: MapFilterState
        get() = state.value.mapFilter
        set(value) = model.setMapFilter(value)
    var showHopPicker by mutableStateOf(false)
    var saveNameDraft by mutableStateOf<String?>(null)
    var showingSaveSuccess by mutableStateOf(false)
    var showingSaveFailed by mutableStateOf(false)
    var showingSavedPaths by mutableStateOf(false)
    var showingDistanceInfo by mutableStateOf(false)
    var detailPath by mutableStateOf<SavedTracePathDto?>(null)
    var renamePath by mutableStateOf<SavedTracePathDto?>(null)
    var renameDraft by mutableStateOf<String?>(null)
    var deleteConfirm by mutableStateOf<SavedTracePathDto?>(null)
    var showingClearPath by mutableStateOf(false)
    var showingListResults by mutableStateOf(false)
    val deviceHashMode get() = state.value.deviceHashMode
    var showJumpToPath by mutableStateOf(true)
}

@Immutable
internal data class TracePathPaneContext(
    val outboundPath: List<PathHop> = emptyList(),
    val hashSize: Int = 1,
    val isRadioReady: Boolean = false,
    val canRunTrace: Boolean = false,
    val canSave: Boolean = false,
    val resultMatchesPath: Boolean = false,
    val matchingSaved: SavedTracePathDto? = null,
    val mapPlot: TracePathMapBuilder.Plot? = null,
    val candidatePoints: List<MapPoint> = emptyList(),
    val candidateLines: List<MapLine> = emptyList(),
    val hopCoordinates: List<LatLng> = emptyList(),
    val visibleContacts: List<ContactDto> = emptyList(),
    val visibleDiscovered: List<DiscoveredNode> = emptyList(),
    val mapPathState: Map<Uuid, RepeaterPathInfo> = emptyMap(),
    val supportsHashOverride: Boolean = false,
    val nowSeconds: Long = 0L,
    val savedPathStore: SavedTracePathStore? = null,
    val hasRadio: Boolean = false,
)
