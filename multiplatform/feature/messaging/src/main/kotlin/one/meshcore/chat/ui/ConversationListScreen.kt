package one.meshcore.chat.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import kotlinx.coroutines.launch
import one.meshcore.avatar.AvatarCategory
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.channel.displayName
import one.meshcore.channel.ui.ChannelAvatar
import one.meshcore.chat.ChatFilter
import one.meshcore.chat.Conversation
import one.meshcore.chat.ConversationListState
import one.meshcore.chat.ConversationSection
import one.meshcore.chat.GlobalMessageSearchHit
import one.meshcore.chat.conversationSections
import one.meshcore.chat.matchesChatRoute
import one.meshcore.contact.ContactService
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.contact.ui.ContactAvatar
import one.meshcore.contact.ui.NodeAvatar
import one.meshcore.contact.ui.kindLabel
import one.meshcore.core.resources.R
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.navigation.ChatRoute
import one.meshcore.ui.AnnounceOnAppear
import one.meshcore.ui.AppRootTopBar
import one.meshcore.ui.AppSearchField
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.EmptyMessageColumn
import one.meshcore.ui.ScrollingFilterChips
import one.meshcore.ui.expressiveListItem
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McActionSheet
import one.meshcore.ui.menu.McActionSheetDivider
import one.meshcore.ui.menu.McActionSheetItem
import one.meshcore.ui.menu.McFabDismissScrim
import one.meshcore.ui.menu.McFabMenu
import one.meshcore.ui.menu.McFabMenuItem
import one.meshcore.ui.menu.McMenuRole
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.rememberMinuteTickSeconds
import one.meshcore.ui.shouldAnnounceCachedData
import one.meshcore.ui.tint

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationListScreen(
    screenViewModel: ConversationListScreenViewModel,
    newChatServiceOwner: ContactService?,
    newChatRadioId: Uuid?,
    isReady: Boolean,
    nowSeconds: Long,
    onConversationTap: (Conversation) -> Unit,
    onStartChat: (ContactDto) -> Unit,
    modifier: Modifier = Modifier,
    selectedRoute: ChatRoute? = null,
    onNewChannel: () -> Unit = {},
    onConversationDeleted: (Conversation) -> Unit = {},
    onSelectSearchHit: (GlobalMessageSearchHit, List<String>, List<Conversation>) -> Unit = { _, _, _ -> },
) {
    val commitScope = screenViewModel.viewModelScope
    val state by screenViewModel.state.collectAsStateWithLifecycle()
    val globalSearchState by screenViewModel.globalSearchState.collectAsStateWithLifecycle()
    val newChatState by screenViewModel.newChatState.collectAsStateWithLifecycle()
    val unnamedTemplate = stringResource(R.string.chats_channel_default_name)
    val unnamedChannelName = remember(unnamedTemplate) {
        { index: Int -> formatTemplate(unnamedTemplate, listOf(index)) }
    }
    val pinned = remember(state, unnamedTemplate) { screenViewModel.filteredPinned(state, unnamedChannelName) }
    val others = remember(state, unnamedTemplate) { screenViewModel.filteredOthers(state, unnamedChannelName) }
    val showNewChat by screenViewModel.showNewChat.collectAsStateWithLifecycle()
    var conversationToConfirmDelete by remember { mutableStateOf<Conversation?>(null) }
    var fabExpanded by remember { mutableStateOf(false) }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            AppRootTopBar(
                title = stringResource(R.string.chats_title),
                scrollBehavior = scrollBehavior,
            )
        },
        floatingActionButton = {
            ComposeFabMenu(
                expanded = fabExpanded,
                onExpandedChange = { fabExpanded = it },
                onNewChat = { screenViewModel.setShowNewChat(true) },
                onNewChannel = onNewChannel,
            )
        },
    ) { innerPadding ->
        Box(Modifier.fillMaxSize()) {
            ListBody(
                innerPadding = innerPadding,
                searchText = state.searchText,
                onSearchChange = screenViewModel::setSearchText,
                searchPlaceholder = stringResource(R.string.chats_search_placeholder),
                filter = state.filter,
                isSearching = state.isSearching,
                onSelectFilter = screenViewModel::setFilter,
                state = state,
                pinned = pinned,
                others = others,
                isReady = isReady,
                nowSeconds = nowSeconds,
                selectedRoute = selectedRoute,
                onConversationTap = onConversationTap,
                onClearFilter = { screenViewModel.setFilter(ChatFilter.ALL) },
                onDelete = { conversation ->
                    conversationToConfirmDelete = conversation
                },
                onToggleMentionsOnly = { conversation ->
                    commitScope.launch { screenViewModel.toggleMentionsOnly(conversation) }
                },
                onToggleMute = { conversation -> commitScope.launch { screenViewModel.toggleMute(conversation) } },
                onTogglePinned = { conversation -> commitScope.launch { screenViewModel.togglePinned(conversation) } },
                onSetReadState = { conversation -> commitScope.launch { screenViewModel.setReadState(conversation) } },
                globalSearchState = globalSearchState,
                onRetryGlobalSearch = screenViewModel::retryGlobalSearch,
                onSelectMessageHit = { hit ->
                    onSelectSearchHit(hit, globalSearchState.queryTokens, state.snapshot.all)
                },
            )
            McFabDismissScrim(expanded = fabExpanded, onDismiss = { fabExpanded = false })
        }
    }

    conversationToConfirmDelete?.let { conversation ->
        val dismissDelete = { conversationToConfirmDelete = null }
        val confirmDelete: () -> Unit = {
            conversationToConfirmDelete = null
            commitScope.launch { deleteAndNotify(screenViewModel, conversation, onConversationDeleted) }
        }
        when (conversation) {
            is Conversation.Room -> LeaveRoomConfirmationDialog(
                onDismiss = dismissDelete,
                onConfirm = confirmDelete,
            )
            is Conversation.Channel -> ConfirmAlertDialog(
                title = stringResource(R.string.chats_channel_info_delete_confirm_title),
                message = stringResource(R.string.chats_channel_info_delete_confirm_message),
                confirmLabel = stringResource(R.string.chats_action_delete),
                dismissLabel = stringResource(R.string.chats_common_cancel),
                onConfirm = confirmDelete,
                onDismiss = dismissDelete,
                confirmColor = MaterialTheme.colorScheme.error,
            )
            is Conversation.Direct -> ConfirmAlertDialog(
                title = stringResource(
                    R.string.contacts_detail_alert_delete_title,
                    conversation.contact.contactType.kindLabel(),
                ),
                message = stringResource(
                    R.string.contacts_detail_alert_delete_message,
                    conversation.contact.displayName,
                ),
                confirmLabel = stringResource(R.string.chats_action_delete),
                dismissLabel = stringResource(R.string.chats_common_cancel),
                onConfirm = confirmDelete,
                onDismiss = dismissDelete,
                confirmColor = MaterialTheme.colorScheme.error,
            )
        }
    }

    val chatErrorMessages = rememberChatErrorMessages()
    val visibleError = state.errorMessage ?: state.error?.resolve(chatErrorMessages)
    visibleError?.let { message ->
        ThreadErrorDialog(message = message, onDismiss = screenViewModel::clearError)
    }

    state.channelDeleteFailure?.let { failure ->
        ConfirmAlertDialog(
            title = stringResource(R.string.chats_channel_info_delete_failed_title),
            message = failure.error?.resolve(chatErrorMessages) ?: failure.message,
            confirmLabel = stringResource(R.string.localizable_common_try_again),
            dismissLabel = stringResource(R.string.chats_common_ok),
            onConfirm = {
                screenViewModel.clearChannelDeleteFailure()
                commitScope.launch {
                    deleteAndNotify(
                        screenViewModel,
                        Conversation.Channel(failure.channel),
                        onConversationDeleted,
                    )
                }
            },
            onDismiss = screenViewModel::clearChannelDeleteFailure,
        )
    }

    if (showNewChat) {
        NewChatSheet(
            state = newChatState,
            onLoad = { screenViewModel.loadNewChatContacts() },
            serviceOwner = newChatServiceOwner,
            radioId = newChatRadioId,
            onSelect = { contact ->
                screenViewModel.setShowNewChat(false)
                onStartChat(contact)
            },
            onDismiss = { screenViewModel.setShowNewChat(false) },
            onSearchTextChange = screenViewModel::setNewChatSearchText,
        )
    }
}

