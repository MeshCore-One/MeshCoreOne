package one.meshcore.contact.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactListState
import one.meshcore.contact.NodeSegment
import one.meshcore.contact.NodeSortOrder
import one.meshcore.contact.UserLocation
import one.meshcore.contact.VContactIdentity
import one.meshcore.contact.WatchlistDirectory
import one.meshcore.contact.WatchlistFavoriteExplanation
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.contact.nodeListTimestamp
import one.meshcore.contact.publicKeyHex
import one.meshcore.contact.supportsWatchlist
import one.meshcore.core.resources.R
import one.meshcore.map.LocationAuthorizationStatus
import one.meshcore.map.isAuthorized
import one.meshcore.map.isDenied
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.ContactRef
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.AnnounceOnAppear
import one.meshcore.ui.AppRootTopBar
import one.meshcore.ui.AppSearchField
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.EmptyMessageColumn
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.ScrollingFilterChips
import one.meshcore.ui.expressiveListItem
import one.meshcore.ui.filterBarVisible
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.icons.favoriteToggleIcon
import one.meshcore.ui.menu.McActionSheet
import one.meshcore.ui.menu.McActionSheetDivider
import one.meshcore.ui.menu.McActionSheetItem
import one.meshcore.ui.menu.McFabDismissScrim
import one.meshcore.ui.menu.McFabMenu
import one.meshcore.ui.menu.McFabMenuItem
import one.meshcore.ui.menu.McMenuDivider
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.menu.McMenuRole
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.rememberMinuteTickSeconds
import one.meshcore.ui.selectedRowHighlight
import one.meshcore.ui.shouldAnnounceCachedData

@Immutable
data class ContactListScreenState(
    val isReady: Boolean,
    val nowSeconds: Long,
    val hashSize: Int,
    val selectedContactId: String? = null,
    val userLocation: UserLocation? = null,
    val selfPublicKey: ByteArray? = null,
    val locationStatus: LocationAuthorizationStatus? = null,
    val radioId: Uuid? = null,
    val watchlistHighlighted: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ContactListScreenState) return false
        return isReady == other.isReady &&
            nowSeconds == other.nowSeconds &&
            hashSize == other.hashSize &&
            selectedContactId == other.selectedContactId &&
            userLocation == other.userLocation &&
            selfPublicKey.contentEquals(other.selfPublicKey) &&
            locationStatus == other.locationStatus &&
            radioId == other.radioId &&
            watchlistHighlighted == other.watchlistHighlighted
    }

    override fun hashCode(): Int {
        var result = isReady.hashCode()
        result = 31 * result + nowSeconds.hashCode()
        result = 31 * result + hashSize
        result = 31 * result + (selectedContactId?.hashCode() ?: 0)
        result = 31 * result + (userLocation?.hashCode() ?: 0)
        result = 31 * result + (selfPublicKey?.contentHashCode() ?: 0)
        result = 31 * result + (locationStatus?.hashCode() ?: 0)
        result = 31 * result + (radioId?.hashCode() ?: 0)
        result = 31 * result + watchlistHighlighted.hashCode()
        return result
    }
}

