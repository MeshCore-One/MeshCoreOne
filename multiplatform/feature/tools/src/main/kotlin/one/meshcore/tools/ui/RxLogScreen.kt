package one.meshcore.tools.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import one.meshcore.chat.pathdetail.MessagePathArrival
import one.meshcore.chat.pathdetail.MessagePathArrivals
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.chat.ui.MessagePathArrivalCapsules
import one.meshcore.chat.ui.MessagePathCompactPreview
import one.meshcore.chat.ui.MessagePathHopList
import one.meshcore.chat.ui.MessagePathPresentation
import one.meshcore.chat.ui.PathHopRowContent
import one.meshcore.chat.ui.PathRepeaterHopRows
import one.meshcore.chat.ui.snrQualityLabel
import one.meshcore.contact.ContactService
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.UserLocation
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.settings.PersistentLogger
import one.meshcore.tools.RX_LOG_FILTERABLE_PAYLOAD_TYPES
import one.meshcore.tools.RxLogDecryptFilter
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.RxLogFilter
import one.meshcore.tools.RxLogPathFraming
import one.meshcore.tools.RxLogRouteFilter
import one.meshcore.tools.RxLogSearch
import one.meshcore.tools.RxLogStore
import one.meshcore.tools.clearRxLogEntriesGuarded
import one.meshcore.tools.entrySnrQuality
import one.meshcore.tools.hopCount
import one.meshcore.tools.isDirectTextMessage
import one.meshcore.tools.pathHopLabels
import one.meshcore.tools.payloadTypeName
import one.meshcore.tools.rawPayloadHex
import one.meshcore.tools.recipientPrefix
import one.meshcore.tools.rxLogArrivals
import one.meshcore.tools.rxLogGroupCounts
import one.meshcore.tools.rxLogLiveView
import one.meshcore.tools.rxLogPayloadTypeName
import one.meshcore.tools.rxLogReceivedLabel
import one.meshcore.tools.rxLogRowsAfterLoad
import one.meshcore.tools.rxLogVisibleRows
import one.meshcore.tools.senderPrefix
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.AppSearchField
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.PathHopChipRow
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.SignalBarMeter
import one.meshcore.ui.barTint
import one.meshcore.ui.filledBarCount
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McMenuDivider
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.menu.McMenuRole
import one.meshcore.ui.menu.McMenuSectionHeader
import one.meshcore.ui.plainTextClipEntry
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.truncatedPathHopLabels

fun rxLogIsLive(storePresent: Boolean, isRadioReady: Boolean): Boolean = storePresent && isRadioReady

internal fun rxLogLiveStatusAnnouncement(statusLabel: String, packetsLabel: String): String =
    "$statusLabel, $packetsLabel"

