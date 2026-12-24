package one.meshcore.contact.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import one.meshcore.avatar.AvatarCategory
import one.meshcore.contact.AddContactError
import one.meshcore.contact.DiscoverSegment
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.NodeSortOrder
import one.meshcore.contact.UserLocation
import one.meshcore.contact.discoveryHopLabel
import one.meshcore.contact.distanceMeters
import one.meshcore.contact.filterDiscoveredNodes
import one.meshcore.contact.formatDiscoveryPath
import one.meshcore.contact.hasLocation
import one.meshcore.contact.pathNodesHex
import one.meshcore.contact.relativeAgeLabel
import one.meshcore.contact.routeKind
import one.meshcore.contact.showsDiscoveryPathIcon
import one.meshcore.contact.sortDiscoveredNodes
import one.meshcore.core.resources.R
import one.meshcore.map.ui.rememberSnrBadgeFormatter
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.prefs.PreferencesStore
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.AppSearchField
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.FilterChipRowHorizontalPadding
import one.meshcore.ui.IconLeadEmptyColumn
import one.meshcore.ui.ScrollingFilterChips
import one.meshcore.ui.expressiveListItem
import one.meshcore.ui.filterBarVisible
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McActionSheet
import one.meshcore.ui.menu.McActionSheetItem
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.menu.McMenuRole
import one.meshcore.ui.rememberAccessibilityAnnouncer
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalMaterial3Api::class, ExperimentalTime::class)
@Composable
fun DiscoveryScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val viewModel: DiscoveryViewModel = assistedMetroViewModel()
    // A committed add, remove, or delete must finish even if the screen closes or rotates mid-write.
    val commitScope = viewModel.viewModelScope
    val contactErrorText = rememberContactServiceErrorText()

    val currentStore = viewModel.currentStore()
    val currentContactService = viewModel.currentContactService()
    val currentRadioId = viewModel.currentRadioId()
    val listInvalidations = viewModel.listInvalidations
    val state by viewModel.state.collectAsStateWithLifecycle()
    val showClearConfirm by viewModel.showClearConfirm.collectAsStateWithLifecycle()
    val announcer = rememberAccessibilityAnnouncer()
    val searchingAllTypes = stringResource(R.string.contacts_discovery_searching_all_types)
    val clearedAllNodes = stringResource(R.string.contacts_discovery_cleared_all_nodes)
    val nowSeconds = remember { Clock.System.now().epochSeconds }
    val filtered = viewModel.filteredNodes(state)

    LaunchedEffect(viewModel, currentStore, currentContactService, currentRadioId, listInvalidations) {
        viewModel.load()
        viewModel.startObserving()
        viewModel.bindListInvalidations()
        viewModel.bindServiceEvents()
    }

    val errorTitle = stringResource(R.string.contacts_common_error)
    val loadFailedMessage = stringResource(R.string.contacts_common_error_occurred)
    val visibleError = state.addError?.message()
        ?: state.addFailure?.let { "$errorTitle: ${contactErrorText(it)}" }
        ?: if (state.loadFailed) loadFailedMessage else null
    if (visibleError != null) {
        AcknowledgedAlertDialog(
            title = errorTitle,
            message = visibleError,
            confirmLabel = stringResource(R.string.contacts_common_ok),
            onDismiss = viewModel::clearError,
        )
    }

    if (showClearConfirm) {
        ConfirmAlertDialog(
            title = stringResource(R.string.contacts_discovery_clear_title),
            message = stringResource(R.string.contacts_discovery_clear_message),
            confirmLabel = stringResource(R.string.contacts_discovery_clear_confirm),
            dismissLabel = stringResource(R.string.contacts_common_cancel),
            onConfirm = {
                viewModel.setShowClearConfirm(false)
                commitScope.launch {
                    viewModel.clearAll()
                    announcer.announce(clearedAllNodes)
                }
            },
            onDismiss = { viewModel.setShowClearConfirm(false) },
        )
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            AppNestedTopBar(
                title = stringResource(R.string.contacts_discovery_title),
                onBack = onBack,
                scrollBehavior = scrollBehavior,
                actions = {
                    DiscoverySortMenu(sortOrder = state.sortOrder, onSortSelect = viewModel::setSortOrder)
                    DiscoveryMoreMenu(
                        isEmpty = state.nodes.isEmpty(),
                        onClear = { viewModel.setShowClearConfirm(true) },
                    )
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            AppSearchField(
                value = state.searchText,
                onValueChange = { next ->
                    val previous = state.searchText
                    viewModel.setSearchText(next)
                    if (previous.isEmpty() && next.isNotEmpty()) {
                        announcer.announce(searchingAllTypes)
                    }
                },
                placeholder = stringResource(R.string.contacts_discovery_search_prompt),
            )
            SegmentRow(
                selected = state.segment,
                isSearching = state.isSearching,
                onSelect = viewModel::setSegment,
            )
            LazyColumn(modifier = Modifier.weight(1f).fillMaxSize()) {
                when (discoveryListPhase(state, filtered.size)) {
                    DiscoveryListPhase.LOADING -> item(contentType = "loading") {
                        Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }
                    DiscoveryListPhase.EMPTY -> item(contentType = "empty") {
                        EmptyBlock(
                            title = stringResource(R.string.contacts_discovery_empty_title),
                            description = stringResource(R.string.contacts_discovery_empty_description),
                            icon = discoveryEmptyIcon(isSearch = false),
                            modifier = Modifier.fillParentMaxSize(),
                        )
                    }
                    DiscoveryListPhase.SEARCH_EMPTY -> item(contentType = "search-empty") {
                        EmptyBlock(
                            title = stringResource(R.string.contacts_discovery_empty_search_title),
                            description = stringResource(
                                R.string.contacts_discovery_empty_search_description,
                                state.searchText,
                            ),
                            icon = discoveryEmptyIcon(isSearch = true),
                            modifier = Modifier.fillParentMaxSize(),
                        )
                    }
                    DiscoveryListPhase.ROWS -> items(
                        items = filtered,
                        key = { it.id.value },
                        contentType = { "discovery-row" },
                    ) { node ->
                        DiscoveryRow(
                            node = node,
                            isAdded = state.isAdded(node),
                            isAdding = state.addingNodeId == node.id,
                            nowSeconds = nowSeconds,
                            userLocation = viewModel.currentUserLocation(),
                            onAdd = { commitScope.launch { viewModel.addNode(node) } },
                            onDelete = { commitScope.launch { viewModel.deleteNode(node) } },
                            modifier = expressiveListItem(),
                        )
                    }
                }
            }
        }
    }
}