@Composable
private fun LeaveRoomConfirmationDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    ConfirmAlertDialog(
        title = stringResource(R.string.chats_alert_leave_room_title),
        message = stringResource(R.string.chats_alert_leave_room_message),
        confirmLabel = stringResource(R.string.chats_alert_leave_room_confirm),
        dismissLabel = stringResource(R.string.chats_common_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        confirmColor = MaterialTheme.colorScheme.error,
    )
}

@Composable
private fun ComposeFabMenu(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onNewChat: () -> Unit,
    onNewChannel: () -> Unit,
) {
    val label = stringResource(R.string.chats_compose_new_message)
    McFabMenu(
        expandedContentDescription = label,
        collapsedIcon = AppIcons.Edit,
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        items = listOf(
            McFabMenuItem(
                label = stringResource(R.string.chats_compose_new_chat),
                icon = AppIcons.Chat,
                onClick = onNewChat,
            ),
            McFabMenuItem(
                label = stringResource(R.string.chats_compose_new_channel),
                icon = AppIcons.Tag,
                onClick = onNewChannel,
            ),
        ),
    )
}

private suspend fun deleteAndNotify(
    viewModel: ConversationListScreenViewModel,
    conversation: Conversation,
    onConversationDeleted: (Conversation) -> Unit,
) {
    if (viewModel.deleteConversation(conversation)) {
        onConversationDeleted(conversation)
    }
}