private val SCROLLED_AWAY_THRESHOLD = 8.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RxLogScreen(
    store: RxLogStore?,
    radioId: () -> Uuid?,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    localPublicKeyPrefix: ByteArray? = null,
    nodeNames: Map<String, String> = emptyMap(),
    isRadioReady: Boolean = false,
    preferences: PreferencesStore? = null,
    contactService: () -> ContactService? = { null },
    fetchDiscoveredRepeaters: (suspend (Uuid) -> List<DiscoveredNodeRecord>)? = null,
    localNodeName: () -> String? = { null },
    nodeCoordinate: () -> LatLng? = { null },
    locationService: LocationService? = null,
    mapDisplayPreferences: MapDisplayPreferencesStore? = null,
    isOffline: Boolean = false,
) {
    val radio = radioId()
    val radioEntries = rememberRxLogRadioEntries(store, radio)
    val scope = rememberCoroutineScope()
    val savedFilter = rememberSavedRxLogFilter(preferences)
    val listState = rememberLazyListState()
    val ui = rememberRxLogUiState(
        radio = radio,
        radioEntries = radioEntries,
        nodeNames = nodeNames,
        savedFilter = savedFilter,
        listState = listState,
    )
    val isLive = rxLogIsLive(store != null, isRadioReady)
    val youLabel = stringResource(R.string.tools_rx_log_path_you)
    val labels = remember(localPublicKeyPrefix, nodeNames, youLabel) {
        RxLogHopLabels(localPublicKeyPrefix, nodeNames, youLabel)
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            AppNestedTopBar(
                title = stringResource(R.string.tools_rx_log),
                onBack = onBack,
                actions = {
                    RxLogFilterMenu(
                        filter = ui.filter,
                        expanded = ui.filterMenuOpen,
                        onExpandedChange = { ui.filterMenuOpen = it },
                        onFilterChange = savedFilter::update,
                    )
                    RxLogMoreMenu(
                        expanded = ui.moreMenuOpen,
                        onExpandedChange = { ui.moreMenuOpen = it },
                        onDeleteLogs = { ui.showClearConfirm = true },
                    )
                },
            )
        },
    ) { innerPadding ->
        val layoutDirection = LocalLayoutDirection.current
        Column(
            Modifier.fillMaxSize().padding(
                start = innerPadding.calculateStartPadding(layoutDirection),
                top = innerPadding.calculateTopPadding(),
                end = innerPadding.calculateEndPadding(layoutDirection),
            ),
        ) {
            if (isLive) {
                AppSearchField(
                    value = ui.searchText,
                    onValueChange = { ui.searchText = it },
                    placeholder = stringResource(R.string.tools_rx_log_search_prompt),
                )
            }
            when {
                !isLive -> RxLogPlaceholder(
                    title = stringResource(R.string.tools_rx_log_not_connected),
                    description = stringResource(R.string.tools_rx_log_not_connected_description),
                    icon = AppIcons.CellTowerOff,
                )
                ui.liveView.shown.isEmpty() -> RxLogPlaceholder(
                    title = stringResource(R.string.tools_rx_log_listening),
                    description = stringResource(R.string.tools_rx_log_listening_description),
                    icon = AppIcons.CellTower,
                )
                ui.visible.isEmpty() -> RxLogPlaceholder(
                    title = stringResource(R.string.tools_rx_log_no_matching_packets),
                    description = stringResource(R.string.tools_rx_log_no_matching_packets_description),
                    icon = AppIcons.FilterList,
                    action = stringResource(R.string.tools_rx_log_clear_filters) to ui::clearFilters,
                )
                else -> RxLogList(
                    listState = listState,
                    rows = ui.visible,
                    status = RxLogStatus(
                        isLive = isLive,
                        isPaused = ui.paused,
                        heldCount = ui.heldVisibleCount,
                        shownCount = ui.visible.size,
                        totalCount = ui.liveView.shown.size,
                        hasActiveFilters = ui.hasActiveFilters,
                    ),
                    groupCounts = ui.groupCounts,
                    labels = labels,
                    onStatusTap = {
                        if (!ui.paused) {
                            ui.userPaused = true
                        } else {
                            // Clear the user pause before scrolling so held rows show before the jump.
                            ui.userPaused = false
                            scope.launch { listState.animateScrollToItem(0) }
                        }
                    },
                    onClearFilters = ui::clearFilters,
                    onSelect = { ui.selected = it },
                    onHideType = { savedFilter.update(ui.filter.withHidden(it, hidden = true)) },
                    bottomPadding = innerPadding.calculateBottomPadding(),
                )
            }
        }
    }

    ui.selected?.let { entry ->
        val selectedArrivals = remember(ui.liveView.shown, entry.packetHash) {
            rxLogArrivals(entry, ui.liveView.shown)
        }
        RxLogPacketSheet(
            entry = entry,
            arrivals = selectedArrivals,
            labels = labels,
            onDismiss = { ui.selected = null },
            deps = RxLogPacketSheetDependencies(
                contactService = contactService(),
                fetchDiscoveredRepeaters = fetchDiscoveredRepeaters,
                localNodeName = localNodeName(),
                localPublicKey = localPublicKeyPrefix,
                nodeCoordinate = nodeCoordinate(),
                locationService = locationService,
                mapDisplayPreferences = mapDisplayPreferences,
                isOffline = isOffline,
            ),
        )
    }

    if (ui.showClearConfirm && store != null && radio != null) {
        ConfirmAlertDialog(
            title = stringResource(R.string.tools_rx_log_delete_confirmation),
            message = null,
            confirmLabel = stringResource(R.string.tools_rx_log_delete),
            dismissLabel = stringResource(R.string.contacts_common_cancel),
            confirmColor = MaterialTheme.colorScheme.error,
            onDismiss = { ui.showClearConfirm = false },
            onConfirm = {
                ui.resetForClear()
                scope.launch {
                    listState.scrollToItem(0)
                    clearRxLogEntriesGuarded(
                        store = store,
                        radioID = radio,
                        logger = PersistentLogger(scope, category = "RxLogService"),
                    )
                }
            },
        )
    }
}