interface DiscoveryQueryControls {
    fun filteredNodes(state: DiscoveryState): List<DiscoveredNodeRecord>

    fun setSortOrder(order: NodeSortOrder)

    fun setSegment(segment: DiscoverSegment)

    fun setSearchText(text: String)
}

class DiscoveryQueryEditor internal constructor(
    private val scope: CoroutineScope,
    private val userLocation: () -> UserLocation?,
    private val sortOrderStore: PreferencesStore?,
) : DiscoveryQueryControls {
    val state = MutableStateFlow(DiscoveryState())

    init {
        sortOrderStore?.let { store ->
            scope.launch {
                store.getString(NodeSortOrder.DISCOVERY_SORT_ORDER_PREFERENCE_KEY)?.let { raw ->
                    state.update { it.copy(sortOrder = NodeSortOrder.fromRaw(raw)) }
                }
            }
        }
    }

    override fun filteredNodes(state: DiscoveryState): List<DiscoveredNodeRecord> {
        val filtered = filterDiscoveredNodes(state.nodes, state.segment, state.searchText)
        return sortDiscoveredNodes(filtered, state.sortOrder, userLocation())
    }

    override fun setSortOrder(order: NodeSortOrder) {
        state.update { it.copy(sortOrder = order) }
        sortOrderStore?.let { store ->
            scope.launch { store.putString(NodeSortOrder.DISCOVERY_SORT_ORDER_PREFERENCE_KEY, order.raw) }
        }
    }

    override fun setSegment(segment: DiscoverSegment) {
        state.update { it.copy(segment = segment) }
    }

    override fun setSearchText(text: String) {
        state.update { it.copy(searchText = text) }
    }
}

