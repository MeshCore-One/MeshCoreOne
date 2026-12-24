package one.meshcore.chat.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.channel.channelDisplayName
import one.meshcore.chat.ChatConstants
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatThreadRenderState
import one.meshcore.chat.ChatThreadViewModel
import one.meshcore.chat.ComposerState
import one.meshcore.chat.ComposerViewModel
import one.meshcore.chat.MessageFragment
import one.meshcore.chat.cleanup
import one.meshcore.chat.composerShowsEncryptedLock
import one.meshcore.chat.notifyConversationsChanged
import one.meshcore.chat.text.LinkTarget
import one.meshcore.chat.translation.TranslationTargetPreference
import one.meshcore.chat.translation.platformPreferredLanguage
import one.meshcore.chat.translation.presentMessageTranslation
import one.meshcore.contact.ContactServiceEvent
import one.meshcore.contact.displayName
import one.meshcore.core.resources.R
import one.meshcore.map.resolveMapIsDark
import one.meshcore.map.ui.LocalMapColorSchemePreference
import one.meshcore.mecp.MECPCatalog
import one.meshcore.mecp.currentMecpLanguage
import one.meshcore.model.Uuid
import one.meshcore.theme.LocalUseDarkTheme
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.formatTemplate

@Composable
fun ChatThreadRoot(
    viewModel: ChatThreadScreenViewModel,
    conversationID: ChatConversationID,
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onLinkTap: (LinkTarget) -> Unit = {},
    channel: ChannelDto? = null,
    contact: ContactDto? = null,
    onOpenContactChat: (String) -> Unit = {},
    onOpenContactInfo: (String) -> Unit = {},
) {
    val platformUiBridge = LocalActivityUiHost.current
    val hasLiveSession by viewModel.hasLiveSession.collectAsStateWithLifecycle()
    val connection by viewModel.connectionState.collectAsStateWithLifecycle()
    val ownsLiveRadio by viewModel.ownsLiveRadio.collectAsStateWithLifecycle()
    val liveChannel by viewModel.liveChannel.collectAsStateWithLifecycle()
    val liveContact by viewModel.liveContact.collectAsStateWithLifecycle()
    val activeChannel = liveChannel ?: channel
    val activeContact = liveContact ?: contact
    val isEncrypted = composerShowsEncryptedLock(conversationID, activeChannel)
    if (!hasLiveSession) {
        DisconnectedThread(
            title = title,
            isEncrypted = isEncrypted,
            channel = activeChannel,
            onBack = onBack,
            modifier = modifier,
        )
        return
    }

    val directPathLabel = stringResource(R.string.chats_message_path_direct)
    val floodPathLabel = stringResource(R.string.chats_message_path_flood)
    val unknownSenderLabel = stringResource(R.string.chats_message_sender_unknown)
    val isDark = LocalUseDarkTheme.current
    val mapBasemapIsDark = resolveMapIsDark(LocalMapColorSchemePreference.current, isDark)
    val displayConfig = remember(isDark, mapBasemapIsDark, directPathLabel, floodPathLabel, unknownSenderLabel) {
        ChatThreadDisplayConfig(
            isDark = isDark,
            mapBasemapIsDark = mapBasemapIsDark,
            directPathLabel = directPathLabel,
            floodPathLabel = floodPathLabel,
            unknownSenderLabel = unknownSenderLabel,
        )
    }
    LaunchedEffect(viewModel, displayConfig) {
        viewModel.updateDisplayConfig(displayConfig)
    }

    val pendingScroll = LocalPendingChatScroll.current
    LaunchedEffect(viewModel, pendingScroll) {
        viewModel.bindPendingScroll(pendingScroll)
    }

    val currentOnBack by rememberUpdatedState(onBack)
    val slotWasReassigned by viewModel.slotWasReassigned.collectAsStateWithLifecycle()
    LaunchedEffect(slotWasReassigned) {
        leaveReassignedSlot(
            reassigned = slotWasReassigned,
            clear = { viewModel.clearComposerIfReassigned() },
            leave = { currentOnBack() },
        )
    }

    val renderState by viewModel.threadRenderState.collectAsStateWithLifecycle()
    val searchState by viewModel.searchState.collectAsStateWithLifecycle()
    val displayPrefs by viewModel.displayPreferences.collectAsStateWithLifecycle()
    val networkOffline by viewModel.networkOffline.collectAsStateWithLifecycle()
    val translationPrefs by viewModel.translationTargetPreferences.collectAsStateWithLifecycle()
    val battery by viewModel.battery.collectAsStateWithLifecycle()
    val batteryOcvArray by viewModel.batteryOcvArray.collectAsStateWithLifecycle()
    val defaultFloodScopeName by viewModel.defaultFloodScopeNameState.collectAsStateWithLifecycle()
    val preferredTranslationLanguage = remember(translationPrefs.languageRawValue) {
        TranslationTargetPreference(translationPrefs.languageRawValue)
            .resolvedLanguageCode(platformPreferredLanguage())
    }
    val translationOffer = remember(
        translationPrefs.translationOffersEnabled,
        preferredTranslationLanguage,
        viewModel.languageCache,
    ) {
        TranslationOfferConfig(
            enabled = translationPrefs.translationOffersEnabled,
            preferredLanguageCode = preferredTranslationLanguage,
            languageCache = viewModel.languageCache,
        )
    }
    val mecpLanguage = currentMecpLanguage()
    val currentOnLinkTap by rememberUpdatedState(onLinkTap)
    val currentOnOpenContactChat by rememberUpdatedState(onOpenContactChat)
    val currentOnOpenContactInfo by rememberUpdatedState(onOpenContactInfo)
    val currentTranslationPrefs by rememberUpdatedState(translationPrefs)
    val currentMecpLanguage by rememberUpdatedState(mecpLanguage)
    val currentUiBridge by rememberUpdatedState(platformUiBridge)

    val isReady = ownsLiveRadio && connection.isReady
    val unnamedChannelTemplate = stringResource(R.string.chats_channel_default_name)
    val mapDisplayPreferences = viewModel.mapDisplayPreferences()
    val deviceHashSize = viewModel.deviceHashSize()
    val supportsChannelData = viewModel.supportsChannelData()
    val actions = remember(viewModel) {
        ChatThreadActions(
            onTextChange = viewModel::setComposerText,
            onSend = viewModel::sendComposerMessage,
            onNearTop = viewModel::loadOlderMessages,
            onNearBottomLoadNewer = viewModel::loadNewerMessages,
            onNearBottomChanged = viewModel::setNearBottom,
            onScrollToBottom = viewModel::requestScrollToBottom,
            onPinToBottom = viewModel::requestPinToBottom,
            onRetry = { id -> viewModel.retryMessage(id) },
            onDelete = viewModel::deleteMessage,
            onClearError = viewModel::clearError,
            onClearSendError = viewModel::clearSendError,
            onClearErrorBanner = viewModel::clearErrorBanner,
            onReactionFailed = viewModel::surfaceReactionFailure,
            onDividerTargetConsumed = viewModel::consumeAnchor,
            onBack = { currentOnBack() },
            onReply = viewModel::replyToMessage,
            onFocusComposer = viewModel::requestComposerFocusNow,
            onInsertShared = viewModel::insertSharedText,
            onQuickReply = viewModel::insertQuickReplyText,
            onSendAgain = { id -> viewModel.retryMessage(id, isResend = true) },
            onSendImage = viewModel::sendMessageAdmitting,
            onWillSendImage = viewModel::requestScrollToBottom,
            onActivateSearch = viewModel::activateSearch,
            onSearchQueryChange = viewModel::updateSearchQuery,
            onStepOlderSearch = viewModel::stepOlderSearchMatch,
            onStepNewerSearch = viewModel::stepNewerSearchMatch,
            onOpenSearchResults = { viewModel.setSearchResultsSheetShowing(true) },
            onDismissSearchResults = { viewModel.setSearchResultsSheetShowing(false) },
            onSelectSearchHit = viewModel::selectSearchHit,
            onDismissSearch = viewModel::dismissSearch,
        )
    }
    val dependencies = remember(
        viewModel,
        translationOffer,
        displayPrefs.replyWithQuote,
        displayPrefs.pixelPaintShowsGrid,
        mapDisplayPreferences,
        deviceHashSize,
        supportsChannelData,
        isReady,
        battery,
        batteryOcvArray,
        defaultFloodScopeName,
    ) {
        ChatThreadScreenDependencies(
            onLinkTap = { target -> currentOnLinkTap(target) },
            fetchMessage = viewModel::fetchMessage,
            fetchRepeats = viewModel::fetchMessageRepeats,
            previews = MessagePreviewActions(
                previewImageBytes = viewModel::previewImageBytes,
                onManualPreviewFetch = viewModel::manualPreviewFetch,
                onRequestPreviewFetch = viewModel::requestPreviewFetch,
                onRetryPreviewFetch = viewModel::retryPreviewFetch,
                onInlineImageLoadFailed = viewModel::onInlineImageLoadFailed,
            ),
            onChannelDeleted = {
                // Empty the composer before teardown so flushDraft cannot re-save text onto the vacated slot.
                viewModel.setComposerText("")
                currentOnBack()
            },
            onChannelMessagesCleared = viewModel::handleChannelMessagesCleared,
            onChannelSenderBlocked = viewModel::handleChannelSenderBlocked,
            onChannelInfoDismiss = viewModel::refreshChannelAfterInfoDismiss,
            onOpenContactChat = { contactId -> currentOnOpenContactChat(contactId) },
            onOpenContactInfo = { contactId -> currentOnOpenContactInfo(contactId) },
            messageAvailable = viewModel::messageAvailable,
            translationPhase = { null },
            translationOffer = translationOffer,
            onTranslate = { item ->
                val presented = MECPCatalog.presentedReading(translationSourceText(item.content), currentMecpLanguage)
                presentMessageTranslation(
                    preferences = currentTranslationPrefs,
                    text = presented.display,
                    presentSystemTranslation = currentUiBridge::presentSystemTranslation,
                )
            },
            onSheetTranslate = { item ->
                val presented = MECPCatalog.presentedReading(translationSourceText(item.content), currentMecpLanguage)
                presentMessageTranslation(
                    preferences = currentTranslationPrefs,
                    text = presented.display,
                    presentSystemTranslation = currentUiBridge::presentSystemTranslation,
                )
            },
            savedContactsFlow = viewModel.savedContacts,
            recentEmojisFlow = viewModel.recentEmojis,
            frequentEmojisFlow = viewModel.frequentEmojis,
            onReact = viewModel::reactToMessage,
            mapSnapshotStore = viewModel::mapSnapshotStore,
            locationService = viewModel::locationService,
            nodeCoordinate = viewModel::nodeCoordinate,
            userLocation = viewModel::userLocation,
            channelInfoDependencies = viewModel::channelInfoDependencies,
            loadSavedChannel = viewModel::loadSavedChannelForInfo,
            reactionStore = viewModel::reactionDetailsOrSessionStore,
            loadEmojiCatalog = viewModel::loadEmojiCatalog,
            contactService = viewModel::contactService,
            contactStore = viewModel::contactStore,
            radioId = viewModel::currentRadioId,
            localNodeName = viewModel::localNodeNameForActiveRadio,
            replyWithQuote = displayPrefs.replyWithQuote,
            fetchDiscoveredRepeaters = viewModel::fetchDiscoveredRepeaters,
            mapDisplayPreferences = mapDisplayPreferences,
            selfPublicKey = viewModel::selfPublicKey,
            deviceHashSize = deviceHashSize,
            supportsChannelData = supportsChannelData,
            pixelPaintShowsGrid = displayPrefs.pixelPaintShowsGrid,
            onPixelPaintShowsGridChange = viewModel::setPixelPaintShowsGrid,
            quickRepliesStore = viewModel.quickRepliesStore,
            isRadioConnected = isReady,
            battery = battery,
            batteryOcvArray = batteryOcvArray,
            defaultFloodScopeName = defaultFloodScopeName,
        )
    }

    ChatThreadScreen(
        screenState = ChatThreadScreenState(
            thread = renderState,
            search = searchState,
            title = threadHeaderTitle(
                activeContact,
                activeChannel,
                title,
                unnamedChannelName = { index -> formatTemplate(unnamedChannelTemplate, listOf(index)) },
            ),
            isReady = isReady,
            isEncrypted = isEncrypted,
            channel = activeChannel,
            contact = activeContact,
            isNetworkOffline = networkOffline,
            conversationID = conversationID,
        ),
        actions = actions,
        modifier = modifier,
        dependencies = dependencies,
        composerStateFlow = viewModel.composerState,
        channelRichDraftFlow = viewModel.channelRichDraft,
    )
}