@Stable
private class RxLogUiState(private val savedFilter: SavedRxLogFilter, initialNodeNames: Map<String, String>) {
    var searchText by mutableStateOf("")
    var userPaused by mutableStateOf(false)
    var frozen by mutableStateOf<List<RxLogEntry>?>(null)
    var selected by mutableStateOf<RxLogEntry?>(null)
    var filterMenuOpen by mutableStateOf(false)
    var moreMenuOpen by mutableStateOf(false)
    var showClearConfirm by mutableStateOf(false)
    var radioEntries by mutableStateOf<List<RxLogEntry>>(emptyList())
    var scrolledAway by mutableStateOf(false)
    var nodeNames by mutableStateOf(initialNodeNames)

    val filter get() = savedFilter.value
    val paused get() = userPaused || scrolledAway
    val search by derivedStateOf { RxLogSearch(searchText, nodeNames) }
    val liveView by derivedStateOf { rxLogLiveView(radioEntries, frozen) }
    val visible by derivedStateOf { rxLogVisibleRows(liveView.shown, filter, search) }
    val heldVisibleCount by derivedStateOf { liveView.held.count { filter.matches(it) && search.matches(it) } }
    val groupCounts by derivedStateOf {
        if (filter.groupsArrivals) rxLogGroupCounts(liveView.shown) else emptyMap()
    }
    val hasActiveFilters get() = filter.hidesPackets || search.isActive

    fun clearFilters() {
        savedFilter.update(RxLogFilter(groupsArrivals = filter.groupsArrivals))
        searchText = ""
    }

    fun resetForClear() {
        showClearConfirm = false
        selected = null
        frozen = null
        userPaused = false
    }
}

@Composable
private fun rememberRxLogUiState(
    radio: Uuid?,
    radioEntries: List<RxLogEntry>,
    nodeNames: Map<String, String>,
    savedFilter: SavedRxLogFilter,
    listState: LazyListState,
): RxLogUiState {
    val thresholdPx = with(LocalDensity.current) { SCROLLED_AWAY_THRESHOLD.toPx() }
    val scrolledAway by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > thresholdPx }
    }
    var savedSearchText by rememberSaveable { mutableStateOf("") }
    val state = remember(radio, savedFilter) {
        RxLogUiState(savedFilter = savedFilter, initialNodeNames = nodeNames).apply {
            searchText = savedSearchText
        }
    }
    SideEffect {
        state.nodeNames = nodeNames
        state.radioEntries = radioEntries
        state.scrolledAway = scrolledAway
    }
    LaunchedEffect(state.searchText) { savedSearchText = state.searchText }
    val latestEntries by rememberUpdatedState(radioEntries)
    LaunchedEffect(state.paused, radio) {
        state.frozen = if (state.paused) state.frozen ?: latestEntries else null
    }
    return state
}

private const val STATUS_BAR_KEY = "rx-log-status"

@Composable
private fun rememberRxLogRadioEntries(store: RxLogStore?, radio: Uuid?): List<RxLogEntry> {
    val emptySnapshot = remember { MutableStateFlow(emptyList<RxLogEntry>()) }
    val rows = remember(store, radio) {
        if (store == null || radio == null) {
            emptySnapshot
        } else {
            rxLogRowsAfterLoad(load = { store.list(radio) }, snapshots = store.snapshot)
        }
    }
    val all by rows.collectAsStateWithLifecycle(emptyList())
    return remember(all, radio) { if (radio == null) emptyList() else all.filter { it.radioID == radio } }
}

private class SavedRxLogFilter(
    private val preferences: PreferencesStore?,
    private val scope: CoroutineScope,
    initialFilter: RxLogFilter,
    private val onEncodedChanged: (String) -> Unit,
) {
    var value by mutableStateOf(initialFilter)
        private set

    suspend fun load() {
        val stored = preferences?.getString(PersistenceKeys.RX_LOG_FILTER)
            ?.let(RxLogFilter::fromStorageString)
            ?: return
        value = stored
        onEncodedChanged(stored.storageString())
    }

    fun update(next: RxLogFilter) {
        if (next == value) return
        value = next
        onEncodedChanged(next.storageString())
        scope.launch { preferences?.putString(PersistenceKeys.RX_LOG_FILTER, next.storageString()) }
    }
}

