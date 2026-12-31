package one.meshcore.remotenode.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.backup.NeighborSnapshotEntry
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.chat.NodeNameResolution
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.PathAccessibilityCopy
import one.meshcore.contact.UserLocation
import one.meshcore.contact.isFloodRouted
import one.meshcore.contact.pathAccessibilityLabel
import one.meshcore.core.resources.R
import one.meshcore.map.LocationService
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapFilterHost
import one.meshcore.map.MapFilterState
import one.meshcore.map.MapStyleSelection
import one.meshcore.map.snrQuality
import one.meshcore.map.ui.FramedStatusMap
import one.meshcore.map.ui.MapFilterButton
import one.meshcore.map.ui.MapOutlierExclusionPill
import one.meshcore.map.ui.MapOutlierNotice
import one.meshcore.map.ui.rememberNetworkOnlyStyleGate
import one.meshcore.map.ui.rememberSnrBadgeFormatter
import one.meshcore.meshcore.Neighbour
import one.meshcore.model.toUppercaseHex
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.HistoryTimeRange
import one.meshcore.remotenode.NeighborSnrMapBuilder
import one.meshcore.remotenode.isAdmin
import one.meshcore.remotenode.neighborSnrSeries
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.PathHopChipRow
import one.meshcore.ui.PossibleMatchMarker
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubStatusRow
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.SignalBarMeter
import one.meshcore.ui.barTint
import one.meshcore.ui.filledBarCount
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubCardAction
import one.meshcore.ui.radioConnectionHint

@Composable
fun NeighborsSection(
    viewModel: NodeStatusViewModel,
    state: NodeStatusState,
    target: RemoteAdminTargetDto,
    contacts: List<ContactDto>,
    discovered: List<DiscoveredNodeRecord>,
    userLocation: UserLocation?,
    keyDisplayByteCount: Int,
    onOpenMap: () -> Unit,
    onOpenNeighborChart: (Neighbour, NodeNameResolution) -> Unit,
    isRadioReady: Boolean,
) {
    val viewOnMapLabel =
        stringResource(R.string.remotenodes_remote_nodes_status_accessibility_view_neighbors_on_map)
    StatusSection(
        expanded = state.neighborsExpanded,
        onExpandedChange = viewModel::setNeighborsExpanded,
        title = stringResource(R.string.remotenodes_remote_nodes_status_neighbors),
        isLoading = state.isLoadingNeighbors && !state.isDiscovering,
        reloadEnabled = !state.isDiscovering,
        isRadioReady = isRadioReady,
        onReload = { viewModel.requestNeighbors() },
        reloadAccessibilityLabel = stringResource(
            R.string.remotenodes_remote_nodes_status_accessibility_reload_neighbors,
        ),
        footer = stringResource(R.string.remotenodes_remote_nodes_status_neighbors_footer),
        figure = if (state.neighborsLoaded) state.neighbors.size.toString() else null,
    ) {
        NeighborsSectionBody(
            state = state,
            contacts = contacts,
            discovered = discovered,
            userLocation = userLocation,
            keyDisplayByteCount = keyDisplayByteCount,
            viewOnMapLabel = viewOnMapLabel,
            onOpenMap = onOpenMap,
            onOpenNeighborChart = onOpenNeighborChart,
        )
        if (target.isAdmin) {
            DiscoverNeighborsButton(viewModel = viewModel, state = state, isRadioReady = isRadioReady)
        }
        if (state.neighborsSectionError != null && !state.isDiscovering && state.neighborsLoaded) {
            SectionErrorText(state.neighborsSectionError)
        }
    }
}

@Composable
private fun NeighborsSectionBody(
    state: NodeStatusState,
    contacts: List<ContactDto>,
    discovered: List<DiscoveredNodeRecord>,
    userLocation: UserLocation?,
    keyDisplayByteCount: Int,
    viewOnMapLabel: String,
    onOpenMap: () -> Unit,
    onOpenNeighborChart: (Neighbour, NodeNameResolution) -> Unit,
) {
    when {
        state.neighborsSectionError != null && !state.neighborsLoaded && !state.isDiscovering ->
            SectionErrorText(state.neighborsSectionError)
        state.neighborsLoaded && state.neighbors.isEmpty() && !state.isDiscovering -> PreferenceHubStatusRow(
            stringResource(R.string.remotenodes_remote_nodes_status_no_neighbors),
        )
        state.neighbors.isNotEmpty() -> NeighborsList(
            state = state,
            contacts = contacts,
            discovered = discovered,
            userLocation = userLocation,
            keyDisplayByteCount = keyDisplayByteCount,
            viewOnMapLabel = viewOnMapLabel,
            onOpenMap = onOpenMap,
            onOpenNeighborChart = onOpenNeighborChart,
        )
    }
}