@Immutable
data class DiscoveryState(
    val nodes: List<DiscoveredNodeRecord> = emptyList(),
    val addedPublicKeyHexes: Set<String> = emptySet(),
    val segment: DiscoverSegment = DiscoverSegment.ALL,
    val searchText: String = "",
    val sortOrder: NodeSortOrder = NodeSortOrder.LAST_HEARD,
    val isLoading: Boolean = false,
    val hasLoadedOnce: Boolean = false,
    val loadFailed: Boolean = false,
    val addError: AddContactError? = null,
    val addFailure: Throwable? = null,
    val addingNodeId: Uuid? = null,
) {
    fun isAdded(node: DiscoveredNodeRecord): Boolean = node.publicKey.toUppercaseHex() in addedPublicKeyHexes

    val isSearching: Boolean get() = searchText.isNotEmpty()
}

enum class DiscoveryListPhase { LOADING, EMPTY, SEARCH_EMPTY, ROWS }

fun discoveryListPhase(state: DiscoveryState, filteredCount: Int): DiscoveryListPhase = when {
    !state.hasLoadedOnce -> DiscoveryListPhase.LOADING
    filteredCount > 0 -> DiscoveryListPhase.ROWS
    state.searchText.isNotEmpty() -> DiscoveryListPhase.SEARCH_EMPTY
    else -> DiscoveryListPhase.EMPTY
}

@Composable
internal fun SegmentRow(selected: DiscoverSegment, isSearching: Boolean, onSelect: (DiscoverSegment) -> Unit) {
    if (!filterBarVisible(isSearching)) return
    val pickerLabel = stringResource(R.string.contacts_discovery_segment_picker_label)
    ScrollingFilterChips(
        entries = DiscoverSegment.entries,
        selected = selected,
        spokenLabel = pickerLabel,
        onSelect = onSelect,
        contentPadding = PaddingValues(
            horizontal = FilterChipRowHorizontalPadding,
            vertical = DISCOVERY_SEGMENT_VERTICAL_PADDING,
        ),
    ) { segmentLabel(it) }
}

@Composable
private fun segmentLabel(segment: DiscoverSegment): String = when (segment) {
    DiscoverSegment.ALL -> stringResource(R.string.contacts_discovery_segment_all)
    DiscoverSegment.CONTACTS -> stringResource(R.string.contacts_discovery_segment_contacts)
    DiscoverSegment.REPEATERS -> stringResource(R.string.contacts_discovery_segment_repeaters)
    DiscoverSegment.ROOMS -> stringResource(R.string.contacts_discovery_segment_rooms)
    DiscoverSegment.SENSORS -> stringResource(R.string.contacts_discovery_segment_sensors)
}

@Composable
internal fun DiscoverySortMenu(sortOrder: NodeSortOrder, onSortSelect: (NodeSortOrder) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val label = stringResource(R.string.contacts_discovery_sort_menu)
    Box {
        val sortHint = stringResource(R.string.contacts_discovery_sort_menu_hint)
        AppIconButton(
            icon = AppIcons.Sort,
            contentDescription = label,
            onClick = { expanded = true },
            modifier = Modifier.semantics { stateDescription = sortHint },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            NodeSortMenuItems(
                sortOrder = sortOrder,
                onSortSelect = onSortSelect,
                onDismiss = { expanded = false },
            )
        }
    }
}

@Composable
internal fun DiscoveryMoreMenu(isEmpty: Boolean, onClear: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val label = stringResource(discoveryMoreMenuLabelRes())
    Box {
        AppIconButton(
            icon = DISCOVERY_MORE_MENU_ICON,
            contentDescription = label,
            onClick = { expanded = true },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            McMenuItem(
                text = stringResource(R.string.contacts_discovery_clear),
                leadingIcon = AppIcons.Delete,
                role = McMenuRole.Destructive,
                enabled = !isEmpty,
                onClick = {
                    expanded = false
                    onClear()
                },
            )
        }
    }
}