@Composable
fun ConversationListRoot(
    onConversationTap: (Conversation) -> Unit,
    onStartNewChat: (ContactDto) -> Unit = { contact -> onConversationTap(Conversation.Direct(contact)) },
    selectedRoute: ChatRoute? = null,
    onNewChannel: () -> Unit = {},
    onConversationDeleted: (Conversation) -> Unit = {},
    onSnapshotRefreshed: (List<Conversation>, Set<Uuid>?) -> Unit = { _, _ -> },
    onSelectSearchHit: (GlobalMessageSearchHit, List<String>, List<Conversation>) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier,
) {
    val viewModel: ConversationListScreenViewModel = assistedMetroViewModel()
    val scope = rememberCoroutineScope()
    val state by viewModel.connectionState.collectAsStateWithLifecycle()

    val currentContactService = viewModel.currentContactService()
    val currentRadioId = viewModel.currentRadioId()
    val listState by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(listState.snapshotGeneration, listState.hasLoadedOnce, listState.retainingDirectContactIDs) {
        if (listState.hasLoadedOnce) {
            onSnapshotRefreshed(listState.snapshot.all, listState.retainingDirectContactIDs)
        }
    }

    val nowSeconds by rememberMinuteTickSeconds()

    AnnounceOnAppear(
        announce = shouldAnnounceCachedData(state, currentRadioId != null),
        message = stringResource(R.string.chats_accessibility_offline_announcement),
    )

    ConversationListScreen(
        screenViewModel = viewModel,
        newChatServiceOwner = currentContactService,
        newChatRadioId = currentRadioId,
        isReady = state.isReady,
        nowSeconds = nowSeconds,
        onConversationTap = { conversation ->
            scope.launch { viewModel.prefetchConversation(conversation) }
            onConversationTap(conversation)
        },
        onStartChat = onStartNewChat,
        modifier = modifier,
        selectedRoute = selectedRoute,
        onNewChannel = onNewChannel,
        onConversationDeleted = onConversationDeleted,
        onSelectSearchHit = onSelectSearchHit,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterRow(selected: ChatFilter, isSearching: Boolean, onSelect: (ChatFilter) -> Unit) {
    val filterTitle = stringResource(R.string.chats_filter_title)
    val entries = if (isSearching) ChatFilter.searchScopes else ChatFilter.entries
    val effectiveSelected = if (isSearching && selected == ChatFilter.UNREAD) ChatFilter.ALL else selected
    ScrollingFilterChips(
        entries = entries,
        selected = effectiveSelected,
        spokenLabel = filterTitle,
        onSelect = onSelect,
    ) { stringResource(it.labelResource()) }
}

@Composable
internal fun ListBody(
    searchText: String,
    onSearchChange: (String) -> Unit,
    searchPlaceholder: String,
    filter: ChatFilter,
    isSearching: Boolean,
    onSelectFilter: (ChatFilter) -> Unit,
    state: ConversationListState,
    pinned: List<Conversation>,
    others: List<Conversation>,
    isReady: Boolean,
    nowSeconds: Long,
    selectedRoute: ChatRoute?,
    onConversationTap: (Conversation) -> Unit,
    onClearFilter: () -> Unit,
    onDelete: (Conversation) -> Unit,
    onToggleMentionsOnly: (Conversation) -> Unit,
    onToggleMute: (Conversation) -> Unit,
    onTogglePinned: (Conversation) -> Unit,
    onSetReadState: (Conversation) -> Unit,
    modifier: Modifier = Modifier,
    innerPadding: PaddingValues = PaddingValues(),
    globalSearchState: GlobalChatSearchUiState = GlobalChatSearchUiState(),
    onRetryGlobalSearch: () -> Unit = {},
    onSelectMessageHit: (GlobalMessageSearchHit) -> Unit = {},
) {
    val sections = remember(pinned, others) { conversationSections(pinned, others) }
    var expandedSearchConversations by remember { mutableStateOf(false) }
    LaunchedEffect(searchText) {
        expandedSearchConversations = false
    }
    val scopedSearchConversations = remember(pinned, others, filter) {
        (pinned + others).filter { filter.matchesConversationKind(it) }
    }
    val layoutDirection = LocalLayoutDirection.current
    LazyColumn(
        modifier = modifier.fillMaxSize().testTag(CONVERSATION_LIST_TEST_TAG),
        contentPadding = PaddingValues(
            start = innerPadding.calculateStartPadding(layoutDirection),
            top = innerPadding.calculateTopPadding(),
            end = innerPadding.calculateEndPadding(layoutDirection),
            bottom = innerPadding.calculateBottomPadding() + FAB_CLEARANCE,
        ),
    ) {
        item(key = "search", contentType = "search") {
            AppSearchField(
                value = searchText,
                onValueChange = onSearchChange,
                placeholder = searchPlaceholder,
            )
        }
        item(key = "filters", contentType = "filters") {
            FilterRow(
                selected = filter,
                isSearching = isSearching,
                onSelect = onSelectFilter,
            )
        }
        when {
            !state.hasLoadedOnce -> item(contentType = "loading") {
                Box(
                    Modifier.fillParentMaxWidth().padding(vertical = EMPTY_STATE_VERTICAL_PADDING),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
            isSearching -> globalSearchResultsItems(
                query = searchText,
                matchingConversations = scopedSearchConversations,
                expandedConversations = expandedSearchConversations,
                onToggleExpandedConversations = { expandedSearchConversations = !expandedSearchConversations },
                searchState = globalSearchState,
                onRetrySearch = onRetryGlobalSearch,
                renderConversationRow = { conversation ->
                    ConversationListItem(
                        conversation = conversation,
                        previewText = state.previews[conversation.id],
                        previewOverride = state.previews[conversation.id],
                        hasFailedSend = conversation.id in state.failedSendConversationIDs,
                        isReady = isReady,
                        isDeletePending = state.isDeletePending(conversation.id),
                        isDeleting = conversation.id in state.deletingIds,
                        nowSeconds = nowSeconds,
                        isSelected = selectedRoute?.let { conversation.matchesChatRoute(it) } == true,
                        onTap = { onConversationTap(conversation) },
                        onDelete = { onDelete(conversation) },
                        onToggleMentionsOnly = { onToggleMentionsOnly(conversation) },
                        onToggleMute = { onToggleMute(conversation) },
                        onTogglePinned = { onTogglePinned(conversation) },
                        onSetReadState = { onSetReadState(conversation) },
                        modifier = expressiveListItem(),
                    )
                },
                onSelectMessageHit = onSelectMessageHit,
            )
            sections.isEmpty() -> item(contentType = "empty") {
                Box(
                    Modifier.fillParentMaxWidth().padding(vertical = EMPTY_STATE_VERTICAL_PADDING),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isSearching) {
                        SearchEmptyState(query = searchText)
                    } else {
                        EmptyState(filter = state.filter, onClearFilter = onClearFilter)
                    }
                }
            }
            else -> sections.forEach { section ->
                when (section) {
                    is ConversationSection.Header -> item(
                        key = section.kind,
                        contentType = "section-header",
                    ) {
                        ConversationSectionHeader(section.kind)
                    }
                    is ConversationSection.Row -> {
                        val conversation = section.conversation
                        item(
                            key = conversation.id.value,
                            contentType = "conversation-row",
                        ) {
                            ConversationListItem(
                                conversation = conversation,
                                previewText = state.previews[conversation.id],
                                previewOverride = state.previews[conversation.id],
                                hasFailedSend = conversation.id in state.failedSendConversationIDs,
                                isReady = isReady,
                                isDeletePending = state.isDeletePending(conversation.id),
                                isDeleting = conversation.id in state.deletingIds,
                                nowSeconds = nowSeconds,
                                isSelected = selectedRoute?.let { conversation.matchesChatRoute(it) } == true,
                                onTap = { onConversationTap(conversation) },
                                onDelete = { onDelete(conversation) },
                                onToggleMentionsOnly = { onToggleMentionsOnly(conversation) },
                                onToggleMute = { onToggleMute(conversation) },
                                onTogglePinned = { onTogglePinned(conversation) },
                                onSetReadState = { onSetReadState(conversation) },
                                modifier = expressiveListItem(),
                            )
                        }
                    }
                }
            }
        }
    }
}

private class ConversationRowAction(
    val label: String,
    val icon: Int,
    val enabled: Boolean = true,
    val role: McMenuRole = McMenuRole.Default,
    val includeInAccessibility: Boolean = enabled,
    val dividedBefore: Boolean = false,
    val onClick: () -> Unit,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ConversationListItem(
    conversation: Conversation,
    previewText: String?,
    previewOverride: String?,
    hasFailedSend: Boolean,
    isReady: Boolean,
    isDeletePending: Boolean,
    isDeleting: Boolean,
    nowSeconds: Long,
    isSelected: Boolean,
    onTap: () -> Unit,
    onDelete: () -> Unit,
    onToggleMentionsOnly: () -> Unit,
    onToggleMute: () -> Unit,
    onTogglePinned: () -> Unit,
    onSetReadState: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val isMentionsOnly =
        conversation is Conversation.Channel &&
            conversation.notificationLevel == NotificationLevel.MENTIONS_ONLY
    val readLabel = stringResource(
        if (conversation.isUnread) {
            R.string.localizable_notifications_action_mark_as_read
        } else {
            R.string.chats_action_mark_as_unread
        },
    )
    val mentionsOnlyLabel = stringResource(R.string.chats_row_mentions_only)
    val muteLabel =
        stringResource(if (conversation.isMuted) R.string.chats_action_unmute else R.string.chats_action_mute)
    val pinLabel = stringResource(
        if (conversation.isPinned) R.string.chats_action_unpin else R.string.chats_action_pin,
    )
    val deleteLabel = stringResource(R.string.chats_action_delete)
    val actions = remember(
        conversation,
        isReady,
        isDeletePending,
        isMentionsOnly,
        readLabel,
        mentionsOnlyLabel,
        muteLabel,
        pinLabel,
        deleteLabel,
        onSetReadState,
        onToggleMentionsOnly,
        onToggleMute,
        onTogglePinned,
        onDelete,
    ) {
        buildList {
            add(
                ConversationRowAction(
                    label = readLabel,
                    icon = if (conversation.isUnread) AppIcons.Check else AppIcons.Circle,
                    onClick = onSetReadState,
                ),
            )
            if (conversation is Conversation.Channel) {
                add(
                    ConversationRowAction(
                        label = mentionsOnlyLabel,
                        icon = if (isMentionsOnly) AppIcons.Check else AppIcons.AlternateEmail,
                        enabled = isReady,
                        onClick = onToggleMentionsOnly,
                    ),
                )
            }
            add(
                ConversationRowAction(
                    label = muteLabel,
                    icon = if (conversation.isMuted) AppIcons.Notifications else AppIcons.NotificationsOff,
                    enabled = isReady,
                    onClick = onToggleMute,
                ),
            )
            add(
                ConversationRowAction(
                    label = pinLabel,
                    icon = AppIcons.PushPin,
                    onClick = onTogglePinned,
                ),
            )
            add(
                ConversationRowAction(
                    label = deleteLabel,
                    icon = AppIcons.Delete,
                    enabled = isReady && !isDeletePending,
                    role = McMenuRole.Destructive,
                    dividedBefore = true,
                    onClick = onDelete,
                ),
            )
        }
    }
    val accessibilityActions = remember(actions) {
        actions.filter { it.includeInAccessibility }.map { action ->
            CustomAccessibilityAction(action.label) {
                action.onClick()
                true
            }
        }
    }
    val haptics = rememberAppHaptics()
    Box(
        modifier = modifier
            .let { if (isSelected) it.semantics { selected = true } else it }
            .alpha(if (isDeleting) CONVERSATION_DELETING_ROW_ALPHA else 1f),
    ) {
        ConversationRow(
            conversation = conversation,
            previewText = previewText,
            isConnectedReady = isReady,
            nowSeconds = nowSeconds,
            previewOverride = previewOverride,
            hasFailedSend = hasFailedSend,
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
                .semantics { customActions = accessibilityActions },
        )
        if (isDeleting) {
            Box(Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        }
        ConversationActionMenu(
            expanded = menuOpen,
            actions = actions,
            onDismiss = { menuOpen = false },
        )
    }
}

@Composable
private fun ConversationActionMenu(expanded: Boolean, actions: List<ConversationRowAction>, onDismiss: () -> Unit) {
    if (!expanded) return
    McActionSheet(onDismiss = onDismiss) {
        actions.forEach { action ->
            if (action.dividedBefore) McActionSheetDivider()
            McActionSheetItem(
                text = action.label,
                leadingIcon = action.icon,
                role = action.role,
                enabled = action.enabled,
                onClick = action.onClick,
            )
        }
    }
}

@Composable
internal fun SearchEmptyState(query: String) {
    EmptyMessageColumn(
        title = stringResource(R.string.android_chats_search_no_results_title),
        icon = AppIcons.Search,
        description = stringResource(R.string.android_chats_search_no_results_description, query),
        modifier = Modifier.padding(24.dp),
    )
}

@Composable
private fun EmptyState(filter: ChatFilter, onClearFilter: () -> Unit) {
    val (title, description) = filter.emptyStateResources()
    EmptyMessageColumn(
        title = stringResource(title),
        icon = filter.emptyStateIcon(),
        description = stringResource(description),
        modifier = Modifier.fillMaxWidth().padding(24.dp),
    ) {
        if (filter != ChatFilter.ALL) {
            Button(
                onClick = onClearFilter,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.chats_filter_clear))
            }
        }
    }
}

@StringRes private fun ChatFilter.labelResource(): Int = when (this) {
    ChatFilter.ALL -> R.string.chats_filter_all
    ChatFilter.UNREAD -> R.string.chats_filter_unread
    ChatFilter.DIRECT_MESSAGES -> R.string.chats_filter_direct_messages
    ChatFilter.CHANNELS -> R.string.chats_filter_channels
    ChatFilter.ROOMS -> R.string.chats_filter_rooms
}

private fun ChatFilter.emptyStateResources(): Pair<Int, Int> = when (this) {
    ChatFilter.ALL ->
        R.string.chats_empty_state_no_conversations_title to R.string.chats_empty_state_no_conversations_description
    ChatFilter.UNREAD ->
        R.string.chats_empty_state_no_unread_title to R.string.chats_empty_state_no_unread_description
    ChatFilter.DIRECT_MESSAGES ->
        R.string.chats_empty_state_no_direct_messages_title to
            R.string.chats_empty_state_no_direct_messages_description
    ChatFilter.CHANNELS ->
        R.string.chats_empty_state_no_channels_title to R.string.chats_empty_state_no_channels_description
    ChatFilter.ROOMS ->
        R.string.chats_empty_state_no_rooms_title to R.string.chats_empty_state_no_rooms_description
}

@DrawableRes
internal fun ChatFilter.emptyStateIcon(): Int = when (this) {
    ChatFilter.ALL -> AppIcons.Chat
    ChatFilter.UNREAD -> AppIcons.CheckCircle
    ChatFilter.DIRECT_MESSAGES -> AppIcons.Person
    ChatFilter.CHANNELS -> AppIcons.Tag
    ChatFilter.ROOMS -> AppIcons.MeetingRoom
}

private val FAB_CLEARANCE = 88.dp

private val EMPTY_STATE_VERTICAL_PADDING = 48.dp

private const val CONVERSATION_DELETING_ROW_ALPHA = 0.5f
private const val CONVERSATION_LIST_TEST_TAG = "conversation_list"

private val SECTION_HEADER_HORIZONTAL = 16.dp
private val SECTION_HEADER_VERTICAL = 12.dp

@Composable
fun ConversationSectionHeader(kind: ConversationSection.Kind) {
    val title = stringResource(
        if (kind == ConversationSection.Kind.PINNED) R.string.chats_row_pin else R.string.chats_title,
    )
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SECTION_HEADER_HORIZONTAL, vertical = SECTION_HEADER_VERTICAL)
            .semantics { heading() },
    )
}

private val ROW_AVATAR_SIZE = 44.dp
private val FAILED_SEND_BADGE_SIZE = 18.dp

@Composable
fun ConversationRow(
    conversation: Conversation,
    previewText: String?,
    isConnectedReady: Boolean,
    nowSeconds: Long,
    modifier: Modifier = Modifier,
    previewOverride: String? = null,
    hasFailedSend: Boolean = false,
    isSelected: Boolean = false,
) {
    when (conversation) {
        is Conversation.Direct -> DirectRow(
            conversation.contact,
            previewText,
            nowSeconds,
            previewOverride,
            hasFailedSend,
            isSelected,
            modifier,
        )
        is Conversation.Channel -> ChannelRow(
            conversation.channel,
            previewText,
            nowSeconds,
            previewOverride,
            hasFailedSend,
            isSelected,
            modifier,
        )
        is Conversation.Room -> RoomRow(
            conversation.session,
            isConnectedReady,
            nowSeconds,
            hasFailedSend,
            isSelected,
            modifier,
        )
    }
}

@Composable
private fun DirectRow(
    contact: ContactDto,
    previewText: String?,
    nowSeconds: Long,
    previewOverride: String?,
    hasFailedSend: Boolean,
    isSelected: Boolean,
    modifier: Modifier,
) {
    val preview = previewOverride
        ?: previewText
        ?: stringResource(R.string.chats_row_no_messages)
    RowScaffold(
        modifier = modifier,
        avatar = { ContactAvatar(contact = contact, size = ROW_AVATAR_SIZE) },
        name = contact.nickname ?: contact.name,
        level = if (contact.isMuted) NotificationLevel.MUTED else NotificationLevel.ALL,
        lastMessageDate = contact.lastMessageDate,
        nowSeconds = nowSeconds,
        preview = preview,
        unreadCount = contact.unreadCount,
        unreadMentionCount = contact.unreadMentionCount,
        hasFailedSend = hasFailedSend,
        isSelected = isSelected,
    )
}

@Composable
private fun ChannelRow(
    channel: ChannelDto,
    previewText: String?,
    nowSeconds: Long,
    previewOverride: String?,
    hasFailedSend: Boolean,
    isSelected: Boolean,
    modifier: Modifier,
) {
    val unnamedTemplate = stringResource(R.string.chats_channel_default_name)
    val name = channel.displayName { formatTemplate(unnamedTemplate, listOf(it)) }
    val preview = previewOverride
        ?: previewText
        ?: stringResource(R.string.chats_row_no_messages)
    RowScaffold(
        modifier = modifier,
        avatar = { ChannelAvatar(channel = channel, size = ROW_AVATAR_SIZE) },
        name = name,
        level = channel.notificationLevel,
        lastMessageDate = channel.lastMessageDate,
        nowSeconds = nowSeconds,
        preview = preview,
        unreadCount = channel.unreadCount,
        unreadMentionCount = channel.unreadMentionCount,
        hasFailedSend = hasFailedSend,
        isSelected = isSelected,
    )
}

@Composable
private fun RoomRow(
    session: RemoteNodeSessionDto,
    isConnectedReady: Boolean,
    nowSeconds: Long,
    hasFailedSend: Boolean,
    isSelected: Boolean,
    modifier: Modifier,
) {
    val connected = session.isConnected && isConnectedReady
    val preview = if (connected) {
        stringResource(R.string.chats_room_connected)
    } else {
        stringResource(R.string.chats_room_tap_to_reconnect)
    }
    RowScaffold(
        modifier = modifier,
        avatar = { NodeAvatar(category = AvatarCategory.ROOM, size = ROW_AVATAR_SIZE) },
        name = session.name,
        level = session.notificationLevel,
        lastMessageDate = session.lastMessageDate,
        nowSeconds = nowSeconds,
        preview = preview,
        previewColor = if (connected) MaterialTheme.colorScheme.primary else null,
        previewLeadingIcon = if (connected) AppIcons.CheckCircle else null,
        unreadCount = session.unreadCount,
        unreadMentionCount = 0,
        hasFailedSend = hasFailedSend,
        isSelected = isSelected,
    )
}

@Composable
private fun RowScaffold(
    modifier: Modifier,
    avatar: @Composable () -> Unit,
    name: String,
    level: NotificationLevel,
    lastMessageDate: Double?,
    nowSeconds: Long,
    preview: String,
    unreadCount: Int,
    unreadMentionCount: Int,
    hasFailedSend: Boolean,
    isSelected: Boolean = false,
    previewColor: Color? = null,
    @DrawableRes previewLeadingIcon: Int? = null,
) {
    ListItem(
        modifier = modifier,
        colors = androidx.compose.material3.ListItemDefaults.colors(
            containerColor = if (isSelected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        ),
        leadingContent = avatar,
        supportingContent = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (previewLeadingIcon != null) {
                    Icon(
                        painter = painterResource(previewLeadingIcon),
                        contentDescription = null,
                        tint = previewColor ?: MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(ROOM_CONNECTED_ICON_SIZE),
                    )
                }
                Text(
                    preview,
                    style = MaterialTheme.typography.bodyMedium,
                    color = previewColor ?: MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        },
        trailingContent = {
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (lastMessageDate != null) {
                    Text(
                        conversationTimestampLabel(lastMessageDate, nowSeconds),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (hasFailedSend) FailedSendIndicator()
                    UnreadBadges(unreadCount = unreadCount, unreadMentionCount = unreadMentionCount, level = level)
                }
            }
        },
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                name,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            NotificationLevelIndicator(level)
        }
    }
}

@Composable
fun NotificationLevelIndicator(level: NotificationLevel) {
    val label = when (level) {
        NotificationLevel.MUTED -> stringResource(R.string.chats_row_muted)
        NotificationLevel.MENTIONS_ONLY -> stringResource(R.string.chats_row_mentions_only)
        NotificationLevel.ALL -> return
    }
    val icon = if (level == NotificationLevel.MUTED) AppIcons.NotificationsOff else AppIcons.AlternateEmail
    Icon(
        painter = painterResource(icon),
        contentDescription = label,
        modifier = Modifier.size(NOTIFICATION_LEVEL_ICON_SIZE),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun FailedSendIndicator() {
    val label = stringResource(R.string.chats_row_failed_send)
    Box(
        modifier = Modifier
            .size(FAILED_SEND_BADGE_SIZE)
            .background(MaterialTheme.colorScheme.error, CircleShape)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(AppIcons.Refresh),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onError,
            modifier = Modifier.size(12.dp),
        )
    }
}

@Composable
fun UnreadBadges(unreadCount: Int, unreadMentionCount: Int, level: NotificationLevel) {
    if (unreadCount == 0 && unreadMentionCount == 0) return
    val scheme = MaterialTheme.colorScheme
    val mentionContainer =
        if (level == NotificationLevel.MUTED) scheme.surfaceContainerHighest else scheme.primary
    val mentionContent =
        if (level == NotificationLevel.MUTED) scheme.onSurfaceVariant else scheme.onPrimary
    val unreadContainer =
        if (level == NotificationLevel.ALL) scheme.primary else scheme.surfaceContainerHighest
    val unreadContent =
        if (level == NotificationLevel.ALL) scheme.onPrimary else scheme.onSurfaceVariant
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (unreadMentionCount > 0) {
            val mentionLabel = stringResource(R.string.chats_row_mentions_only)
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = MENTION_BADGE_SIZE, minHeight = MENTION_BADGE_SIZE)
                    .background(mentionContainer, CircleShape)
                    .padding(horizontal = MENTION_BADGE_H_PADDING_DP.dp)
                    .semantics(mergeDescendants = true) { contentDescription = mentionLabel },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "@",
                    color = mentionContent,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { hideFromAccessibility() },
                )
            }
        }
        if (unreadCount > 0) {
            val unreadLabel = stringResource(
                R.string.localizable_tabs_chats_unread_accessibility_value,
                unreadCount,
            )
            Surface(color = unreadContainer, shape = MaterialTheme.shapes.small) {
                Text(
                    unreadCount.toString(),
                    color = unreadContent,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                        .clearAndSetSemantics { contentDescription = unreadLabel },
                )
            }
        }
    }
}

private val ROOM_CONNECTED_ICON_SIZE = 14.dp
private val NOTIFICATION_LEVEL_ICON_SIZE = 16.dp
private val MENTION_BADGE_SIZE = 18.dp
private const val MENTION_BADGE_H_PADDING_DP = 4