@Composable
private fun NeighborsList(
    state: NodeStatusState,
    contacts: List<ContactDto>,
    discovered: List<DiscoveredNodeRecord>,
    userLocation: UserLocation?,
    keyDisplayByteCount: Int,
    viewOnMapLabel: String,
    onOpenMap: () -> Unit,
    onOpenNeighborChart: (Neighbour, NodeNameResolution) -> Unit,
) {
    state.neighbors.forEach { neighbor ->
        val resolution = NeighborPrefixResolver.resolve(
            neighbor.publicKeyPrefix.toByteArray(),
            contacts,
            discovered,
            userLocation,
            keyDisplayByteCount,
        )
        val snrDelta = NodeStatusDeltas.neighborSnrDelta(
            neighbor,
            state.previousNeighborSnapshot?.neighborSnapshots,
        )
        val isNew = NodeStatusDeltas.isNewNeighbor(
            prefix = neighbor.publicKeyPrefix.toByteArray(),
            previousNeighborSnapshot = state.previousNeighborSnapshot,
            seenPrefixes = state.seenNeighborPrefixes,
        )
        NeighborRow(
            neighbor = neighbor,
            resolution = resolution,
            snrDelta = snrDelta,
            isNew = isNew,
            keyDisplayByteCount = keyDisplayByteCount,
            onClick = { onOpenNeighborChart(neighbor, resolution) },
        )
    }
    val disappeared = NodeStatusDeltas.disappearedNeighbors(
        state.neighbors,
        state.previousNeighborSnapshot?.neighborSnapshots,
    )
    disappeared.forEach { entry ->
        val resolution = NeighborPrefixResolver.resolve(
            entry.publicKeyPrefix,
            contacts,
            discovered,
            userLocation,
            keyDisplayByteCount,
        )
        DisappearedNeighborRow(entry = entry, resolution = resolution)
    }
    StatusMapButton(
        text = stringResource(R.string.remotenodes_remote_nodes_status_neighbors_map_title),
        spokenLabel = viewOnMapLabel,
        onClick = onOpenMap,
    )
}

@Composable
internal fun DiscoverNeighborsButton(viewModel: NodeStatusViewModel, state: NodeStatusState, isRadioReady: Boolean) {
    val buttonEnabled = isRadioReady && (!state.isLoadingNeighbors || state.isDiscovering)
    FilledTonalButton(
        onClick = {
            if (state.isDiscovering) {
                viewModel.stopDiscovery()
            } else {
                viewModel.startDiscovery()
            }
        },
        enabled = buttonEnabled,
        modifier = Modifier
            .preferenceHubCardAction()
            .radioConnectionHint(isRadioReady),
    ) {
        if (state.isDiscovering) {
            FilledButtonProgress()
            Text(
                text = stringResource(
                    R.string.remotenodes_remote_nodes_status_discovering_seconds,
                    state.discoverySecondsRemaining,
                ),
            )
        } else {
            Icon(
                painter = painterResource(AppIcons.CellTower),
                contentDescription = null,
                modifier = Modifier
                    .size(SPINNER_SIZE)
                    .padding(end = 4.dp),
            )
            Text(stringResource(R.string.remotenodes_remote_nodes_status_discover_neighbors))
        }
    }
}