@Composable
private fun DisconnectedThread(
    title: String,
    isEncrypted: Boolean,
    channel: ChannelDto?,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    ChatThreadScreen(
        screenState = ChatThreadScreenState(
            thread = ChatThreadRenderState.EMPTY.copy(
                phase = one.meshcore.chat.ChatRenderState.LoadPhase.LOADED,
            ),
            composer = ComposerState(maxBytes = ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES),
            title = title,
            isReady = false,
            isEncrypted = isEncrypted,
            channel = channel,
        ),
        actions = idleChatThreadActions(onBack),
        modifier = modifier,
    )
}

internal data class ChatReplyRequest(
    val hasMessage: Boolean,
    val isChannel: Boolean,
    val senderNodeName: String?,
    val contactName: String?,
    val unknownLabel: String,
    val messageText: String,
    val currentDraft: String,
    val replyWithQuote: Boolean,
)

internal fun translationSourceText(content: List<MessageFragment>): String =
    content.filterIsInstance<MessageFragment.Text>().joinToString("\n") { it.payload.raw }

internal fun applyChatReply(request: ChatReplyRequest, apply: (String) -> Unit) {
    if (!request.hasMessage) return
    val name = chatReplyMentionName(
        isChannel = request.isChannel,
        senderNodeName = request.senderNodeName,
        contactName = request.contactName,
        unknownLabel = request.unknownLabel,
    )
    apply(
        chatReplyText(
            mentionName = name,
            messageText = request.messageText,
            currentDraft = request.currentDraft,
            replyWithQuote = request.replyWithQuote,
        ),
    )
}