@Composable
private fun rememberSavedRxLogFilter(preferences: PreferencesStore?): SavedRxLogFilter {
    val scope = rememberCoroutineScope()
    var encoded by rememberSaveable { mutableStateOf(RxLogFilter().storageString()) }
    val initialFilter = remember { RxLogFilter.fromStorageString(encoded) ?: RxLogFilter() }
    val saved = remember(preferences) {
        SavedRxLogFilter(
            preferences = preferences,
            scope = scope,
            initialFilter = initialFilter,
            onEncodedChanged = { encoded = it },
        )
    }
    LaunchedEffect(saved) { saved.load() }
    return saved
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RxLogList(
    listState: LazyListState,
    rows: List<RxLogEntry>,
    status: RxLogStatus,
    groupCounts: Map<String, Int>,
    labels: RxLogHopLabels,
    onStatusTap: () -> Unit,
    onClearFilters: () -> Unit,
    onSelect: (RxLogEntry) -> Unit,
    onHideType: (Int) -> Unit,
    bottomPadding: Dp = 0.dp,
) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = bottomPadding),
    ) {
        stickyHeader(key = STATUS_BAR_KEY, contentType = "status-bar") {
            RxLogStatusBar(status = status, onTap = onStatusTap, onClearFilters = onClearFilters)
        }
        items(
            items = rows,
            key = { it.id.value },
            contentType = { "rx-log-entry" },
        ) { entry ->
            RxLogRow(
                entry = entry,
                groupCount = groupCounts[entry.packetHash] ?: 1,
                labels = labels,
                onSelect = { onSelect(entry) },
                onHideType = { onHideType(entry.payloadType) },
            )
        }
    }
}

@Composable
private fun RxLogMoreMenu(expanded: Boolean, onExpandedChange: (Boolean) -> Unit, onDeleteLogs: () -> Unit) {
    Box {
        AppIconButton(
            icon = AppIcons.MoreVert,
            contentDescription = stringResource(R.string.tools_rx_log_more),
            onClick = { onExpandedChange(true) },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { onExpandedChange(false) }) {
            McMenuItem(
                text = stringResource(R.string.tools_rx_log_delete_logs),
                leadingIcon = AppIcons.Delete,
                role = McMenuRole.Destructive,
                onClick = {
                    onExpandedChange(false)
                    onDeleteLogs()
                },
            )
        }
    }
}

@Composable
private fun RxLogFilterMenu(
    filter: RxLogFilter,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onFilterChange: (RxLogFilter) -> Unit,
) {
    Box {
        AppIconButton(
            icon = AppIcons.FilterList,
            contentDescription = stringResource(R.string.tools_rx_log_filter),
            onClick = { onExpandedChange(true) },
            tint = if (filter.hidesPackets) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { onExpandedChange(false) }) {
            McMenuSectionHeader(text = stringResource(R.string.tools_rx_log_route_type))
            RxLogRouteFilter.entries.forEach { route ->
                RouteFilterItem(route, filter.route) {
                    onFilterChange(filter.copy(route = it))
                    onExpandedChange(false)
                }
            }
            McMenuDivider()
            McMenuSectionHeader(text = stringResource(R.string.tools_rx_log_decrypt_status))
            RxLogDecryptFilter.entries.forEach { decrypt ->
                DecryptFilterItem(decrypt, filter.decrypt) {
                    onFilterChange(filter.copy(decrypt = it))
                    onExpandedChange(false)
                }
            }
            McMenuDivider()
            McMenuSectionHeader(text = stringResource(R.string.tools_rx_log_packet_type))
            RX_LOG_FILTERABLE_PAYLOAD_TYPES.forEach { type ->
                val shown = !filter.isHidden(type)
                McMenuItem(
                    text = rxLogPayloadTypeName(type),
                    selected = shown,
                    onClick = { onFilterChange(filter.withHidden(type, hidden = shown)) },
                )
            }
            McMenuDivider()
            McMenuItem(
                text = stringResource(R.string.tools_rx_log_group_duplicates),
                leadingIcon = AppIcons.ListAlt,
                selected = filter.groupsArrivals,
                onClick = { onFilterChange(filter.copy(groupsArrivals = !filter.groupsArrivals)) },
            )
        }
    }
}

internal const val PATH_TRUNCATION_THRESHOLD = 6
internal const val PATH_TRUNCATION_ENDS = 3

internal enum class RxLogRouteRole {
    PRIMARY,
    TERTIARY,
}

internal fun rxLogRouteRole(isFlood: Boolean): RxLogRouteRole =
    if (isFlood) RxLogRouteRole.TERTIARY else RxLogRouteRole.PRIMARY