internal fun discoveryMoreMenuLabelRes() = R.string.contacts_discovery_menu

internal val DISCOVERY_MORE_MENU_ICON get() = AppIcons.MoreVert

@Composable
internal fun DiscoveryRow(
    node: DiscoveredNodeRecord,
    isAdded: Boolean,
    isAdding: Boolean,
    nowSeconds: Long,
    userLocation: UserLocation?,
    onAdd: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box(modifier) {
        ListItem(
            modifier = Modifier.fillMaxWidth(),
            leadingContent = { DiscoveryAvatar(node) },
            supportingContent = {
                DiscoveryRowSecondaryLines(node, userLocation, nowSeconds)
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DiscoveryAddTrailing(isAdded = isAdded, isAdding = isAdding, onAdd = onAdd)
                    AppIconButton(
                        icon = DISCOVERY_MORE_MENU_ICON,
                        contentDescription = stringResource(R.string.android_overflow_menu),
                        onClick = { menuOpen = true },
                    )
                }
            },
        ) {
            Text(
                discoveryHeadlineText(
                    name = node.name,
                    unknownLabel = stringResource(R.string.tools_node_discovery_unknown_node),
                    publicKey = node.publicKey,
                ),
            )
        }

        if (menuOpen) {
            McActionSheet(onDismiss = { menuOpen = false }) {
                McActionSheetItem(
                    text = stringResource(R.string.contacts_discovery_remove),
                    leadingIcon = AppIcons.Delete,
                    role = McMenuRole.Destructive,
                    onClick = onDelete,
                )
            }
        }
    }
}

@Composable
private fun DiscoveryAvatar(node: DiscoveredNodeRecord) {
    when (node.contactType) {
        ContactType.CHAT -> ContactAvatar(node.name, CONTACT_ROW_AVATAR_SIZE)
        ContactType.REPEATER -> NodeAvatar(AvatarCategory.REPEATER, CONTACT_ROW_AVATAR_SIZE)
        ContactType.ROOM -> NodeAvatar(AvatarCategory.ROOM, CONTACT_ROW_AVATAR_SIZE)
        ContactType.SENSOR -> SensorAvatar(CONTACT_ROW_AVATAR_SIZE)
    }
}

@Composable
private fun DiscoveryRowSecondaryLines(node: DiscoveredNodeRecord, userLocation: UserLocation?, nowSeconds: Long) {
    Column {
        Text(
            text = node.publicKey.toUppercaseHex(),
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
        Text(
            text = relativeAgeLabel(node.lastHeardEpochSeconds, nowSeconds),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = node.contactType.kindLabel(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(
                painter = painterResource(AppIcons.Route),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(ROW_LOCATION_ICON_SIZE),
            )
            Text(
                text = node.routeKind.discoveryHopLabel() ?: node.routeKind.label(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val pathNodes = node.pathNodesHex
            if (node.showsDiscoveryPathIcon) {
                Icon(
                    painter = painterResource(AppIcons.Timeline),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(ROW_LOCATION_ICON_SIZE),
                )
                Text(
                    text = formatDiscoveryPath(pathNodes),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
            }
            if (node.hasLocation) {
                Icon(
                    painter = painterResource(AppIcons.LocationOn),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(ROW_LOCATION_ICON_SIZE),
                )
                val distanceMeters = userLocation?.let(node::distanceMeters)
                if (distanceMeters != null) {
                    Text(
                        text = stringResource(
                            R.string.contacts_row_away,
                            rememberSnrBadgeFormatter().formatDistance(distanceMeters),
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun EmptyBlock(title: String, description: String, @DrawableRes icon: Int, modifier: Modifier = Modifier) {
    IconLeadEmptyColumn(
        title = title,
        description = description,
        icon = icon,
        modifier = modifier.padding(24.dp),
    )
}

private val DISCOVERY_SEGMENT_VERTICAL_PADDING = 4.dp
private val ROW_LOCATION_ICON_SIZE = 16.dp