@Composable
internal fun NeighborRow(
    neighbor: Neighbour,
    resolution: NodeNameResolution,
    snrDelta: Double?,
    isNew: Boolean,
    keyDisplayByteCount: Int,
    onClick: (() -> Unit)? = null,
) {
    val quality = snrQuality(neighbor.snr)
    val qualityColor = quality.barTint()
    ListItem(
        trailingContent = {
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(NEIGHBOR_SNR_TREND_GAP),
            ) {
                SignalBarMeter(
                    filledBars = quality.filledBarCount,
                    tint = qualityColor,
                )
                Text(
                    text = formatTemplate(
                        stringResource(R.string.remotenodes_remote_nodes_status_snr_format),
                        listOf(NodeStatusFormat.oneDecimal(neighbor.snr)),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (snrDelta != null) {
                    StatusDeltaView(delta = snrDelta, higherIsBetter = true, unit = DB_UNIT, fractionDigits = 1)
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(NEIGHBOR_NAME_GAP)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = NeighborPrefixResolver.neighborRowDisplayName(
                        resolution,
                        stringResource(R.string.remotenodes_remote_nodes_status_unknown),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                if (isNew) {
                    Text(
                        text = stringResource(R.string.remotenodes_remote_nodes_history_new),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (resolution.matchKind == NodeNameMatchKind.FALLBACK) {
                    PossibleMatchMarker()
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(NEIGHBOR_IDENTITY_GAP)) {
                Text(
                    text = NeighborPrefixResolver.fallbackName(
                        neighbor.publicKeyPrefix.toByteArray(),
                        keyDisplayByteCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = IDENTITY_SEPARATOR,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = lastSeenText(neighbor.secondsAgo),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun DisappearedNeighborRow(entry: NeighborSnapshotEntry, resolution: NodeNameResolution) {
    ListItem(
        trailingContent = {
            Text(
                text = formatTemplate(
                    stringResource(R.string.remotenodes_remote_nodes_status_snr_format),
                    listOf(NodeStatusFormat.oneDecimal(entry.snr)),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(DISAPPEARED_NAME_GAP)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = resolution.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (resolution.matchKind == NodeNameMatchKind.FALLBACK) {
                    PossibleMatchMarker()
                }
            }
            Text(
                text = stringResource(R.string.remotenodes_remote_nodes_history_not_seen),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun lastSeenText(secondsAgo: Long): String {
    val seconds = secondsAgo.coerceAtLeast(0)
    return when {
        seconds < SECONDS_PER_MINUTE -> stringResource(
            R.string.remotenodes_remote_nodes_status_seconds_ago,
            seconds.toInt(),
        )
        seconds < SECONDS_PER_HOUR -> stringResource(
            R.string.remotenodes_remote_nodes_status_minutes_ago,
            (seconds / SECONDS_PER_MINUTE).toInt(),
        )
        else -> stringResource(
            R.string.remotenodes_remote_nodes_status_hours_ago,
            (seconds / SECONDS_PER_HOUR).toInt(),
        )
    }
}

private const val DB_UNIT = " dB"
private const val IDENTITY_SEPARATOR = "·"
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3600L

private val LABEL_SPACING = 6.dp
private val NEIGHBOR_SNR_TREND_GAP = 2.dp
private val NEIGHBOR_IDENTITY_GAP = 4.dp
private val NEIGHBOR_NAME_GAP = 2.dp
private val DISAPPEARED_NAME_GAP = 2.dp
private val SPINNER_SIZE = 16.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NeighborsMapSheet(
    target: RemoteAdminTargetDto,
    neighbors: List<Neighbour>,
    contacts: List<ContactDto>,
    discovered: List<DiscoveredNodeRecord>,
    userLocation: UserLocation?,
    keyDisplayByteCount: Int,
    colorSchemePreference: AppColorSchemePreference,
    isOffline: Boolean,
    locationService: LocationService?,
    preferences: PreferencesStore?,
    onDismiss: () -> Unit,
    mapStyle: MapStyleSelection = MapStyleSelection.STANDARD,
    mapChrome: one.meshcore.map.ui.MapDisplayChrome? = null,
) {
    val chrome = mapChrome
    val (styleDisabled, styleDisabledReason) = rememberNetworkOnlyStyleGate(isNetworkAvailable = !isOffline)
    val scope = rememberCoroutineScope()
    var mapFilter by remember { mutableStateOf(MapFilterState.seed(MapFilterHost.NEIGHBOR_SNR)) }
    LaunchedEffect(preferences) {
        val prefs = preferences ?: return@LaunchedEffect
        val raw = prefs.getString(PersistenceKeys.MAP_FILTER_NEIGHBOR_SNR)
        mapFilter = MapFilterState.fromRaw(raw, MapFilterHost.NEIGHBOR_SNR)
    }
    val snrFormatter = rememberSnrBadgeFormatter()
    val plot = remember(
        neighbors,
        contacts,
        discovered,
        userLocation,
        target,
        mapFilter,
        keyDisplayByteCount,
        snrFormatter,
    ) {
        NeighborSnrMapBuilder.build(
            target = target,
            neighbors = neighbors,
            contacts = contacts,
            options = NeighborSnrMapBuilder.Options(
                discovered = discovered,
                userLocation = userLocation,
                filter = mapFilter,
                formatter = snrFormatter,
                keyDisplayByteCount = keyDisplayByteCount,
            ),
        )
    }
    var showUnplottableList by remember { mutableStateOf(false) }
    var outlierNotice by remember(plot) { mutableStateOf(MapOutlierNotice.fromFit(plot.fit)) }
    var showAllTarget by remember { mutableStateOf<MapCameraRegion?>(null) }
    var showAllVersion by remember { mutableIntStateOf(0) }
    LaunchedEffect(plot.unplottable.isEmpty()) {
        if (plot.unplottable.isEmpty()) showUnplottableList = false
    }
    ShellCoverDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.remotenodes_remote_nodes_status_neighbors_map_title),
    ) { innerPadding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            FramedStatusMap(
                points = plot.points,
                lines = plot.lines,
                region = plot.region,
                cameraResetKey = plot,
                colorSchemePreference = colorSchemePreference,
                isOffline = isOffline,
                locationService = locationService,
                userLocation = userLocation,
                chrome = chrome,
                fallbackStyle = mapStyle,
                styleDisabled = styleDisabled,
                styleDisabledReason = styleDisabledReason,
                externalCameraTarget = showAllTarget,
                externalCameraTargetVersion = showAllVersion,
                onCameraIdle = { outlierNotice = null },
                onCenterAllTapped = { outlierNotice = MapOutlierNotice.fromFit(plot.fit) },
                betweenLocateAndCenter = {
                    MapFilterButton(
                        host = MapFilterHost.NEIGHBOR_SNR,
                        filter = mapFilter,
                        onFilterChange = { next ->
                            val sanitized = next.sanitized(MapFilterHost.NEIGHBOR_SNR)
                            outlierNotice = null
                            mapFilter = sanitized
                            val prefs = preferences
                            if (prefs != null) {
                                scope.launch {
                                    prefs.putString(
                                        PersistenceKeys.MAP_FILTER_NEIGHBOR_SNR,
                                        sanitized.toStorageString(),
                                    )
                                }
                            }
                        },
                    )
                },
            )
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (plot.unplottable.isNotEmpty()) {
                    val notShown = pluralStringResource(
                        R.plurals.remotenodes_remote_nodes_status_neighbors_not_shown,
                        plot.unplottable.size,
                        plot.unplottable.size,
                    )
                    FilledTonalButton(onClick = { showUnplottableList = true }) {
                        Text(
                            text = notShown,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                MapOutlierExclusionPill(
                    notice = outlierNotice,
                    onShowAll = { fullRegion ->
                        outlierNotice = null
                        showAllTarget = fullRegion
                        showAllVersion += 1
                    },
                    onDismiss = { outlierNotice = null },
                )
            }
        }
    }
    if (showUnplottableList) {
        NeighborsNoLocationList(
            unplottable = plot.unplottable,
            keyDisplayByteCount = keyDisplayByteCount,
            onDismiss = { showUnplottableList = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NeighborsNoLocationList(
    unplottable: List<NeighborSnrMapBuilder.UnplottableNeighbor>,
    keyDisplayByteCount: Int,
    onDismiss: () -> Unit,
) {
    val title = pluralStringResource(
        R.plurals.remotenodes_remote_nodes_status_neighbors_not_shown,
        unplottable.size,
        unplottable.size,
    )
    McModalBottomSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(NEIGHBORS_LIST_SHEET_HEIGHT),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding, vertical = 8.dp),
            )
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
                items(
                    items = unplottable,
                    key = { it.neighbor.publicKeyPrefix.toUppercaseHex() },
                    contentType = { "neighbor_row" },
                ) { item ->
                    NeighborRow(
                        neighbor = item.neighbor,
                        resolution = NodeNameResolution(
                            displayName = item.displayName,
                            matchKind = item.matchKind,
                        ),
                        snrDelta = null,
                        isNew = false,
                        keyDisplayByteCount = keyDisplayByteCount,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NeighborSnrChartSheet(
    name: String,
    prefix: ByteArray,
    snapshots: List<NodeStatusSnapshotDto>,
    nowEpochSeconds: Double,
    onDismiss: () -> Unit,
    selectedRange: HistoryTimeRange? = null,
    onRangeChange: ((HistoryTimeRange) -> Unit)? = null,
) {
    ShellCoverDialog(onDismiss = onDismiss, title = name) { innerPadding ->
        NeighborSnrChartContent(
            name = name,
            prefix = prefix,
            snapshots = snapshots,
            nowEpochSeconds = nowEpochSeconds,
            selectedRange = selectedRange,
            onRangeChange = onRangeChange,
            modifier = Modifier.padding(innerPadding),
        )
    }
}

@Composable
fun NeighborSnrChartContent(
    name: String,
    prefix: ByteArray,
    snapshots: List<NodeStatusSnapshotDto>,
    nowEpochSeconds: Double,
    modifier: Modifier = Modifier,
    selectedRange: HistoryTimeRange? = null,
    onRangeChange: ((HistoryTimeRange) -> Unit)? = null,
) {
    var localRange by remember { mutableStateOf(HistoryTimeRange.DEFAULT) }
    val range = selectedRange ?: localRange
    val setRange: (HistoryTimeRange) -> Unit = { next ->
        if (selectedRange == null) localRange = next
        onRangeChange?.invoke(next)
    }
    val filtered = remember(snapshots, range, nowEpochSeconds) {
        range.filter(snapshots, nowEpochSeconds)
    }
    val points = remember(prefix, filtered) { neighborSnrSeries(filtered, prefix) }
    val scrubScroll = remember { ChartScrubScrollState() }
    CompositionLocalProvider(LocalChartScrubScrollState provides scrubScroll) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState(), enabled = !scrubScroll.isScrubbing)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .padding(bottom = 24.dp),
        ) {
            Text(
                text = prefix.toUppercaseHex(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            TimeRangeChips(range = range, onSelect = setRange)
            if (points.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 24.dp, bottom = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        painter = painterResource(TELEMETRY_HISTORY_EMPTY_ICON),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(bottom = 12.dp)
                            .size(EMPTY_STATE_ICON_SIZE),
                    )
                    Text(
                        text = stringResource(R.string.remotenodes_remote_nodes_history_no_snapshots_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                key(prefix.toUppercaseHex()) {
                    MetricChartView(
                        title = name,
                        points = points,
                        unit = DB_UNIT.trim(),
                        lineColor = TelemetrySeriesRole.PRIMARY.color(),
                    )
                }
            }
        }
    }
}

private const val NEIGHBORS_LIST_SHEET_HEIGHT = 0.85f

@Composable
fun NodeRoutePathSection(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    contact: ContactDto,
    contacts: List<ContactDto>,
    discovered: List<DiscoveredNodeRecord>,
    userLocation: UserLocation?,
    modifier: Modifier = Modifier,
) {
    val path = rememberResolvedNodePath(contact, contacts, discovered, userLocation)
    val showsHopRows = !contact.isFloodRouted && path.hops.isNotEmpty()
    Column(modifier) {
        StatusSection(
            title = stringResource(R.string.remotenodes_remote_nodes_auth_path),
            expanded = expanded,
            onExpandedChange = onExpandedChange,
            isLoading = false,
            pinnedContent = {
                Column(
                    Modifier.padding(
                        start = PreferenceHubCardPadding,
                        top = PreferenceHubCardPadding,
                        end = PreferenceHubCardPadding,
                        bottom = if (showsHopRows) 0.dp else PreferenceHubCardPadding,
                    ),
                ) {
                    if (contact.isFloodRouted) {
                        Text(
                            text = path.summary,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (path.hops.isEmpty()) {
                        Text(
                            text = path.summary,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.semantics { contentDescription = path.summarySpoken },
                        )
                    } else {
                        PathHopChipRow(
                            hops = path.hops.map { it.hex },
                            modifier = Modifier.semantics { contentDescription = path.summarySpoken },
                        )
                    }
                }
            },
        ) {
            if (showsHopRows) {
                Column(
                    Modifier.padding(
                        start = PreferenceHubCardPadding,
                        top = LABEL_SPACING,
                        end = PreferenceHubCardPadding,
                        bottom = PreferenceHubCardPadding,
                    ),
                    verticalArrangement = Arrangement.spacedBy(LABEL_SPACING),
                ) {
                    path.hops.forEach { hop ->
                        ResolvedPathHopLine(hop)
                    }
                }
            }
        }
    }
}

internal fun nodePathSummaryAccessibilityLabel(
    pathHopCount: Int,
    pathDisplay: String,
    directLabel: String,
    prefixTemplate: String,
): String = pathAccessibilityLabel(
    isFloodRouted = false,
    pathHopCount = pathHopCount,
    pathDisplay = pathDisplay,
    copy = PathAccessibilityCopy(
        floodLabel = "",
        directLabel = directLabel,
        prefixTemplate = prefixTemplate,
    ),
)