@Composable
internal fun rxLogRouteTint(isFlood: Boolean): Color = when (rxLogRouteRole(isFlood)) {
    RxLogRouteRole.PRIMARY -> MaterialTheme.colorScheme.primary
    RxLogRouteRole.TERTIARY -> MaterialTheme.colorScheme.tertiary
}

internal fun rxLogRssiVisibleText(rssi: Int, unit: String): String = "$rssi $unit"

internal fun rxLogPayloadTypePreview(typeName: String, version: Int, size: Int, bytesLabel: String): String {
    val versionSuffix = if (version > 0) " v$version" else ""
    return "$typeName$versionSuffix, $size $bytesLabel"
}

private val PLACEHOLDER_PADDING = 24.dp

private val RX_LOG_DISCLOSURE_ICON_SIZE = 18.dp
private const val RX_LOG_LIVE_DOT_DP = 8
private val RX_LOG_PAUSE_ICON_SIZE = 14.dp
private val RX_LOG_TYPE_ICON_SIZE = 16.dp

private val MIN_TOUCH_TARGET = 48.dp

@Composable
internal fun RxLogPlaceholder(
    title: String,
    description: String,
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    action: Pair<String, () -> Unit>? = null,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(PLACEHOLDER_PADDING),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(bottom = 12.dp)
                    .size(EMPTY_STATE_ICON_SIZE),
            )
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            action?.let { (label, onClick) ->
                TextButton(onClick = onClick, modifier = Modifier.padding(top = 8.dp)) { Text(label) }
            }
        }
    }
}

@Composable
internal fun RxLogStatusBar(status: RxLogStatus, onTap: () -> Unit, onClearFilters: () -> Unit) {
    val title = stringResource(
        when {
            status.isPaused -> R.string.tools_rx_log_paused
            status.isLive -> R.string.tools_rx_log_live
            else -> R.string.tools_rx_log_offline
        },
    )
    val detail = when {
        status.isPaused -> stringResource(R.string.tools_rx_log_new_packets, status.heldCount)
        status.shownCount == status.totalCount ->
            stringResource(R.string.tools_rx_log_packets_count, status.totalCount)
        else -> stringResource(
            R.string.tools_rx_log_packets_filtered_count,
            status.shownCount,
            status.totalCount,
        )
    }
    val hint = stringResource(
        if (status.isPaused) R.string.tools_rx_log_resume_hint else R.string.tools_rx_log_pause_hint,
    )
    Surface(color = MaterialTheme.colorScheme.surface) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = MIN_TOUCH_TARGET)
                    .clip(MaterialTheme.shapes.small)
                    .clickable(onClickLabel = hint, onClick = onTap)
                    .padding(horizontal = 8.dp)
                    .semantics(mergeDescendants = true) {
                        contentDescription = rxLogLiveStatusAnnouncement(title, detail)
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (status.isPaused) {
                    Icon(
                        painter = painterResource(AppIcons.Pause),
                        contentDescription = null,
                        modifier = Modifier.size(RX_LOG_PAUSE_ICON_SIZE),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(RX_LOG_LIVE_DOT_DP.dp)
                            .clip(CircleShape)
                            .background(
                                if (status.isLive) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.outline
                                },
                            ),
                    )
                }
                Text(
                    title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text("·", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.outline)
                Text(
                    detail,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.weight(1f))
            if (status.hasActiveFilters) {
                TextButton(onClick = onClearFilters) {
                    Text(stringResource(R.string.tools_rx_log_clear_filters))
                }
            }
        }
    }
}

internal data class RxLogStatus(
    val isLive: Boolean,
    val isPaused: Boolean,
    val heldCount: Int,
    val shownCount: Int,
    val totalCount: Int,
    val hasActiveFilters: Boolean,
)

@Composable
internal fun RouteFilterItem(
    value: RxLogRouteFilter,
    selected: RxLogRouteFilter,
    onSelect: (RxLogRouteFilter) -> Unit,
) {
    val label = when (value) {
        RxLogRouteFilter.ALL -> stringResource(R.string.tools_rx_log_filter_all)
        RxLogRouteFilter.FLOOD_ONLY -> stringResource(R.string.tools_rx_log_filter_flood_only)
        RxLogRouteFilter.DIRECT_ONLY -> stringResource(R.string.tools_rx_log_filter_direct_only)
    }
    McMenuItem(
        text = label,
        selected = value == selected,
        onClick = { onSelect(value) },
    )
}