internal suspend fun applyChannelInfoDismiss(
    current: ChannelDto?,
    radioId: Uuid?,
    hasService: Boolean,
    load: suspend (Uuid, Int) -> ChannelDto?,
    assign: (ChannelDto) -> Unit,
) {
    if (current != null && radioId != null && hasService) {
        assign(channelAfterInfoDismiss(current, load(radioId, current.index)))
    }
}

internal fun leaveReassignedSlot(reassigned: Boolean, clear: () -> Unit, leave: () -> Unit) {
    if (!reassigned) return
    clear()
    leave()
}

internal fun clearComposerIfReassigned(reassigned: Boolean, clear: () -> Unit) {
    if (reassigned) clear()
}

internal fun slotGenerationFor(generations: Map<ChatConversationID, Int>, id: ChatConversationID): Int =
    generations[id] ?: 0

internal fun chatEnvUserName(name: String?): String = name ?: ""

internal fun chatEnvShowsMapPreviews(enabled: Boolean, suppressed: Boolean): Boolean = enabled && !suppressed

internal suspend fun <T> refreshLiveContact(id: Uuid?, signal: Int, load: suspend (Uuid) -> T?, assign: (T) -> Unit) {
    if (id == null || signal == 0) return
    val loaded = load(id) ?: return
    currentCoroutineContext().ensureActive()
    assign(loaded)
}