data class ContactListScreenActions(
    val onContactTap: (ContactDto) -> Unit,
    val onSendMessage: (ContactDto) -> Unit = {},
    val onAddContact: () -> Unit = {},
    val onShareMyContact: () -> Unit = {},
    val onBlockedContacts: () -> Unit = {},
    val onDiscover: () -> Unit = {},
    val onRequestLocation: () -> Unit = {},
    val onRequestLocationPermission: () -> Unit = {},
    val onOpenAppSettings: () -> Unit = {},
    val onOpenWatchlist: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactListScreen(
    viewModel: ContactListScreenViewModel,
    screenState: ContactListScreenState,
    actions: ContactListScreenActions,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    // A committed add, remove, or delete must finish even if the screen closes or rotates mid-write.
    val commitScope = viewModel.viewModelScope
    val haptics = rememberAppHaptics()
    val state by viewModel.listState.collectAsStateWithLifecycle()
    val showLocationDeniedAlert by viewModel.showLocationDeniedAlert.collectAsStateWithLifecycle()
    val filtered = remember(state, screenState.nowSeconds) {
        viewModel.filteredContacts(state)
    }
    val syncContacts: () -> Unit = {
        scope.launch {
            viewModel.load(force = true)
            if (screenState.isReady) haptics.success()
        }
    }
    val vContactKey = remember(screenState.selfPublicKey) {
        screenState.selfPublicKey?.let { VContactIdentity.publicKey(it) }
    }

    LaunchedEffect(state.sortOrder, screenState.locationStatus) {
        if (state.sortOrder == NodeSortOrder.DISTANCE && screenState.locationStatus != null) {
            when {
                screenState.locationStatus.isAuthorized -> actions.onRequestLocation()
                screenState.locationStatus.isDenied -> viewModel.setShowLocationDeniedAlert(true)
                else -> actions.onRequestLocationPermission()
            }
        }
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    var fabExpanded by remember { mutableStateOf(false) }
    var contactToConfirmDelete by remember { mutableStateOf<ContactDto?>(null) }
    val layoutDirection = LocalLayoutDirection.current

    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            AppRootTopBar(
                title = stringResource(R.string.contacts_list_title),
                scrollBehavior = scrollBehavior,
                actions = {
                    NodesOverflowMenu(
                        sortOrder = state.sortOrder,
                        onSortSelect = viewModel::setSortOrder,
                        syncEnabled = !state.isSyncing,
                        onSync = syncContacts,
                        onBlockedContacts = actions.onBlockedContacts,
                    )
                },
            )
        },
        floatingActionButton = {
            NodesFabMenu(
                expanded = fabExpanded,
                onExpandedChange = { fabExpanded = it },
                enabled = screenState.isReady,
                onAddContact = actions.onAddContact,
                onShareMyContact = actions.onShareMyContact,
                onDiscover = actions.onDiscover,
            )
        },
    ) { innerPadding ->
        val searchPrompt = if (state.contacts.isNotEmpty()) {
            stringResource(R.string.contacts_list_search_prompt_with_count, state.contacts.size)
        } else {
            stringResource(R.string.contacts_list_search_prompt)
        }
        Box(Modifier.fillMaxSize()) {
            PullToRefreshBox(
                isRefreshing = state.isSyncing,
                onRefresh = syncContacts,
                modifier = Modifier
                    .padding(
                        start = innerPadding.calculateStartPadding(layoutDirection),
                        top = innerPadding.calculateTopPadding(),
                        end = innerPadding.calculateEndPadding(layoutDirection),
                    )
                    .fillMaxSize(),
            ) {
                ContactListBody(
                    state = ContactListBodyState(
                        list = state,
                        filtered = filtered,
                        searchPlaceholder = searchPrompt,
                        isReady = screenState.isReady,
                        nowSeconds = screenState.nowSeconds,
                        hashSize = screenState.hashSize,
                        userLocation = screenState.userLocation,
                        vContactKey = vContactKey,
                        selectedContactId = screenState.selectedContactId,
                        radioId = screenState.radioId,
                        watchlistHighlighted = screenState.watchlistHighlighted,
                        bottomContentPadding = innerPadding.calculateBottomPadding(),
                    ),
                    actions = ContactListBodyActions(
                        onSearchChange = viewModel::setSearchText,
                        onContactTap = actions.onContactTap,
                        onSendMessage = actions.onSendMessage,
                        onToggleFavorite = { contact -> commitScope.launch { viewModel.toggleFavorite(contact) } },
                        onToggleBlocked = { contact -> commitScope.launch { viewModel.toggleBlocked(contact) } },
                        onDelete = { contact -> contactToConfirmDelete = contact },
                        onSelectSegment = viewModel::setSegment,
                        onOpenWatchlist = actions.onOpenWatchlist,
                        onToggleWatchlist = { contact -> commitScope.launch { viewModel.toggleWatchlist(contact) } },
                    ),
                )
            }
            McFabDismissScrim(expanded = fabExpanded, onDismiss = { fabExpanded = false })
        }
    }

    state.error?.let { error ->
        AcknowledgedAlertDialog(
            title = error.title(),
            message = error.message(),
            confirmLabel = stringResource(R.string.contacts_common_ok),
            onDismiss = viewModel::clearError,
        )
    }

    if (showLocationDeniedAlert) {
        ConfirmAlertDialog(
            title = stringResource(R.string.contacts_list_location_unavailable),
            message = stringResource(R.string.contacts_list_distance_requires_location),
            confirmLabel = stringResource(R.string.contacts_list_open_settings),
            dismissLabel = stringResource(R.string.contacts_common_cancel),
            onConfirm = {
                viewModel.setShowLocationDeniedAlert(false)
                actions.onOpenAppSettings()
            },
            onDismiss = { viewModel.setShowLocationDeniedAlert(false) },
        )
    }

    contactToConfirmDelete?.let { pendingDelete ->
        val typeLabel = pendingDelete.contactType.kindLabel()
        ConfirmAlertDialog(
            title = stringResource(R.string.contacts_detail_alert_delete_title, typeLabel),
            message = stringResource(R.string.contacts_detail_alert_delete_message, pendingDelete.displayName),
            confirmLabel = stringResource(R.string.contacts_common_delete),
            dismissLabel = stringResource(R.string.contacts_common_cancel),
            onConfirm = {
                contactToConfirmDelete = null
                commitScope.launch { viewModel.deleteContact(pendingDelete) }
            },
            onDismiss = { contactToConfirmDelete = null },
            confirmColor = androidx.compose.material3.MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun NodesOverflowMenu(
    sortOrder: NodeSortOrder,
    onSortSelect: (NodeSortOrder) -> Unit,
    syncEnabled: Boolean,
    onSync: () -> Unit,
    onBlockedContacts: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val label = stringResource(R.string.contacts_list_options)
    Box {
        AppIconButton(
            icon = AppIcons.MoreVert,
            contentDescription = label,
            onClick = { expanded = true },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            McMenuItem(
                text = stringResource(R.string.contacts_list_sync_nodes),
                leadingIcon = AppIcons.Sync,
                enabled = syncEnabled,
                onClick = {
                    expanded = false
                    onSync()
                },
            )
            McMenuItem(
                text = stringResource(R.string.contacts_list_blocked_contacts),
                leadingIcon = AppIcons.FrontHand,
                onClick = {
                    expanded = false
                    onBlockedContacts()
                },
            )
            McMenuDivider()
            NodeSortMenuItems(
                sortOrder = sortOrder,
                onSortSelect = onSortSelect,
                onDismiss = { expanded = false },
            )
        }
    }
}

@Composable
private fun NodesFabMenu(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    enabled: Boolean,
    onAddContact: () -> Unit,
    onShareMyContact: () -> Unit,
    onDiscover: () -> Unit,
) {
    val label = stringResource(R.string.contacts_list_add_contact)
    McFabMenu(
        expandedContentDescription = label,
        collapsedIcon = AppIcons.Add,
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        items = listOf(
            McFabMenuItem(
                label = stringResource(R.string.contacts_list_add_contact),
                icon = AppIcons.PersonAdd,
                onClick = onAddContact,
            ),
            McFabMenuItem(
                label = stringResource(R.string.contacts_list_share_my_contact),
                icon = AppIcons.Share,
                enabled = enabled,
                onClick = onShareMyContact,
            ),
            McFabMenuItem(
                label = stringResource(R.string.contacts_list_discover),
                icon = AppIcons.Sensors,
                onClick = onDiscover,
            ),
        ),
    )
}

@Immutable
data class ContactListBodyState(
    val list: ContactListState,
    val filtered: List<ContactDto>,
    val searchPlaceholder: String,
    val isReady: Boolean,
    val nowSeconds: Long,
    val hashSize: Int,
    val userLocation: UserLocation?,
    val vContactKey: ByteArray?,
    val selectedContactId: String?,
    val radioId: Uuid? = null,
    val watchlistHighlighted: Boolean = false,
    val bottomContentPadding: Dp = 0.dp,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ContactListBodyState) return false
        return list == other.list &&
            filtered == other.filtered &&
            searchPlaceholder == other.searchPlaceholder &&
            isReady == other.isReady &&
            nowSeconds == other.nowSeconds &&
            hashSize == other.hashSize &&
            userLocation == other.userLocation &&
            vContactKey.contentEquals(other.vContactKey) &&
            selectedContactId == other.selectedContactId &&
            radioId == other.radioId &&
            watchlistHighlighted == other.watchlistHighlighted &&
            bottomContentPadding == other.bottomContentPadding
    }

    override fun hashCode(): Int {
        var result = list.hashCode()
        result = HASH_MULTIPLIER * result + filtered.hashCode()
        result = HASH_MULTIPLIER * result + searchPlaceholder.hashCode()
        result = HASH_MULTIPLIER * result + isReady.hashCode()
        result = HASH_MULTIPLIER * result + nowSeconds.hashCode()
        result = HASH_MULTIPLIER * result + hashSize
        result = HASH_MULTIPLIER * result + (userLocation?.hashCode() ?: 0)
        result = HASH_MULTIPLIER * result + (vContactKey?.contentHashCode() ?: 0)
        result = HASH_MULTIPLIER * result + (selectedContactId?.hashCode() ?: 0)
        result = HASH_MULTIPLIER * result + (radioId?.hashCode() ?: 0)
        result = HASH_MULTIPLIER * result + watchlistHighlighted.hashCode()
        result = HASH_MULTIPLIER * result + bottomContentPadding.hashCode()
        return result
    }

    private companion object {
        const val HASH_MULTIPLIER = 31
    }
}

internal data class ContactListBodyActions(
    val onSearchChange: (String) -> Unit,
    val onContactTap: (ContactDto) -> Unit,
    val onSendMessage: (ContactDto) -> Unit,
    val onToggleFavorite: (ContactDto) -> Unit,
    val onToggleBlocked: (ContactDto) -> Unit,
    val onDelete: (ContactDto) -> Unit,
    val onSelectSegment: (NodeSegment) -> Unit,
    val onOpenWatchlist: () -> Unit = {},
    val onToggleWatchlist: (ContactDto) -> Unit = {},
)

@Composable
internal fun ContactListBody(state: ContactListBodyState, actions: ContactListBodyActions) {
    val showWatchlist = state.list.hasLoadedOnce &&
        WatchlistDirectory.showsButton(
            searchText = state.list.searchText,
            contacts = state.list.contacts,
            radioID = state.radioId,
            pendingRemovalIds = state.list.pendingRemovalIds,
            vContactKey = state.vContactKey,
        )
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = state.bottomContentPadding + FAB_CLEARANCE),
    ) {
        item(key = "search", contentType = "search") {
            AppSearchField(
                value = state.list.searchText,
                onValueChange = actions.onSearchChange,
                placeholder = state.searchPlaceholder,
            )
        }
        if (filterBarVisible(state.list.isSearching)) {
            item(key = "segments", contentType = "segments") {
                ContactListSegmentPicker(
                    selected = state.list.segment,
                    isSearching = state.list.isSearching,
                    onSelect = actions.onSelectSegment,
                )
            }
        }
        if (showWatchlist) {
            watchlistEntry(selected = state.watchlistHighlighted, onClick = actions.onOpenWatchlist)
        }
        when {
            !state.list.hasLoadedOnce -> item(contentType = "loading") {
                Box(
                    modifier = Modifier.fillParentMaxWidth().padding(vertical = EMPTY_STATE_VERTICAL_PADDING),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
            state.filtered.isEmpty() -> item(contentType = "empty") {
                Box(
                    modifier = Modifier.fillParentMaxWidth().padding(vertical = EMPTY_STATE_VERTICAL_PADDING),
                    contentAlignment = Alignment.Center,
                ) {
                    ContactListEmptyState(
                        segment = state.list.segment,
                        searchText = state.list.searchText.takeIf { state.list.isSearching },
                    )
                }
            }
            else -> items(
                items = state.filtered,
                key = { contact -> contact.id.value },
                contentType = { "contact-row" },
            ) { contact ->
                val isSelected = contact.id.value == state.selectedContactId
                val isSelectable = state.selectedContactId != null
                Box(
                    modifier = expressiveListItem().selectedRowHighlight(
                        isSelected = isSelected,
                        selectable = isSelectable,
                    ),
                ) {
                    ContactRow(
                        contact = contact,
                        showTypeLabel = state.list.isSearching,
                        hashSize = state.hashSize,
                        isReady = state.isReady,
                        isTogglingFavorite = state.list.togglingFavoriteId == contact.id,
                        isDeletePending = state.list.isDeletePending(contact.id),
                        isDeleting = contact.id in state.list.deletingIds,
                        inboundHopCount = state.list.inboundHopByKey[contact.publicKeyHex],
                        nowSeconds = state.nowSeconds,
                        userLocation = state.userLocation,
                        allowDelete = !contact.isVirtualLocalCli &&
                            (
                                state.vContactKey == null ||
                                    !contact.publicKey.contentEquals(state.vContactKey)
                                ),
                        onTap = { actions.onContactTap(contact) },
                        onSendMessage = { actions.onSendMessage(contact) },
                        onToggleFavorite = { actions.onToggleFavorite(contact) },
                        onToggleBlocked = { actions.onToggleBlocked(contact) },
                        onDelete = { actions.onDelete(contact) },
                        onToggleWatchlist = { actions.onToggleWatchlist(contact) },
                        isSelected = isSelected,
                    )
                }
            }
        }
    }
}

private fun LazyListScope.watchlistEntry(selected: Boolean, onClick: () -> Unit) {
    item(key = WATCHLIST_ENTRY_KEY, contentType = "watchlist-entry") {
        WatchlistEntryRow(
            selected = selected,
            onClick = onClick,
            modifier = expressiveListItem(),
            selectable = selected,
        )
    }
}

private const val WATCHLIST_ENTRY_KEY = "watchlist-entry"

@Composable
private fun ContactListSegmentPicker(selected: NodeSegment, isSearching: Boolean, onSelect: (NodeSegment) -> Unit) {
    if (!filterBarVisible(isSearching)) return
    val pickerLabel = stringResource(R.string.contacts_segment_picker_label)
    ScrollingFilterChips(
        entries = NodeSegment.entries,
        selected = selected,
        spokenLabel = pickerLabel,
        onSelect = onSelect,
    ) { it.label() }
}

@Composable
private fun ContactListEmptyState(segment: NodeSegment, searchText: String?) {
    val icon: Int
    val title: String
    val description: String
    if (searchText != null) {
        icon = AppIcons.Search
        title = stringResource(R.string.contacts_list_empty_search_title)
        description = stringResource(R.string.contacts_list_empty_search_description, searchText)
    } else {
        when (segment) {
            NodeSegment.FAVORITES -> {
                icon = contactListEmptyIcon(segment)
                title = stringResource(R.string.contacts_list_empty_favorites_title)
                description = stringResource(R.string.contacts_list_empty_favorites_description)
            }
            NodeSegment.CONTACTS -> {
                icon = contactListEmptyIcon(segment)
                title = stringResource(R.string.contacts_list_empty_contacts_title)
                description = stringResource(R.string.contacts_list_empty_contacts_description)
            }
            NodeSegment.REPEATERS -> {
                icon = contactListEmptyIcon(segment)
                title = stringResource(R.string.contacts_list_empty_repeaters_title)
                description = stringResource(R.string.contacts_list_empty_repeaters_description)
            }
            NodeSegment.ROOMS -> {
                icon = contactListEmptyIcon(segment)
                title = stringResource(R.string.contacts_list_empty_rooms_title)
                description = stringResource(R.string.contacts_list_empty_rooms_description)
            }
            NodeSegment.SENSORS -> {
                icon = contactListEmptyIcon(segment)
                title = stringResource(R.string.contacts_list_empty_sensors_title)
                description = stringResource(R.string.contacts_list_empty_sensors_description)
            }
        }
    }

    EmptyMessageColumn(
        title = title,
        icon = icon,
        description = description,
        modifier = Modifier.padding(24.dp),
    )
}

@DrawableRes
internal fun contactListEmptyIcon(segment: NodeSegment): Int = when (segment) {
    NodeSegment.FAVORITES -> AppIcons.Star
    NodeSegment.CONTACTS -> AppIcons.Group
    NodeSegment.REPEATERS -> AppIcons.CellTower
    NodeSegment.ROOMS -> AppIcons.MeetingRoom
    NodeSegment.SENSORS -> AppIcons.Memory
}

private val FAB_CLEARANCE = 88.dp

private val EMPTY_STATE_VERTICAL_PADDING = 48.dp

@Composable
fun ContactListRoot(
    onContactTap: (contactId: String) -> Unit,
    onSendMessage: (contactId: String) -> Unit = {},
    onAddContact: () -> Unit = {},
    onShareMyContact: () -> Unit = {},
    showingWatchlist: Boolean = false,
    onDiscover: () -> Unit = {},
    onBlockedContacts: () -> Unit = {},
    onOpenWatchlist: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val viewModel: ContactListScreenViewModel = assistedMetroViewModel()
    val uiBridge = LocalActivityUiHost.current

    val state by viewModel.connectionState.collectAsStateWithLifecycle()
    val listState by viewModel.listState.collectAsStateWithLifecycle()
    val selfPublicKey by viewModel.selfPublicKeyFlow.collectAsStateWithLifecycle()
    val selectedContact by viewModel.selectedContactFlow.collectAsStateWithLifecycle()
    val locationStatus by viewModel.locationStatusFlow.collectAsStateWithLifecycle()
    val currentContactService = viewModel.currentContactService()
    val currentContactStore = viewModel.currentContactStore()
    val currentRadioId = viewModel.currentRadioId()
    val hashSize = viewModel.deviceHashSize()

    val nowSeconds by rememberMinuteTickSeconds()

    LaunchedEffect(viewModel, state, currentContactService, currentRadioId) { viewModel.load() }

    LaunchedEffect(viewModel, selectedContact, currentRadioId, currentContactService, currentContactStore) {
        when (val sel = selectedContact) {
            is ContactRef.ById -> admitSelectedContact(
                selectedId = sel.id.value,
                contacts = viewModel.listState.value.contacts,
                lookup = { id -> currentContactStore?.fetchContact(id) },
                admit = viewModel::admitIfAbsent,
            )
            is ContactRef.ByPublicKey -> {
                val radioId = currentRadioId
                val keyBytes = decodeHex(sel.publicKeyHex)
                if (radioId != null && keyBytes != null) {
                    currentContactStore?.fetchContact(radioId, keyBytes)?.let(viewModel::admitIfAbsent)
                }
            }
            null -> Unit
        }
    }

    val selectedContactId = when (val sel = selectedContact) {
        is ContactRef.ById -> sel.id.value
        is ContactRef.ByPublicKey -> listState.contacts.firstOrNull {
            it.publicKey.toUppercaseHex().equals(sel.publicKeyHex, ignoreCase = true)
        }?.id?.value
        null -> null
    }

    AnnounceOnAppear(
        announce = shouldAnnounceCachedData(state, currentRadioId != null),
        message = stringResource(R.string.contacts_list_offline_announcement),
    )

    ContactListScreen(
        viewModel = viewModel,
        screenState = ContactListScreenState(
            isReady = state.isReady,
            nowSeconds = nowSeconds,
            hashSize = hashSize,
            selectedContactId = selectedContactId,
            userLocation = viewModel.currentUserLocation(),
            selfPublicKey = selfPublicKey,
            locationStatus = locationStatus,
            radioId = currentRadioId,
            watchlistHighlighted = showingWatchlist && selectedContact == null,
        ),
        actions = ContactListScreenActions(
            onContactTap = { contact -> onContactTap(contact.id.value) },
            onSendMessage = { contact -> onSendMessage(contact.id.value) },
            onAddContact = onAddContact,
            onShareMyContact = onShareMyContact,
            onBlockedContacts = onBlockedContacts,
            onDiscover = onDiscover,
            onRequestLocation = viewModel::requestLocation,
            onRequestLocationPermission = viewModel::requestLocationPermission,
            onOpenAppSettings = uiBridge::openAppSettings,
            onOpenWatchlist = onOpenWatchlist,
        ),
        modifier = modifier,
    )
}

@Composable
fun ContactRow(
    contact: ContactDto,
    showTypeLabel: Boolean,
    hashSize: Int,
    isReady: Boolean,
    isTogglingFavorite: Boolean,
    isDeletePending: Boolean,
    isDeleting: Boolean = false,
    inboundHopCount: Int?,
    nowSeconds: Long,
    onTap: () -> Unit,
    onToggleFavorite: () -> Unit,
    onToggleBlocked: () -> Unit,
    onDelete: () -> Unit,
    onSendMessage: (() -> Unit)? = null,
    userLocation: UserLocation? = null,
    allowDelete: Boolean = !contact.isVirtualLocalCli,
    isVContact: Boolean = contact.isVirtualLocalCli || !allowDelete,
    onToggleWatchlist: (() -> Unit)? = null,
    isSelected: Boolean = false,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val haptics = rememberAppHaptics()
    val sendMessageLabel = stringResource(R.string.contacts_detail_send_message)
    val favoriteLabel =
        stringResource(
            if (contact.isFavorite) R.string.contacts_action_unfavorite else R.string.contacts_row_favorite,
        )
    val blockLabel =
        stringResource(if (contact.isBlocked) R.string.contacts_action_unblock else R.string.contacts_action_block)
    val watchlistLabel = stringResource(
        if (contact.isMyNode) {
            R.string.contacts_action_remove_from_watchlist
        } else {
            R.string.contacts_action_add_to_watchlist
        },
    )
    val deleteLabel = stringResource(R.string.contacts_common_delete)

    val canSendMessage = onSendMessage != null && contact.contactType == ContactType.CHAT && !contact.isBlocked
    val supportsWatchlist = contact.supportsWatchlist()
    val canToggleWatchlist = onToggleWatchlist != null && ((supportsWatchlist && !isVContact) || contact.isMyNode)
    val favoriteLocked = WatchlistFavoriteExplanation.locksFavorite(
        supportsWatchlist = supportsWatchlist,
        isMyNode = contact.isMyNode,
        isFavorite = contact.isFavorite,
        isVContact = isVContact,
    )
    val canBlock = contact.contactType == ContactType.CHAT && !contact.isVirtualLocalCli
    val canDelete = allowDelete && !contact.isVirtualLocalCli
    val accessibilityActions = remember(
        canSendMessage,
        canBlock,
        canDelete,
        isReady,
        contact.isMyNode,
        isTogglingFavorite,
        favoriteLocked,
        canToggleWatchlist,
        isDeletePending,
        sendMessageLabel,
        blockLabel,
        favoriteLabel,
        watchlistLabel,
        deleteLabel,
        onSendMessage,
        onToggleBlocked,
        onToggleFavorite,
        onToggleWatchlist,
        onDelete,
    ) {
        contactRowAccessibilityActions(
            canSendMessage = canSendMessage && isReady,
            canBlock = canBlock && isReady,
            canFavorite = isReady && !isTogglingFavorite && !favoriteLocked,
            canWatchlist = canToggleWatchlist && (contact.isMyNode || isReady),
            canDelete = canDelete && isReady && !isDeletePending,
            sendMessageLabel = sendMessageLabel,
            blockLabel = blockLabel,
            favoriteLabel = favoriteLabel,
            watchlistLabel = watchlistLabel,
            deleteLabel = deleteLabel,
            onSendMessage = onSendMessage,
            onToggleBlocked = onToggleBlocked,
            onToggleFavorite = onToggleFavorite,
            onToggleWatchlist = onToggleWatchlist,
            onDelete = onDelete,
        )
    }

    Box(
        Modifier.alpha(if (isDeleting) CONTACT_DELETING_ROW_ALPHA else 1f),
    ) {
        ContactRowContent(
            contact = contact,
            showTypeLabel = showTypeLabel,
            hashSize = hashSize,
            isTogglingFavorite = isTogglingFavorite,
            inboundHopCount = inboundHopCount,
            userLocation = userLocation,
            nowSeconds = nowSeconds,
            ageTimestamp = contact.nodeListTimestamp(nowSeconds),
            isSelected = isSelected,
            modifier = Modifier
                .combinedClickable(
                    enabled = !isDeleting,
                    onClick = onTap,
                    onLongClick = {
                        haptics.longPress()
                        menuOpen = true
                    },
                )
                .semantics {
                    if (accessibilityActions.isNotEmpty()) {
                        customActions = accessibilityActions
                    }
                },
        )

        ContextMenu(
            contact = contact,
            expanded = menuOpen,
            isReady = isReady,
            isTogglingFavorite = isTogglingFavorite,
            isDeletePending = isDeletePending,
            allowDelete = allowDelete,
            isVContact = isVContact,
            onDismiss = { menuOpen = false },
            onToggleFavorite = onToggleFavorite,
            onToggleBlocked = onToggleBlocked,
            onDelete = onDelete,
            onSendMessage = onSendMessage,
            onToggleWatchlist = onToggleWatchlist,
        )
    }
}

@Composable
private fun ContextMenu(
    contact: ContactDto,
    expanded: Boolean,
    isReady: Boolean,
    isTogglingFavorite: Boolean,
    isDeletePending: Boolean,
    allowDelete: Boolean,
    isVContact: Boolean,
    onDismiss: () -> Unit,
    onToggleFavorite: () -> Unit,
    onToggleBlocked: () -> Unit,
    onDelete: () -> Unit,
    onSendMessage: (() -> Unit)? = null,
    onToggleWatchlist: (() -> Unit)? = null,
) {
    if (!expanded) return
    val supportsWatchlist = contact.supportsWatchlist()
    val favoriteLocked = WatchlistFavoriteExplanation.locksFavorite(
        supportsWatchlist = supportsWatchlist,
        isMyNode = contact.isMyNode,
        isFavorite = contact.isFavorite,
        isVContact = isVContact,
    )
    val canToggleWatchlist = onToggleWatchlist != null && ((supportsWatchlist && !isVContact) || contact.isMyNode)
    val favoriteLabel = if (contact.isFavorite) {
        R.string.contacts_action_unfavorite
    } else {
        R.string.contacts_row_favorite
    }
    val favoriteIcon = favoriteToggleIcon(contact.isFavorite)
    val showSendMessage = onSendMessage != null && contact.contactType == ContactType.CHAT && !contact.isBlocked
    McActionSheet(onDismiss = onDismiss) {
        if (showSendMessage) {
            McActionSheetItem(
                text = stringResource(R.string.contacts_detail_send_message),
                leadingIcon = AppIcons.Chat,
                enabled = isReady,
                onClick = { onSendMessage() },
            )
        }
        if (contact.contactType == ContactType.CHAT && !contact.isVirtualLocalCli) {
            val blockLabel = if (contact.isBlocked) {
                R.string.contacts_action_unblock
            } else {
                R.string.contacts_action_block
            }
            McActionSheetItem(
                text = stringResource(blockLabel),
                leadingIcon = blockToggleIcon(contact.isBlocked),
                enabled = isReady,
                onClick = onToggleBlocked,
            )
        }
        McActionSheetItem(
            text = stringResource(favoriteLabel),
            leadingIcon = favoriteIcon,
            enabled = isReady && !isTogglingFavorite && !favoriteLocked,
            onClick = onToggleFavorite,
        )
        if (canToggleWatchlist) {
            val adding = !contact.isMyNode
            McActionSheetItem(
                text = stringResource(
                    if (adding) {
                        R.string.contacts_action_add_to_watchlist
                    } else {
                        R.string.contacts_action_remove_from_watchlist
                    },
                ),
                leadingIcon = if (adding) AppIcons.CellTower else AppIcons.CellTowerOff,
                enabled = !adding || isReady,
                onClick = onToggleWatchlist,
            )
        }
        if (allowDelete && !contact.isVirtualLocalCli) {
            McActionSheetDivider()
            McActionSheetItem(
                text = stringResource(R.string.contacts_common_delete),
                leadingIcon = AppIcons.Delete,
                role = McMenuRole.Destructive,
                enabled = isReady && !isDeletePending,
                onClick = onDelete,
            )
        }
    }
}

private const val CONTACT_DELETING_ROW_ALPHA = 0.5f

@Suppress("LongParameterList")
private fun contactRowAccessibilityActions(
    canSendMessage: Boolean,
    canBlock: Boolean,
    canFavorite: Boolean,
    canWatchlist: Boolean,
    canDelete: Boolean,
    sendMessageLabel: String,
    blockLabel: String,
    favoriteLabel: String,
    watchlistLabel: String,
    deleteLabel: String,
    onSendMessage: (() -> Unit)?,
    onToggleBlocked: () -> Unit,
    onToggleFavorite: () -> Unit,
    onToggleWatchlist: (() -> Unit)?,
    onDelete: () -> Unit,
): List<CustomAccessibilityAction> = buildList {
    if (canSendMessage && onSendMessage != null) {
        add(
            CustomAccessibilityAction(sendMessageLabel) {
                onSendMessage()
                true
            },
        )
    }
    if (canBlock) {
        add(
            CustomAccessibilityAction(blockLabel) {
                onToggleBlocked()
                true
            },
        )
    }
    if (canFavorite) {
        add(
            CustomAccessibilityAction(favoriteLabel) {
                onToggleFavorite()
                true
            },
        )
    }
    if (canWatchlist && onToggleWatchlist != null) {
        add(
            CustomAccessibilityAction(watchlistLabel) {
                onToggleWatchlist()
                true
            },
        )
    }
    if (canDelete) {
        add(
            CustomAccessibilityAction(deleteLabel) {
                onDelete()
                true
            },
        )
    }
}