@Composable
internal fun DecryptFilterItem(
    value: RxLogDecryptFilter,
    selected: RxLogDecryptFilter,
    onSelect: (RxLogDecryptFilter) -> Unit,
) {
    val label = when (value) {
        RxLogDecryptFilter.ALL -> stringResource(R.string.tools_rx_log_filter_all)
        RxLogDecryptFilter.DECRYPTED -> stringResource(R.string.tools_rx_log_filter_decrypted)
        RxLogDecryptFilter.FAILED -> stringResource(R.string.tools_rx_log_filter_failed)
    }
    McMenuItem(
        text = label,
        selected = value == selected,
        onClick = { onSelect(value) },
    )
}

@Composable
internal fun RxLogRow(
    entry: RxLogEntry,
    groupCount: Int,
    labels: RxLogHopLabels,
    onSelect: () -> Unit,
    onHideType: () -> Unit,
) {
    val haptics = rememberAppHaptics()
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var menuOpen by remember { mutableStateOf(false) }
    val directLabel = stringResource(R.string.tools_rx_log_direct)
    val floodLabel = stringResource(R.string.tools_rx_log_flood)
    val quality = entry.entrySnrQuality
    val pathFacts = RxLogPathFacts(
        pathNodesEmpty = entry.pathNodes.isEmpty(),
        hopCount = entry.hopCount,
        pathLabels = entry.pathHopLabels(labels.localPublicKeyPrefix, labels.youLabel),
        directLabel = directLabel,
        hopSingular = stringResource(R.string.tools_rx_log_hop_singular),
        hopPlural = stringResource(R.string.tools_rx_log_hop_plural),
        hopCountLabel = pluralStringResource(R.plurals.android_tools_rx_log_hops, entry.hopCount, entry.hopCount),
    )
    val collapsed = rxLogCollapsedPath(pathFacts)

    Box {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = {
                        haptics.selection()
                        onSelect()
                    },
                    onLongClick = {
                        haptics.tap()
                        menuOpen = true
                    },
                )
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    painter = painterResource(rxLogPayloadTypeIcon(entry.payloadType)),
                    contentDescription = null,
                    modifier = Modifier.size(RX_LOG_TYPE_ICON_SIZE),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = entry.payloadTypeName,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = if (entry.isFlood) floodLabel else directLabel,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = rxLogRouteTint(entry.isFlood),
                )
                Spacer(Modifier.weight(1f))
                if (entry.snr != null) {
                    val signalLabel = stringResource(
                        R.string.tools_rx_log_signal_strength,
                        snrQualityLabel(quality),
                    )
                    SignalBarMeter(
                        filledBars = quality.filledBarCount,
                        tint = quality.barTint(),
                        modifier = Modifier.semantics { contentDescription = signalLabel },
                    )
                }
                Text(
                    text = rxLogReceivedLabel(entry.receivedAtEpochMs, formatter = LocalTimestampFormatter.current),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(top = 2.dp),
            ) {
                if (collapsed.chips.isNotEmpty()) {
                    PathHopChipRow(
                        hops = collapsed.chips,
                        modifier = Modifier.weight(1f, fill = false).semantics {
                            contentDescription = collapsed.spoken
                        },
                    )
                } else {
                    Text(
                        text = collapsed.spoken,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                val sender = entry.senderPrefix
                val recipient = entry.recipientPrefix
                if (entry.isDirectTextMessage && sender != null && recipient != null) {
                    PathHopChipRow(hops = listOf(labels.resolvedLabel(sender), labels.resolvedLabel(recipient)))
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val preview = rxLogRowPreview(
                    decodedText = entry.decodedText,
                    typeName = entry.payloadTypeName,
                    version = entry.payloadVersion,
                    size = entry.rawPayload.size,
                    bytesLabel = stringResource(R.string.tools_rx_log_bytes),
                )
                Text(
                    text = preview,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (entry.decodedText == null) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        Color.Unspecified
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                entry.snr?.let {
                    val snrUnit = stringResource(R.string.remotenodes_remote_nodes_status_snr_badge_unit)
                    Text(
                        text = formatSnr(it, snrUnit),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
                if (groupCount > 1) {
                    val repeatsLabel = stringResource(R.string.tools_rx_log_received_times, groupCount)
                    Text(
                        text = "×$groupCount",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .semantics { contentDescription = repeatsLabel },
                    )
                }
            }
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            McMenuItem(
                text = stringResource(R.string.tools_rx_log_copy_raw_payload),
                leadingIcon = AppIcons.ContentCopy,
                onClick = {
                    menuOpen = false
                    scope.launch { clipboard.setClipEntry(plainTextClipEntry(entry.rawPayloadHex())) }
                },
            )
            McMenuItem(
                text = stringResource(R.string.tools_rx_log_copy_hash),
                leadingIcon = AppIcons.ContentCopy,
                onClick = {
                    menuOpen = false
                    scope.launch { clipboard.setClipEntry(plainTextClipEntry(entry.packetHash)) }
                },
            )
            McMenuItem(
                text = stringResource(R.string.tools_rx_log_hide_type, entry.payloadTypeName),
                leadingIcon = AppIcons.VisibilityOff,
                onClick = {
                    menuOpen = false
                    onHideType()
                },
            )
        }
    }
}

@Immutable
internal data class RxLogPathFacts(
    val pathNodesEmpty: Boolean,
    val hopCount: Int,
    val pathLabels: List<String>,
    val directLabel: String,
    val hopSingular: String,
    val hopPlural: String,
    val hopCountLabel: String? = null,
)

@Immutable
internal data class RxLogCollapsedPath(val chips: List<String>, val spoken: String)

internal fun rxLogCollapsedPath(path: RxLogPathFacts): RxLogCollapsedPath {
    val chips = when {
        path.pathLabels.isEmpty() -> emptyList()
        else -> truncatedPathHopLabels(path.pathLabels, PATH_TRUNCATION_THRESHOLD, PATH_TRUNCATION_ENDS)
    }
    val spoken = when {
        path.pathNodesEmpty -> path.directLabel
        path.pathLabels.isEmpty() ->
            path.hopCountLabel ?: "${path.hopCount} ${if (path.hopCount == 1) path.hopSingular else path.hopPlural}"
        else -> chips.joinToString(" ")
    }
    return RxLogCollapsedPath(chips, spoken)
}

internal fun rxLogRowPreview(
    decodedText: String?,
    typeName: String,
    version: Int,
    size: Int,
    bytesLabel: String,
): String = decodedText?.let { "\"$it\"" }
    ?: rxLogPayloadTypePreview(typeName, version, size, bytesLabel)

internal fun rxLogHopCountLabel(path: RxLogPathFacts): String {
    if (path.pathNodesEmpty) return path.directLabel
    return path.hopCountLabel ?: "${path.hopCount} ${if (path.hopCount == 1) path.hopSingular else path.hopPlural}"
}

internal fun rxLogHexDump(payload: ByteArray): String =
    payload.toList().chunked(HEX_DUMP_BYTES_PER_LINE).mapIndexed { line, bytes ->
        val offset = (line * HEX_DUMP_BYTES_PER_LINE).toString(HEX_RADIX).uppercase().padStart(HEX_OFFSET_DIGITS, '0')
        offset + HEX_DUMP_OFFSET_GAP + bytes.joinToString(" ") { byteArrayOf(it).toUppercaseHex() }
    }.joinToString("\n")

private const val HEX_DUMP_BYTES_PER_LINE = 16
private const val HEX_OFFSET_DIGITS = 4
private const val HEX_RADIX = 16
private const val HEX_DUMP_OFFSET_GAP = "  "

@Composable
internal fun RxLogEntryPathSection(
    framing: RxLogPathFraming,
    presentation: MessagePathPresentation,
    traceTargets: List<ByteArray>,
    selectedID: Uuid?,
    onSelectID: (Uuid) -> Unit,
    place: RxLogDetailPlace,
    resolved: RxLogResolvedContacts,
    isOffline: Boolean,
    onShowFullMap: () -> Unit,
) {
    val arrivals = presentation.arrivals.map { it.arrival }
    val selectedArrival = MessagePathArrivals.selectedArrival(preferred = selectedID, inList = arrivals)
    when (framing) {
        RxLogPathFraming.TRAVERSED -> TraversedPathSection(
            presentation = presentation,
            selectedID = selectedArrival?.id,
            onSelectID = onSelectID,
            isLoading = resolved.isLoading,
            isOffline = isOffline,
            onShowFullMap = onShowFullMap,
        )
        RxLogPathFraming.REMAINING -> RemainingPathSection(
            presentation = presentation,
            selectedArrival = selectedArrival,
            selectedID = selectedArrival?.id,
            onSelectID = onSelectID,
            place = place,
            resolved = resolved,
        )
        RxLogPathFraming.TRACE -> TracePathSection(
            presentation = presentation,
            traceTargets = traceTargets,
            selectedArrival = selectedArrival,
            selectedID = selectedArrival?.id,
            onSelectID = onSelectID,
            place = place,
            resolved = resolved,
        )
    }
}

@Composable
private fun TraversedPathSection(
    presentation: MessagePathPresentation,
    selectedID: Uuid?,
    onSelectID: (Uuid) -> Unit,
    isLoading: Boolean,
    isOffline: Boolean,
    onShowFullMap: () -> Unit,
) {
    RxLogSectionHeader(stringResource(R.string.tools_rx_log_path_section))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (presentation.arrivals.size > 1) {
            MessagePathArrivalCapsules(
                arrivals = presentation.arrivals,
                selectedID = selectedID,
                onSelect = onSelectID,
                showsHopCount = true,
            )
        }
        if (isLoading) {
            LoadingRowsIndicator()
        } else {
            val display = presentation.displayFor(selectedID)
            MessagePathCompactPreview(
                presentation = presentation,
                selectedArrivalID = selectedID,
                isOffline = isOffline,
                onExpand = onShowFullMap,
            )
            if (display.available) {
                MessagePathHopList(display = display, showsCopyBar = false)
            } else {
                PathUnavailableCard()
            }
        }
    }
}

@Composable
private fun RemainingPathSection(
    presentation: MessagePathPresentation,
    selectedArrival: MessagePathArrival?,
    selectedID: Uuid?,
    onSelectID: (Uuid) -> Unit,
    place: RxLogDetailPlace,
    resolved: RxLogResolvedContacts,
) {
    val receiverName = place.localNodeName?.takeIf { it.isNotEmpty() } ?: place.youLabel
    val userLocation = place.currentLocation?.let { UserLocation(it.latitude, it.longitude) }
    RxLogSectionHeader(stringResource(R.string.tools_rx_log_path_section))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (presentation.arrivals.size > 1) {
            MessagePathArrivalCapsules(
                arrivals = presentation.arrivals,
                selectedID = selectedID,
                onSelect = onSelectID,
                showsHopCount = false,
            )
        }
        PreferenceHubCard {
            PathHopRowContent(buildRxLogReceiverRow(receiverName, selectedArrival))
        }
    }
    val remainingHashes = selectedArrival?.pathHops?.map { it.raw }.orEmpty()
    if (remainingHashes.isNotEmpty()) {
        RxLogSectionHeader(stringResource(R.string.tools_rx_log_still_to_relay))
        if (resolved.isLoading) {
            LoadingRowsIndicator()
        } else {
            PreferenceHubCard {
                PathRepeaterHopRows(
                    hashes = remainingHashes,
                    resolveRepeater = { hash ->
                        resolveRxLogRepeater(hash, resolved, userLocation, place.unknownHopLabel)
                    },
                )
            }
        }
    }
}

@Composable
private fun TracePathSection(
    presentation: MessagePathPresentation,
    traceTargets: List<ByteArray>,
    selectedArrival: MessagePathArrival?,
    selectedID: Uuid?,
    onSelectID: (Uuid) -> Unit,
    place: RxLogDetailPlace,
    resolved: RxLogResolvedContacts,
) {
    val receiverName = place.localNodeName?.takeIf { it.isNotEmpty() } ?: place.youLabel
    val userLocation = place.currentLocation?.let { UserLocation(it.latitude, it.longitude) }
    RxLogSectionHeader(stringResource(R.string.tools_rx_log_path_section))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (presentation.arrivals.size > 1) {
            MessagePathArrivalCapsules(
                arrivals = presentation.arrivals,
                selectedID = selectedID,
                onSelect = onSelectID,
                showsHopCount = false,
            )
        }
        if (resolved.isLoading) {
            LoadingRowsIndicator()
        } else {
            PreferenceHubCard {
                PathRepeaterHopRows(
                    hashes = traceTargets,
                    resolveRepeater = { hash ->
                        resolveRxLogRepeater(hash, resolved, userLocation, place.unknownHopLabel)
                    },
                )
                PathHopRowContent(buildRxLogReceiverRow(receiverName, selectedArrival))
            }
        }
    }
}

@Composable
private fun LoadingRowsIndicator() {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator()
    }
}

@Composable
private fun PathUnavailableCard() {
    PreferenceHubCard {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = stringResource(R.string.chats_path_unavailable_title),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = stringResource(R.string.chats_path_unavailable_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun RxLogSectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .padding(horizontal = 16.dp)
            .padding(top = 12.dp, bottom = 4.dp)
            .semantics { heading() },
    )
}