internal suspend fun collectClearedContacts(events: Flow<ContactServiceEvent>?, onCleared: suspend (Uuid) -> Unit) {
    val live = events ?: return
    live.collect { event ->
        if (event is ContactServiceEvent.MessagesCleared) onCleared(event.contactID)
    }
}

internal suspend fun startThreadCollection(
    canCollect: Boolean,
    isLoaded: Boolean,
    start: suspend () -> Unit,
    refresh: suspend () -> Unit,
    stop: () -> Unit = {},
) {
    if (canCollect) {
        start()
        if (isLoaded) refresh()
    } else {
        stop()
    }
}

@Immutable
data class ChatThreadActions(
    val onTextChange: (String) -> Unit,
    val onSend: () -> Unit,
    val onNearTop: () -> Unit,
    val onNearBottomLoadNewer: () -> Unit = {},
    val onNearBottomChanged: (Boolean) -> Unit,
    val onScrollToBottom: () -> Unit,
    val onPinToBottom: () -> Unit = {},
    val onRetry: (Uuid) -> Unit,
    val onDelete: (Uuid) -> Unit,
    val onClearError: () -> Unit,
    val onClearSendError: () -> Unit,
    val onClearErrorBanner: () -> Unit = {},
    val onBack: () -> Unit,
    val onReply: (Uuid) -> Unit = {},
    val onFocusComposer: () -> Unit = {},
    val onInsertShared: (String) -> Unit = {},
    val onQuickReply: (String) -> Unit = onInsertShared,
    val onSendAgain: (Uuid) -> Unit = {},
    val onReactionFailed: (Throwable) -> Unit = {},
    val onDividerTargetConsumed: () -> Unit = {},
    val onSendImage: suspend (String) -> Boolean = { false },
    val onWillSendImage: () -> Unit = {},
    val onActivateSearch: (() -> Unit)? = null,
    val onSearchQueryChange: (String) -> Unit = {},
    val onStepOlderSearch: () -> Unit = {},
    val onStepNewerSearch: () -> Unit = {},
    val onOpenSearchResults: () -> Unit = {},
    val onDismissSearchResults: () -> Unit = {},
    val onSelectSearchHit: (Int) -> Unit = {},
    val onDismissSearch: () -> Unit = {},
)

