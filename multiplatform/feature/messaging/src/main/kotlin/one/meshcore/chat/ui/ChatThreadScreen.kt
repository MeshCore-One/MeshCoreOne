package one.meshcore.chat.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessageRepeatDto
import one.meshcore.battery.OCVPreset
import one.meshcore.channel.ChannelInfoController
import one.meshcore.channel.presentSavedChannelInfo
import one.meshcore.channel.ui.ChannelAvatar
import one.meshcore.channel.ui.ChannelInfoOverlay
import one.meshcore.chat.ChatConstants
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatInitialScrollPolicy
import one.meshcore.chat.ChatThreadConstants
import one.meshcore.chat.ChatThreadRenderState
import one.meshcore.chat.ComposerState
import one.meshcore.chat.MessageItem
import one.meshcore.chat.ScrollCommand
import one.meshcore.chat.isEncryptedChannel
import one.meshcore.chat.mcoimg.PixelPaintDraft
import one.meshcore.chat.mcoimg.PixelPaintEditor
import one.meshcore.chat.mcoimg.PixelPaintTransport
import one.meshcore.chat.mcoimg.rememberPixelPaintErrorMessages
import one.meshcore.chat.reactions.EmojiCatalog
import one.meshcore.chat.reactions.ReactionStore
import one.meshcore.chat.text.ChannelSenderDisplay
import one.meshcore.chat.text.LinkTarget
import one.meshcore.chat.text.MentionCandidate
import one.meshcore.chat.text.MentionUtilities
import one.meshcore.chat.text.normalizeChannelSenderName
import one.meshcore.chat.translation.MessageTranslationPhase
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.UserLocation
import one.meshcore.contact.displayName
import one.meshcore.contact.hasLocation
import one.meshcore.contact.ui.ContactAvatar
import one.meshcore.contact.ui.QrCodeEncoder
import one.meshcore.contact.ui.QrEncoder
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.MapSnapshotRequest
import one.meshcore.map.MapSnapshotStore
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.meshseq.ChannelRichDraft
import one.meshcore.meshseq.MeshSeqPlaybackScope
import one.meshcore.meshseq.MeshSeqPlaybackTarget
import one.meshcore.model.Uuid
import one.meshcore.navigation.ChannelRef
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.quickreplies.QuickRepliesStore
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.LocalShellContentRole
import one.meshcore.ui.LocalShellOverlayNavigator
import one.meshcore.ui.ShellContentRole
import one.meshcore.ui.ShellOverlayNavigator
import one.meshcore.ui.THREAD_HEADER_AVATAR_DP
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.meshseq.LocalMeshSeqPlayback
import one.meshcore.ui.plainTextClipEntry
import one.meshcore.ui.rememberReduceMotion
import one.meshcore.ui.rememberShellCopyAction

@Immutable
data class ChatThreadScreenState(
    val thread: ChatThreadRenderState,
    val composer: ComposerState = ComposerState(maxBytes = ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES),
    val title: String,
    val isReady: Boolean,
    val isEncrypted: Boolean,
    val channel: ChannelDto? = null,
    val contact: ContactDto? = null,
    val isNetworkOffline: Boolean = false,
    val conversationID: ChatConversationID? = null,
    val search: ChatSearchUiState = ChatSearchUiState(),
)

@Stable
data class ChatThreadScreenDependencies(
    val onLinkTap: (LinkTarget) -> Unit = {},
    val fetchMessage: suspend (Uuid) -> MessageDto? = { null },
    val fetchRepeats: suspend (Uuid) -> List<MessageRepeatDto> = { emptyList() },
    val previews: MessagePreviewActions = MessagePreviewActions(),
    val onChannelDeleted: () -> Unit = {},
    val onChannelMessagesCleared: () -> Unit = {},
    val onChannelSenderBlocked: () -> Unit = {},
    val onChannelInfoDismiss: () -> Unit = {},
    val onOpenContactChat: (String) -> Unit = {},
    val onOpenContactInfo: (String) -> Unit = {},
    val translationPhase: (Uuid) -> MessageTranslationPhase? = { null },
    val translationOffer: TranslationOfferConfig = TranslationOfferConfig(),
    val onTranslate: (MessageItem) -> Unit = {},
    val onSheetTranslate: (MessageItem) -> Unit = onTranslate,
    val messageAvailable: (Uuid) -> Boolean = { true },
    val recentEmojis: List<String> = emptyList(),
    val frequentEmojis: List<String> = emptyList(),
    val savedContacts: List<ContactDto> = emptyList(),
    val savedContactsFlow: StateFlow<List<ContactDto>>? = null,
    val recentEmojisFlow: StateFlow<List<String>>? = null,
    val frequentEmojisFlow: StateFlow<List<String>>? = null,
    val onReact: (MessageItem, String) -> Unit = { _, _ -> },
    val mapSnapshotStore: () -> MapSnapshotStore? = { null },
    val locationService: () -> LocationService? = { null },
    val nodeCoordinate: () -> LatLng? = { null },
    val userLocation: () -> UserLocation? = { null },
    val channelInfoDependencies: () -> ChannelInfoController.Dependencies? = { null },
    val loadSavedChannel: suspend () -> ChannelDto? = { null },
    val qrEncode: QrEncoder = QrCodeEncoder,
    val reactionStore: () -> ReactionStore? = { null },
    val loadEmojiCatalog: suspend () -> EmojiCatalog = { EmojiCatalog(emptyMap()) },
    val contactService: () -> ContactService? = { null },
    val contactStore: () -> ContactStore? = { null },
    val radioId: () -> Uuid? = { null },
    val localNodeName: () -> String? = { null },
    val replyWithQuote: Boolean = false,
    val fetchDiscoveredRepeaters: suspend (Uuid) -> List<DiscoveredNodeRecord> = { emptyList() },
    val mapDisplayPreferences: MapDisplayPreferencesStore? = null,
    val selfPublicKey: () -> ByteArray? = { null },
    val deviceHashSize: Int = 1,
    val supportsChannelData: Boolean = false,
    val pixelPaintShowsGrid: Boolean = false,
    val onPixelPaintShowsGridChange: (Boolean) -> Unit = {},
    val quickRepliesStore: QuickRepliesStore? = null,
    val isRadioConnected: Boolean = false,
    val battery: BatteryInfo? = null,
    val batteryOcvArray: List<Int> = OCVPreset.LI_ION.ocvArray,
    val defaultFloodScopeName: String? = null,
)

@Stable
private class ThreadOverlayChromeState(private val scope: CoroutineScope) {
    val overlays: ThreadOverlayState = ThreadOverlayState()
    var showChannelInfo: Boolean by mutableStateOf(false)
    var infoChannel: ChannelDto? by mutableStateOf(null)
    private var infoGeneration: Int = 0

    fun openChannelInfo(
        channel: ChannelDto?,
        overlayNavigator: ShellOverlayNavigator?,
        loadSavedChannel: suspend () -> ChannelDto?,
    ) {
        val held = channel ?: return
        if (overlayNavigator != null) {
            overlayNavigator.push(ShellOverlayRoute.ChannelInfo(ChannelRef.ById(held.id)))
            return
        }
        val generation = ++infoGeneration
        scope.launch {
            presentSavedChannelInfo(held, { _ -> loadSavedChannel() }, generation, { infoGeneration }) { shown ->
                infoChannel = shown
                showChannelInfo = true
            }
        }
    }

    fun dismissChannelInfo() {
        showChannelInfo = false
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatThreadScreen(
    screenState: ChatThreadScreenState,
    actions: ChatThreadActions,
    modifier: Modifier = Modifier,
    dependencies: ChatThreadScreenDependencies = ChatThreadScreenDependencies(),
    composerStateFlow: StateFlow<ComposerState>? = null,
    channelRichDraftFlow: StateFlow<ChannelRichDraft?>? = null,
) {
    val state = screenState.thread
    val title = screenState.title
    val isReady = screenState.isReady
    val isEncrypted = screenState.isEncrypted
    val channel = screenState.channel
    val contact = screenState.contact
    val isNetworkOffline = screenState.isNetworkOffline
    val playbackScope = remember(screenState.conversationID) {
        screenState.conversationID?.let { MeshSeqPlaybackScope.Chat(it) }
    }
    val playbackController = LocalMeshSeqPlayback.current
    DisposableEffect(playbackScope, playbackController) {
        onDispose {
            if (playbackScope != null) {
                playbackController?.stopIfScopeMatches(playbackScope)
            }
        }
    }
    val listState = rememberLazyListState()
    val clipboard = LocalClipboard.current
    val overlayNavigator = LocalShellOverlayNavigator.current
    val youLabel = stringResource(R.string.chats_path_receiver_you)
    val scope = rememberCoroutineScope()
    val chromeState = remember(scope) { ThreadOverlayChromeState(scope) }
    val overlays = chromeState.overlays

    val reversed = remember(state.items) { state.items.asReversed() }

    NearBottomReporter(listState, actions.onNearBottomChanged, enabled = !state.awaitsOpenAnchor)
    NearTopPaginationTrigger(
        listState = listState,
        hasMore = state.hasMoreMessages,
        isLoadingOlder = state.isLoadingOlder,
        onNearTop = actions.onNearTop,
    )
    NearBottomPaginationTrigger(
        listState = listState,
        hasMoreNewer = state.hasNewerMessages,
        isLoadingNewer = state.isLoadingNewer,
        onNearBottom = actions.onNearBottomLoadNewer,
    )
    ScrollCommandEffect(
        listState = listState,
        command = state.scrollCommand,
        items = state.items,
        itemIndexByID = state.itemIndexByID,
        onSettled = actions.onDividerTargetConsumed,
    )

    val channelInfoDeps = dependencies.channelInfoDependencies()
    val headerSubtitle = headerSubtitleText(
        threadHeaderSubtitle(channel, contact, channelInfoDeps?.deviceDefaultFloodScopeName?.invoke()),
    )
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val latestOnLinkTap by rememberUpdatedState(dependencies.onLinkTap)
    val latestLinkOpensEnabled by rememberUpdatedState(overlays.selected == null)
    val guardedOnLinkTap: (LinkTarget) -> Unit = remember {
        { target ->
            if (latestLinkOpensEnabled) latestOnLinkTap(target)
        }
    }
    // Scaffold adds no contentWindowInsets because the composer owns bottom nav bar and IME insets;
    // adding them would float the composer above the navigation bar.
    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        contentWindowInsets = WindowInsets(0),
        topBar = {
            ChatThreadTopBar(
                title = title,
                subtitle = headerSubtitle,
                channel = channel,
                contact = contact,
                channelInfoDeps = channelInfoDeps,
                onShowChannelInfo = {
                    chromeState.openChannelInfo(channel, overlayNavigator, dependencies.loadSavedChannel)
                },
                onOpenContactInfo = dependencies.onOpenContactInfo,
                onBack = actions.onBack,
                onActivateSearch = actions.onActivateSearch,
                scrollBehavior = scrollBehavior,
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            ChatThreadTimeline(
                state = state,
                searchHighlight = screenState.search.highlight,
                title = title,
                channel = channel,
                contact = contact,
                listState = listState,
                reversed = reversed,
                actions = actions,
                onLongPress = { overlays.selected = it },
                onLinkTap = guardedOnLinkTap,
                mapSnapshotStore = dependencies.mapSnapshotStore(),
                previews = dependencies.previews,
                onTapReaction = { item, emoji ->
                    overlays.reactionsRequest = ReactionDetailsRequest(item, emoji)
                },
                onOpenReactionDetails = { item ->
                    overlays.reactionsRequest = ReactionDetailsRequest(item)
                },
                translationPhase = dependencies.translationPhase,
                translationOffer = dependencies.translationOffer,
                onTranslate = dependencies.onTranslate,
                messageAvailable = dependencies.messageAvailable,
                composerStateFlow = composerStateFlow,
                fallbackComposerState = screenState.composer,
                savedContactsFlow = dependencies.savedContactsFlow,
                fallbackSavedContacts = dependencies.savedContacts,
                playbackScope = playbackScope,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            state.errorBannerMessage?.let { banner ->
                ThreadErrorBanner(message = banner, onDismiss = actions.onClearErrorBanner)
            }
            when {
                screenState.search.isActive -> {
                    ChatSearchFindBar(
                        state = screenState.search,
                        onQueryChange = actions.onSearchQueryChange,
                        onStepOlder = actions.onStepOlderSearch,
                        onStepNewer = actions.onStepNewerSearch,
                        onOpenResultsSheet = actions.onOpenSearchResults,
                        onDismiss = actions.onDismissSearch,
                    )
                }
                channel != null && !channel.isSlotted -> {
                    UnslottedChannelReadOnlyBanner()
                }
                else -> {
                    ChatThreadComposerHost(
                        composerStateFlow = composerStateFlow,
                        channelRichDraftFlow = channelRichDraftFlow,
                        fallbackState = screenState.composer,
                        isReady = isReady,
                        isEncrypted = isEncrypted,
                        channel = channel,
                        actions = actions,
                        dependencies = dependencies,
                        conversationID = screenState.conversationID,
                    )
                }
            }
        }
    }

    if (screenState.search.isShowingResultsSheet) {
        ChatSearchResultsSheet(
            hits = screenState.search.hits,
            currentHitIndex = screenState.search.currentHitIndex,
            tokens = screenState.search.highlight.tokens,
            onSelectHit = actions.onSelectSearchHit,
            onDismiss = actions.onDismissSearchResults,
        )
    }

    val selectedLive = overlays.selected?.let { sel ->
        state.itemIndexByID[sel.id]?.let(state.items::getOrNull)
            ?: state.items.firstOrNull { it.id == sel.id }
            ?: sel
    }
    val copyMessage = rememberShellCopyAction(
        onCopy = { text ->
            scope.launch {
                clipboard.setClipEntry(plainTextClipEntry(text))
            }
        },
    )
    ThreadOverlays(
        overlays = overlays,
        selected = selectedLive,
        clipboardCopy = copyMessage,
        actions = actions,
        dependencies = dependencies,
        youLabel = youLabel,
        errorMessage = state.errorMessage,
        sendErrorMessage = state.sendErrorMessage,
        isNetworkOffline = isNetworkOffline,
        channel = channel,
        contact = contact,
    )

    ChatThreadChannelInfoCover(
        visible = chromeState.showChannelInfo,
        channel = chromeState.infoChannel,
        dependencies = channelInfoDeps,
        encode = dependencies.qrEncode,
        onCopy = { secret -> scope.launch { clipboard.setClipEntry(plainTextClipEntry(secret, isSensitive = true)) } },
        onDeleted = {
            chromeState.dismissChannelInfo()
            if (playbackScope != null) playbackController?.stopIfScopeMatches(playbackScope)
            dependencies.onChannelDeleted()
        },
        onCleared = {
            chromeState.dismissChannelInfo()
            if (playbackScope != null) playbackController?.stopIfScopeMatches(playbackScope)
            dependencies.onChannelMessagesCleared()
        },
        onDismiss = {
            chromeState.dismissChannelInfo()
            dependencies.onChannelInfoDismiss()
        },
    )
}

@Composable
internal fun headerSubtitleText(subtitle: ThreadHeaderSubtitle): String? = when (subtitle) {
    ThreadHeaderSubtitle.None -> null
    ThreadHeaderSubtitle.FloodRouting -> stringResource(R.string.chats_connection_status_flood_routing)
    is ThreadHeaderSubtitle.Direct -> directConnectionStatus(
        hops = subtitle.hops,
        singularHop = stringResource(R.string.contacts_path_discovery_hops_singular),
        hopTemplate = stringResource(R.string.contacts_route_hops),
        countedTemplate = stringResource(R.string.chats_connection_status_direct),
    )
    is ThreadHeaderSubtitle.Region -> {
        val regionDisplay = if (subtitle.isDeviceDefault) {
            stringResource(R.string.chats_channel_info_region_scoped_default, subtitle.name)
        } else {
            subtitle.name
        }
        stringResource(R.string.chats_channel_header_region, regionDisplay)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatThreadTopBar(
    title: String,
    subtitle: String?,
    channel: ChannelDto?,
    contact: ContactDto?,
    channelInfoDeps: ChannelInfoController.Dependencies?,
    onShowChannelInfo: () -> Unit,
    onOpenContactInfo: (String) -> Unit,
    onBack: () -> Unit,
    onActivateSearch: (() -> Unit)? = null,
    scrollBehavior: TopAppBarScrollBehavior? = null,
) {
    AppNestedTopBar(
        title = title,
        subtitle = subtitle,
        scrollBehavior = scrollBehavior,
        titleIcon = when {
            channel != null -> {
                { ChannelAvatar(channel, THREAD_HEADER_AVATAR_DP.dp) }
            }
            contact != null -> {
                { ContactAvatar(contact, THREAD_HEADER_AVATAR_DP.dp) }
            }
            else -> null
        },
        onTitleTap = when {
            channel != null && channelInfoDeps != null -> {
                { onShowChannelInfo() }
            }
            contact != null -> {
                { onOpenContactInfo(contact.id.value) }
            }
            else -> null
        },
        onBack = if (LocalShellContentRole.current == ShellContentRole.WideDetail) null else onBack,
        actions = {
            if (onActivateSearch != null) {
                AppIconButton(
                    icon = AppIcons.Search,
                    contentDescription = stringResource(R.string.chats_search_action),
                    onClick = onActivateSearch,
                )
            }
            ThreadInfoAction(
                channel = channel,
                contact = contact,
                channelInfoDeps = channelInfoDeps,
                onShowChannelInfo = onShowChannelInfo,
                onOpenContactInfo = onOpenContactInfo,
            )
        },
    )
}

@Composable
internal fun ChatThreadTimeline(
    state: ChatThreadRenderState,
    title: String,
    channel: ChannelDto?,
    contact: ContactDto?,
    listState: LazyListState,
    reversed: List<MessageItem>,
    actions: ChatThreadActions,
    onLongPress: (MessageItem) -> Unit,
    onLinkTap: (LinkTarget) -> Unit,
    mapSnapshotStore: MapSnapshotStore?,
    previews: MessagePreviewActions,
    onTapReaction: (MessageItem, String) -> Unit,
    onOpenReactionDetails: (MessageItem) -> Unit,
    translationPhase: (Uuid) -> MessageTranslationPhase?,
    translationOffer: TranslationOfferConfig = TranslationOfferConfig(),
    onTranslate: (MessageItem) -> Unit,
    messageAvailable: (Uuid) -> Boolean,
    composerStateFlow: StateFlow<ComposerState>?,
    fallbackComposerState: ComposerState,
    savedContactsFlow: StateFlow<List<ContactDto>>?,
    fallbackSavedContacts: List<ContactDto>,
    modifier: Modifier = Modifier,
    playbackScope: MeshSeqPlaybackScope? = null,
    searchHighlight: ChatSearchHighlightUiState = ChatSearchHighlightUiState(),
) {
    Box(modifier) {
        when {
            state.firstSnapshot is ChatInitialScrollPolicy.FirstSnapshotDecision.Withhold ||
                state.isInitialLoading -> CenteredProgress()
            state.isLoaded && state.items.isEmpty() ->
                EmptyThread(title = title, channel = channel, contact = contact)
            else -> {
                LaunchedEffect(state.firstSnapshot) {
                    if (state.firstSnapshot == ChatInitialScrollPolicy.FirstSnapshotDecision.Present(null)) {
                        actions.onDividerTargetConsumed()
                    }
                }
                ThreadList(
                    reversed = reversed,
                    state = state,
                    listState = listState,
                    onLongPress = onLongPress,
                    onRetry = if (channel != null && !channel.isSlotted) {
                        {}
                    } else {
                        actions.onRetry
                    },
                    onRetryReaction = if (channel != null && !channel.isSlotted) {
                        {}
                    } else {
                        actions.onRetryReaction
                    },
                    onDeleteReaction = actions.onDeleteReaction,
                    onLinkTap = onLinkTap,
                    mapSnapshotStore = mapSnapshotStore,
                    previews = previews,
                    onTapReaction = onTapReaction,
                    onOpenReactionDetails = onOpenReactionDetails,
                    translationPhase = translationPhase,
                    translationOffer = translationOffer,
                    onTranslate = onTranslate,
                    messageAvailable = messageAvailable,
                    isPositioning = state.awaitsOpenAnchor,
                    playbackScope = playbackScope,
                    searchHighlight = searchHighlight,
                )
            }
        }
        ScrollToBottomAffordance(
            unreadCount = state.unreadWhileScrolledUp,
            onClick = actions.onScrollToBottom,
            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
            isVisible = !state.isAtBottom || state.hasNewerMessages,
        )
        ChatMentionOverlayHost(
            composerStateFlow = composerStateFlow,
            fallbackComposerState = fallbackComposerState,
            savedContactsFlow = savedContactsFlow,
            fallbackSavedContacts = fallbackSavedContacts,
            channelSenders = state.channelSenders,
            liveSenderOrder = state.channelSenderOrder,
            onTextChange = actions.onTextChange,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun ChatMentionOverlayHost(
    composerStateFlow: StateFlow<ComposerState>?,
    fallbackComposerState: ComposerState,
    savedContactsFlow: StateFlow<List<ContactDto>>?,
    fallbackSavedContacts: List<ContactDto>,
    channelSenders: List<ChannelSenderDisplay>,
    liveSenderOrder: Map<String, UInt>,
    onTextChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val composerState = if (composerStateFlow != null) {
        composerStateFlow.collectAsStateWithLifecycle().value
    } else {
        fallbackComposerState
    }
    val savedContacts = if (savedContactsFlow != null) {
        savedContactsFlow.collectAsStateWithLifecycle().value
    } else {
        fallbackSavedContacts
    }
    val mentionCandidates = remember(savedContacts, channelSenders) {
        val savedKeys = savedContacts.mapTo(mutableSetOf()) { contact ->
            normalizeChannelSenderName(contact.name)?.matchKey ?: contact.name.lowercase()
        }
        savedContacts.map { MentionCandidate.SavedContact(it) } +
            channelSenders
                .filterNot { it.matchKey in savedKeys }
                .map { MentionCandidate.ChannelSender(it) }
    }
    val mentionSuggestions = rememberMentionSuggestions(
        text = composerState.text,
        candidates = mentionCandidates,
        liveSenderOrder = liveSenderOrder,
    )
    val latestText by rememberUpdatedState(composerState.text)
    MentionSuggestionOverlay(
        suggestions = mentionSuggestions,
        onSelect = { mention ->
            onTextChange(MentionUtilities.insertMention(mention.name, latestText))
        },
        modifier = modifier,
    )
}

@Composable
private fun ChatThreadComposerHost(
    composerStateFlow: StateFlow<ComposerState>?,
    channelRichDraftFlow: StateFlow<ChannelRichDraft?>?,
    fallbackState: ComposerState,
    isReady: Boolean,
    isEncrypted: Boolean,
    channel: ChannelDto?,
    actions: ChatThreadActions,
    dependencies: ChatThreadScreenDependencies,
    conversationID: ChatConversationID?,
) {
    val state = if (composerStateFlow != null) {
        composerStateFlow.collectAsStateWithLifecycle().value
    } else {
        fallbackState
    }
    val channelRichDraft = if (channelRichDraftFlow != null) {
        channelRichDraftFlow.collectAsStateWithLifecycle().value
    } else {
        null
    }
    ChatThreadComposer(
        state = state,
        channelRichDraft = channelRichDraft,
        isReady = isReady,
        isEncrypted = isEncrypted,
        channel = channel,
        actions = actions,
        dependencies = dependencies,
        conversationID = conversationID,
    )
}

@Composable
internal fun UnslottedChannelReadOnlyBanner(modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth().testTag("unslotted_channel_readonly_banner"),
        color = colors.surfaceContainerLow,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            ListItem(
                supportingContent = {
                    Text(
                        text = stringResource(R.string.android_chats_channel_not_slotted_banner_subtitle),
                        color = colors.onSurfaceVariant,
                    )
                },
                leadingContent = {
                    Icon(
                        painter = painterResource(AppIcons.Info),
                        contentDescription = null,
                        tint = colors.onSurfaceVariant,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = colors.surfaceContainerHigh),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.android_chats_channel_not_slotted_banner_title),
                    color = colors.onSurface,
                )
            }
        }
    }
}

@Composable
internal fun ChatThreadComposer(
    state: ComposerState,
    isReady: Boolean,
    isEncrypted: Boolean,
    channel: ChannelDto?,
    actions: ChatThreadActions,
    dependencies: ChatThreadScreenDependencies,
    conversationID: ChatConversationID? = null,
    channelRichDraft: ChannelRichDraft? = null,
) {
    val scope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current
    val playbackController = LocalMeshSeqPlayback.current
    val draftScope = remember(conversationID) {
        conversationID?.let { MeshSeqPlaybackScope.Chat(it) }
    }
    val draftTarget = remember(draftScope) {
        draftScope?.let { MeshSeqPlaybackTarget.Draft(it) }
    }
    val pixelPaintDraft = remember { PixelPaintDraft() }
    var showPixelPaint by remember { mutableStateOf(false) }
    val draftState by pixelPaintDraft.state.collectAsStateWithLifecycle()
    val errorMessages = rememberPixelPaintErrorMessages()

    LaunchedEffect(conversationID) {
        pixelPaintDraft.remove()
        showPixelPaint = false
    }
    LaunchedEffect(state.text.isEmpty(), draftTarget, playbackController) {
        if (state.text.isEmpty() && draftTarget != null) {
            playbackController?.stopIfTargetMatches(draftTarget)
        }
    }
    DisposableEffect(draftTarget, playbackController) {
        onDispose {
            if (draftTarget != null) {
                playbackController?.stopIfTargetMatches(draftTarget)
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose { pixelPaintDraft.remove() }
    }

    ChatInputBar(
        state = state,
        isReady = isReady,
        isEncrypted = isEncrypted,
        placeholder = stringResource(composerPlaceholderRes(channel)),
        onTextChange = { nextText ->
            if (draftTarget != null) {
                playbackController?.stopIfTargetMatches(draftTarget)
            }
            actions.onTextChange(nextText)
        },
        onSend = {
            if (draftTarget != null) {
                playbackController?.stopIfTargetMatches(draftTarget)
            }
            actions.onSend()
        },
        onFocus = actions.onPinToBottom,
        modifier = Modifier.fillMaxWidth(),
        header = if (channelRichDraft != null && channel != null && draftScope != null) {
            {
                ChannelRichDraftPreviewStrip(
                    draft = channelRichDraft,
                    playbackScope = draftScope,
                    isReady = isReady,
                    onClear = {
                        if (draftTarget != null) {
                            playbackController?.stopIfTargetMatches(draftTarget)
                        }
                        actions.onTextChange("")
                    },
                )
            }
        } else {
            null
        },
        leading = {
            ChatShareLeading(
                onInsertShared = actions.onInsertShared,
                selfPublicKey = dependencies.selfPublicKey,
                localNodeName = dependencies.localNodeName,
                nodeCoordinate = dependencies.nodeCoordinate,
                locationService = dependencies.locationService,
                hashSize = dependencies.deviceHashSize,
                onPaint = {
                    if (!draftState.isSubmitting) {
                        keyboardController?.hide()
                        showPixelPaint = true
                    }
                },
                quickRepliesStore = dependencies.quickRepliesStore,
                effectiveRegionName = effectiveConversationRegionName(
                    channel = channel,
                    deviceDefaultFloodScopeName = dependencies.defaultFloodScopeName,
                ),
                isRadioConnected = dependencies.isRadioConnected,
                battery = dependencies.battery,
                batteryOcvArray = dependencies.batteryOcvArray,
                onInsertQuickMessage = actions.onQuickReply,
            )
        },
    )

    if (showPixelPaint) {
        val transport = PixelPaintTransport.resolve(
            isChannel = channel != null,
            supportsChannelData = dependencies.supportsChannelData,
        )
        val senderName = dependencies.localNodeName().orEmpty()
        PixelPaintEditor(
            draft = pixelPaintDraft,
            transport = transport,
            senderName = senderName,
            isReady = isReady,
            showsGrid = dependencies.pixelPaintShowsGrid,
            onShowsGridChange = dependencies.onPixelPaintShowsGridChange,
            onSend = {
                val readyCheck = { isReady }
                val attempt = pixelPaintDraft.begin(readyCheck) ?: return@PixelPaintEditor
                val job = scope.launch {
                    pixelPaintDraft.run(
                        attempt = attempt,
                        transport = transport,
                        senderName = { dependencies.localNodeName().orEmpty() },
                        isReady = readyCheck,
                        onSend = actions.onSendImage,
                        onWillSend = actions.onWillSendImage,
                        onAdmitted = { showPixelPaint = false },
                        messages = errorMessages,
                    )
                }
                pixelPaintDraft.track(job)
            },
            onDismiss = { showPixelPaint = false },
        )
    }
}

@Composable
internal fun ChatThreadChannelInfoCover(
    visible: Boolean,
    channel: ChannelDto?,
    dependencies: ChannelInfoController.Dependencies?,
    encode: QrEncoder,
    onCopy: (String) -> Unit,
    onDeleted: () -> Unit,
    onCleared: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (visible && channel != null && dependencies != null) {
        key(channel.id) {
            ChannelInfoOverlay(
                channel = channel,
                dependencies = dependencies,
                encode = encode,
                onCopy = onCopy,
                onDeleted = onDeleted,
                onCleared = onCleared,
                onDismiss = onDismiss,
            )
        }
    }
}

@StringRes internal fun composerPlaceholderRes(channel: ChannelDto?): Int = when {
    channel == null -> R.string.chats_input_placeholder_direct_message
    channel.isEncryptedChannel -> R.string.chats_channel_type_private
    else -> R.string.chats_channel_type_public
}

@Composable
internal fun CenteredProgress() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
}

@Composable
internal fun EmptyThread(title: String, channel: ChannelDto?, contact: ContactDto?) {
    Column(
        modifier = Modifier.fillMaxSize().padding(EMPTY_THREAD_PADDING),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(EMPTY_THREAD_SPACING, Alignment.CenterVertically),
    ) {
        when {
            channel != null -> {
                ChannelAvatar(channel, EMPTY_THREAD_AVATAR_SIZE)
                Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    stringResource(R.string.chats_channel_empty_state_no_messages),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(
                        if (channel.isEncryptedChannel) {
                            R.string.chats_channel_empty_state_private_description
                        } else {
                            R.string.chats_channel_empty_state_public_description
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            contact != null -> {
                ContactAvatar(contact, EMPTY_THREAD_AVATAR_SIZE)
                Text(
                    contact.displayName,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    stringResource(R.string.chats_empty_state_start_conversation),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (contact.hasLocation) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(EMPTY_THREAD_LOCATION_ICON_GAP),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painter = painterResource(AppIcons.LocationOn),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            stringResource(R.string.chats_contact_info_has_location),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            else -> Text(
                stringResource(R.string.chats_row_no_messages),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val EMPTY_THREAD_AVATAR_SIZE = 80.dp
private val EMPTY_THREAD_PADDING = 16.dp
private val EMPTY_THREAD_SPACING = 16.dp
private val EMPTY_THREAD_LOCATION_ICON_GAP = 4.dp

@Composable
internal fun ThreadList(
    reversed: List<MessageItem>,
    state: ChatThreadRenderState,
    listState: LazyListState,
    onLongPress: (MessageItem) -> Unit,
    onRetry: (Uuid) -> Unit,
    onRetryReaction: (Uuid) -> Unit = {},
    onDeleteReaction: (Uuid) -> Unit = {},
    onLinkTap: (LinkTarget) -> Unit,
    mapSnapshotStore: MapSnapshotStore?,
    previews: MessagePreviewActions,
    onTapReaction: (MessageItem, String) -> Unit,
    onOpenReactionDetails: (MessageItem) -> Unit,
    translationPhase: (Uuid) -> MessageTranslationPhase?,
    translationOffer: TranslationOfferConfig = TranslationOfferConfig(),
    onTranslate: (MessageItem) -> Unit,
    messageAvailable: (Uuid) -> Boolean,
    isPositioning: Boolean = false,
    playbackScope: MeshSeqPlaybackScope? = null,
    searchHighlight: ChatSearchHighlightUiState = ChatSearchHighlightUiState(),
) {
    val mapSnapshotBytesResolver: MapSnapshotBytesResolver = remember(mapSnapshotStore) {
        { request: MapSnapshotRequest -> mapSnapshotStore?.imageBytes(request) }
    }
    val onRequestMapSnapshot: (MapSnapshotRequest) -> Unit = remember(mapSnapshotStore) {
        { request -> mapSnapshotStore?.request(request) }
    }
    val onRetryMapSnapshot: (MapSnapshotRequest) -> Unit = remember(mapSnapshotStore) {
        { request ->
            mapSnapshotStore?.retry(request)
            mapSnapshotStore?.request(request)
        }
    }
    val imageBytesResolver: PreviewImageBytesResolver = remember(previews.previewImageBytes) {
        { reference -> previews.previewImageBytes(reference) }
    }
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .platformImeNestedScroll()
            .graphicsLayer { alpha = if (isPositioning) 0f else 1f }
            .testTag(THREAD_LIST_TEST_TAG),
        state = listState,
        reverseLayout = true,
    ) {
        if (state.isLoadingNewer) {
            item(key = LOADING_NEWER_KEY, contentType = CONTENT_TYPE_LOADING) {
                Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
        }
        items(
            items = reversed,
            key = { it.id.value },
            contentType = { item ->
                if (threadRowShowsUnavailableCaption(hasDto = messageAvailable(item.id))) {
                    CONTENT_TYPE_UNAVAILABLE
                } else {
                    CONTENT_TYPE_MESSAGE
                }
            },
        ) { item ->
            if (threadRowShowsUnavailableCaption(hasDto = messageAvailable(item.id))) {
                UnavailableMessageCaption()
            } else {
                val rowOnRetry = remember(item.id, onRetry) { { onRetry(item.id) } }
                val rowOnTapReaction = remember(item, onTapReaction) {
                    { emoji: String -> onTapReaction(item, emoji) }
                }
                val rowOnOpenReactionDetails = remember(item, onOpenReactionDetails) {
                    { onOpenReactionDetails(item) }
                }
                val rowOnTranslate = remember(item, onTranslate) { { onTranslate(item) } }
                val rowOnLongPress = remember(item, onLongPress) { { onLongPress(item) } }
                ChatMessageBubble(
                    item = item,
                    onRetry = rowOnRetry,
                    onLinkTap = onLinkTap,
                    imageBytesResolver = imageBytesResolver,
                    previews = previews,
                    mapSnapshotBytesResolver = mapSnapshotBytesResolver,
                    onRequestMapSnapshot = onRequestMapSnapshot,
                    onRetryMapSnapshot = onRetryMapSnapshot,
                    onTapReaction = rowOnTapReaction,
                    onOpenReactionDetails = rowOnOpenReactionDetails,
                    failedOutgoingReactions = state.failedOutgoingReactionsByMessageID[item.id].orEmpty(),
                    onRetryReaction = onRetryReaction,
                    onDeleteReaction = onDeleteReaction,
                    translationPhase = if (item.envelope.isOutgoing) {
                        null
                    } else {
                        translationPhase(item.id)
                    },
                    translationOffer = translationOffer,
                    onTranslate = rowOnTranslate,
                    playbackScope = playbackScope,
                    searchTokens = searchHighlight.tokensFor(item.id),
                    isSearchFocused = searchHighlight.isFocused(item.id),
                    searchPulseCount = searchHighlight.focusPulseCount,
                    modifier = Modifier.messageBubbleLongPress(onLongPress = rowOnLongPress),
                )
            }
        }
        if (state.isLoadingOlder) {
            item(key = LOADING_OLDER_KEY, contentType = CONTENT_TYPE_LOADING) {
                Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
        }
    }
}

@Composable
internal fun NearBottomReporter(listState: LazyListState, onChanged: (Boolean) -> Unit, enabled: Boolean = true) {
    val nearBottom by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex <= ChatThreadConstants.NEAR_BOTTOM_ITEM_THRESHOLD }
    }
    val latestOnChanged by rememberUpdatedState(onChanged)
    LaunchedEffect(listState, enabled) {
        if (enabled) snapshotFlow { nearBottom }.distinctUntilChanged().collect { latestOnChanged(it) }
    }
}

@Composable
internal fun NearTopPaginationTrigger(
    listState: LazyListState,
    hasMore: Boolean,
    isLoadingOlder: Boolean,
    onNearTop: () -> Unit,
) {
    val nearTop by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= info.totalItemsCount - 1 - ChatThreadConstants.NEAR_TOP_PREFETCH_DISTANCE
        }
    }
    val latestHasMore by rememberUpdatedState(hasMore)
    val latestIsLoadingOlder by rememberUpdatedState(isLoadingOlder)
    val latestOnNearTop by rememberUpdatedState(onNearTop)
    LaunchedEffect(listState) {
        snapshotFlow { nearTop }.distinctUntilChanged().collect { atTop ->
            if (atTop && latestHasMore && !latestIsLoadingOlder) latestOnNearTop()
        }
    }
}

@Composable
internal fun NearBottomPaginationTrigger(
    listState: LazyListState,
    hasMoreNewer: Boolean,
    isLoadingNewer: Boolean,
    onNearBottom: () -> Unit,
) {
    val nearBottom by remember(listState) {
        derivedStateOf {
            listState.firstVisibleItemIndex <= ChatThreadConstants.NEAR_TOP_PREFETCH_DISTANCE
        }
    }
    val latestHasMoreNewer by rememberUpdatedState(hasMoreNewer)
    val latestIsLoadingNewer by rememberUpdatedState(isLoadingNewer)
    val latestOnNearBottom by rememberUpdatedState(onNearBottom)
    LaunchedEffect(listState) {
        snapshotFlow { nearBottom }.distinctUntilChanged().collect { atBottom ->
            if (atBottom && latestHasMoreNewer && !latestIsLoadingNewer) latestOnNearBottom()
        }
    }
}

@Composable
internal fun ScrollCommandEffect(
    listState: LazyListState,
    command: ScrollCommand?,
    items: List<MessageItem>,
    onSettled: () -> Unit,
    itemIndexByID: Map<Uuid, Int> = emptyMap(),
) {
    val reduceMotion = rememberReduceMotion()
    val latestOnSettled by rememberUpdatedState(onSettled)
    LaunchedEffect(command?.token) {
        when (command) {
            is ScrollCommand.ToBottom ->
                if (reduceMotion) listState.scrollToItem(0) else listState.animateScrollToItem(0)
            is ScrollCommand.ToMessage -> {
                val chronological = itemIndexByID[command.messageID]
                    ?: items.indexOfFirst { it.id == command.messageID }
                if (chronological >= 0) {
                    val index = items.size - 1 - chronological
                    if (command.animated) listState.animateScrollToItem(index) else listState.anchorToTop(index)
                }
            }
            null -> return@LaunchedEffect
        }
        latestOnSettled()
    }
}

internal suspend fun LazyListState.anchorToTop(index: Int) {
    scrollToItem(index)
    val info = snapshotFlow { layoutInfo }.first { it.visibleItemsInfo.isNotEmpty() }
    val row = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    val viewport = info.viewportEndOffset - info.viewportStartOffset
    val spaceAbove = viewport - row.size
    if (spaceAbove > 0) scrollBy(-spaceAbove.toFloat())
}

internal fun threadRowShowsUnavailableCaption(hasDto: Boolean): Boolean = !hasDto

@Composable
private fun UnavailableMessageCaption() {
    val accessibility = stringResource(R.string.chats_message_unavailable_accessibility)
    Text(
        text = stringResource(R.string.chats_message_unavailable),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { contentDescription = accessibility },
    )
}

const val THREAD_LIST_TEST_TAG = "chat-thread-list"

private const val CONTENT_TYPE_MESSAGE = "message"
private const val CONTENT_TYPE_UNAVAILABLE = "unavailable"
private const val CONTENT_TYPE_LOADING = "loading-older"
private const val LOADING_OLDER_KEY = "loading-older"
private const val LOADING_NEWER_KEY = "loading-newer"