fun idleChatThreadActions(onBack: () -> Unit) = ChatThreadActions(
    onTextChange = {},
    onSend = {},
    onNearTop = {},
    onNearBottomChanged = {},
    onScrollToBottom = {},
    onRetry = {},
    onDelete = {},
    onClearError = {},
    onClearSendError = {},
    onBack = onBack,
)

// Must not use the composable scope: Compose cancels it in the same pass as onDispose,
// dropping draft flushes and leaving the active-conversation claim stuck.
internal fun disposeChatThread(
    teardownScope: CoroutineScope?,
    composer: ComposerViewModel,
    viewModel: ChatThreadViewModel,
) {
    composer.close()
    teardownScope?.launch {
        composer.flushDraft()
        viewModel.notifyConversationsChanged()
    }
    viewModel.cleanup()
}

internal fun threadHeaderTitle(
    contact: ContactDto?,
    channel: ChannelDto?,
    fallback: String,
    unnamedChannelName: (Int) -> String,
): String = contact?.displayName?.takeIf { it.isNotEmpty() }
    ?: channel?.let { channelDisplayName(it.name, it.index, unnamedChannelName) }?.takeIf { it.isNotEmpty() }
    ?: fallback

internal fun channelAfterInfoDismiss(current: ChannelDto, fetched: ChannelDto?): ChannelDto = fetched ?: current
