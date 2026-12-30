package one.meshcore.chat.ui

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessageRepeatDto
import one.meshcore.channel.ChannelInfoController
import one.meshcore.chat.ChannelSenderTableStore
import one.meshcore.chat.ChannelSenderTables
import one.meshcore.chat.ChatConstants
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatErrorMessages
import one.meshcore.chat.ChatPopulateMode
import one.meshcore.chat.ChatThreadRenderState
import one.meshcore.chat.ChatThreadViewModel
import one.meshcore.chat.ComposerState
import one.meshcore.chat.ComposerViewModel
import one.meshcore.chat.EnvInputs
import one.meshcore.chat.ImageReference
import one.meshcore.chat.MessageItem
import one.meshcore.chat.MessagePathLabels
import one.meshcore.chat.applyEnvInputs
import one.meshcore.chat.channelAwareSenderResolver
import one.meshcore.chat.clearError
import one.meshcore.chat.clearErrorBanner
import one.meshcore.chat.clearSendError
import one.meshcore.chat.consumeAnchor
import one.meshcore.chat.deleteMessage
import one.meshcore.chat.deleteReaction
import one.meshcore.chat.deliverPendingScrollRequest
import one.meshcore.chat.handleChannelSenderBlocked
import one.meshcore.chat.handleMessagesCleared
import one.meshcore.chat.insertQuickReply
import one.meshcore.chat.insertShared
import one.meshcore.chat.jumpToMessageForSearch
import one.meshcore.chat.launchAction
import one.meshcore.chat.loadInitial
import one.meshcore.chat.loadNewerMessages
import one.meshcore.chat.loadOlderMessages
import one.meshcore.chat.manualPreviewFetch
import one.meshcore.chat.messageByID
import one.meshcore.chat.onInlineImageLoadFailed
import one.meshcore.chat.pathdetail.loadContacts
import one.meshcore.chat.previewImageBytes
import one.meshcore.chat.reactions.EmojiCatalog
import one.meshcore.chat.reactions.ReactionSendResult
import one.meshcore.chat.reactions.ReactionStore
import one.meshcore.chat.reactions.reactionSenderName
import one.meshcore.chat.refreshSenderNames
import one.meshcore.chat.requestPinToBottom
import one.meshcore.chat.requestPreviewFetch
import one.meshcore.chat.requestScrollToBottom
import one.meshcore.chat.retryMessage
import one.meshcore.chat.retryPreviewFetch
import one.meshcore.chat.retryReaction
import one.meshcore.chat.scrollToMessage
import one.meshcore.chat.sendMessage
import one.meshcore.chat.sendMessageAdmitting
import one.meshcore.chat.setNearBottom
import one.meshcore.chat.start
import one.meshcore.chat.stop
import one.meshcore.chat.suppressesMapPreviews
import one.meshcore.chat.surfaceReactionFailure
import one.meshcore.chat.translation.MessageLanguageCache
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.UserLocation
import one.meshcore.contact.collectContactUiReloads
import one.meshcore.contact.events
import one.meshcore.contact.utf8BytePrefix
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.MapSnapshotStore
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.meshseq.ChannelRichDraft
import one.meshcore.model.Uuid
import one.meshcore.navigation.ChannelRef
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.ContactRef
import one.meshcore.quickreplies.QuickRepliesStore
import one.meshcore.settings.ChatDisplayPreferences
import one.meshcore.settings.TranslationTargetPreferences
import one.meshcore.ui.ChatDestination

private const val MILLIS_PER_SECOND = 1_000.0
private const val KEY_CHAT_ROUTE_KIND = "chatThreadRouteKind"
private const val KEY_CHAT_ROUTE_ID = "chatThreadRouteId"
private const val KEY_CHAT_ROUTE_REF_KIND = "chatThreadRouteRefKind"
private const val KEY_CHAT_ROUTE_TITLE = "chatThreadRouteTitle"
private const val KEY_CHAT_ROUTE_CONNECTED = "chatThreadRouteConnected"
private const val ROUTE_KIND_DIRECT = "direct"
private const val ROUTE_KIND_CHANNEL = "channel"
private const val ROUTE_KIND_ROOM = "room"
private const val REF_KIND_ID = "id"
private const val REF_KIND_PUBLIC_KEY = "pk"
private const val REF_KIND_SLOT = "slot"

@Suppress("TooManyFunctions")
class ChatThreadScreenViewModel(
    val route: ChatRoute,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val resolveDestination: suspend (ChatRoute) -> ChatDestination? = { null },
    private val liveStores: ChatThreadLiveStores = ChatThreadLiveStores(),
    private val radioPorts: ChatThreadRadioPorts = ChatThreadRadioPorts(),
    val connectionState: StateFlow<RadioConnectionState> = MutableStateFlow(RadioConnectionState.Disconnected.Idle),
    private val dataRestoredGeneration: StateFlow<Int> = MutableStateFlow(0),
    private val errorMessagesProvider: () -> ChatErrorMessages = { EMPTY_ERROR_MESSAGES },
    private val teardownScope: CoroutineScope? = null,
    private val searchErrorText: () -> String = { "" },
    private val searchMessageUnavailableText: () -> String = { "" },
) : ViewModel() {
    @AssistedInject
    constructor(
        @Assisted route: ChatRoute,
        @Assisted savedStateHandle: SavedStateHandle,
        appContext: Context,
        appState: AppSessionCoordinator,
        stores: ChatThreadStoreCollaborators,
        radio: ChatThreadRadioCollaborators,
    ) : this(
        route = route,
        savedStateHandle = savedStateHandle,
        resolveDestination = { target ->
            resolveChatDestination(
                route = target,
                appContext = appContext,
                contactStore = stores.contactStore,
                conversationListStore = stores.conversationListStore,
                activeRadioId = stores.activePartition.currentRadioId(),
            )
        },
        liveStores = stores.toLiveStores(),
        radioPorts = radio.toRadioPorts(),
        connectionState = appState.connectionState,
        dataRestoredGeneration = stores.activePartition.dataRestoredGeneration,
        errorMessagesProvider = { resolveChatErrorMessages(appContext) },
        teardownScope = radio.appScope,
        searchErrorText = { appContext.getString(R.string.chats_search_error) },
        searchMessageUnavailableText = { appContext.getString(R.string.chats_search_message_unavailable) },
    )

    private data class ThreadKey(val conversationID: ChatConversationID, val restoreGeneration: Int)

    private class ActiveThreadSessionRefs(var destination: ChatDestination, var senderTables: ChannelSenderTables)

    private class ActiveThreadSession(
        val key: ThreadKey,
        val radioID: Uuid,
        val threadVm: ChatThreadViewModel,
        val composerVm: ComposerViewModel,
        val scope: CoroutineScope,
        private val refs: ActiveThreadSessionRefs,
    ) {
        var destination: ChatDestination
            get() = refs.destination
            set(value) {
                refs.destination = value
            }
        var senderTables: ChannelSenderTables
            get() = refs.senderTables
            set(value) {
                refs.senderTables = value
            }
    }

    val errorMessages: ChatErrorMessages get() = errorMessagesProvider()

    private var currentRoute: ChatRoute = restoreChatRoute(savedStateHandle) ?: route
    private val _destination = MutableStateFlow<ChatDestination?>(null)
    val destination: StateFlow<ChatDestination?> = _destination.asStateFlow()

    private val _rebindGeneration = MutableStateFlow(dataRestoredGeneration.value)
    val rebindGeneration: StateFlow<Int> = _rebindGeneration.asStateFlow()

    private val displayConfig = MutableStateFlow(ChatThreadDisplayConfig())
    private var pendingScrollSource: PendingChatScroll? = null
    private var pendingScrollJob: Job? = null

    private val _hasLiveSession = MutableStateFlow(false)
    val hasLiveSession: StateFlow<Boolean> = _hasLiveSession.asStateFlow()

    private val _threadRenderState = MutableStateFlow(ChatThreadRenderState.EMPTY)
    val threadRenderState: StateFlow<ChatThreadRenderState> = _threadRenderState.asStateFlow()

    private val _composerState = MutableStateFlow(
        ComposerState(maxBytes = ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES),
    )
    val composerState: StateFlow<ComposerState> = _composerState.asStateFlow()

    private val _channelRichDraft = MutableStateFlow<ChannelRichDraft?>(null)
    val channelRichDraft: StateFlow<ChannelRichDraft?> = _channelRichDraft.asStateFlow()

    private val _liveChannel = MutableStateFlow<ChannelDto?>(null)
    val liveChannel: StateFlow<ChannelDto?> = _liveChannel.asStateFlow()

    private val _liveContact = MutableStateFlow<ContactDto?>(null)
    val liveContact: StateFlow<ContactDto?> = _liveContact.asStateFlow()

    private val _savedContacts = MutableStateFlow<List<ContactDto>>(emptyList())
    val savedContacts: StateFlow<List<ContactDto>> = _savedContacts.asStateFlow()

    private val _recentEmojis = MutableStateFlow(liveStores.recentEmojisStore.recentEmojis)
    val recentEmojis: StateFlow<List<String>> = _recentEmojis.asStateFlow()

    private val _frequentEmojis = MutableStateFlow(liveStores.frequentEmojisStore.recentEmojis)
    val frequentEmojis: StateFlow<List<String>> = _frequentEmojis.asStateFlow()

    private val _ownsLiveRadio = MutableStateFlow(false)
    val ownsLiveRadio: StateFlow<Boolean> = _ownsLiveRadio.asStateFlow()

    private val _isChannelUnslotted = MutableStateFlow(false)
    val isChannelUnslotted: StateFlow<Boolean> = _isChannelUnslotted.asStateFlow()

    val displayPreferences: StateFlow<ChatDisplayPreferences> get() = radioPorts.displayPreferences
    val translationTargetPreferences: StateFlow<TranslationTargetPreferences>
        get() = radioPorts.translationTargetPreferences?.state ?: DEFAULT_TRANSLATION_PREFS
    val networkOffline: StateFlow<Boolean> get() = radioPorts.networkOffline
    val localNodeNameState: StateFlow<String?> get() = radioPorts.localNodeNameState
    val defaultFloodScopeNameState: StateFlow<String?> get() = radioPorts.defaultFloodScopeNameState
    val quickRepliesStore: QuickRepliesStore? get() = radioPorts.quickRepliesStore
    val battery: StateFlow<BatteryInfo?> get() = radioPorts.battery
    val batteryOcvArray: StateFlow<List<Int>> get() = radioPorts.batteryOcvArray
    val languageCache: MessageLanguageCache? get() = radioPorts.languageCache

    internal val searchController = ChatSearchController(
        scope = viewModelScope,
        searchErrorMessage = searchErrorText,
        messageUnavailableMessage = searchMessageUnavailableText,
    )
    val searchState: StateFlow<ChatSearchUiState> get() = searchController.state

    private var activeSession: ActiveThreadSession? = null

    init {
        viewModelScope.launch {
            liveStores.recentEmojisStore.load()
            liveStores.frequentEmojisStore.load()
            _recentEmojis.value = liveStores.recentEmojisStore.recentEmojis
            _frequentEmojis.value = liveStores.frequentEmojisStore.recentEmojis
        }
        viewModelScope.launch {
            _destination.value = resolveDestination(currentRoute)
        }
        viewModelScope.launch {
            dataRestoredGeneration.drop(1).collectLatest { gen ->
                _rebindGeneration.value = gen
                _destination.value = null
                _destination.value = resolveDestination(currentRoute)
            }
        }
        viewModelScope.launch {
            combine(_destination, _rebindGeneration) { resolved, restoreGen -> resolved to restoreGen }
                .collect { (resolved, restoreGen) ->
                    reconcileThreadSession(resolved, restoreGen)
                }
        }
    }

    suspend fun updateRoute(newRoute: ChatRoute) {
        if (newRoute == currentRoute) return
        currentRoute = newRoute
        saveChatRoute(savedStateHandle, newRoute)
        resolveDestination(newRoute)?.let { _destination.value = it }
    }

    suspend fun refreshDestination() {
        resolveDestination(currentRoute)?.let { _destination.value = it }
    }

    fun updateDisplayConfig(config: ChatThreadDisplayConfig) {
        if (displayConfig.value == config) return
        displayConfig.value = config
        activeSession?.let { session ->
            session.threadVm.applyEnvInputs()
            session.threadVm.refreshSenderNames()
        }
    }

    fun bindPendingScroll(pendingScroll: PendingChatScroll) {
        if (pendingScrollSource === pendingScroll && pendingScrollJob?.isActive == true) return
        pendingScrollSource = pendingScroll
        pendingScrollJob?.cancel()
        pendingScrollJob = viewModelScope.launch {
            activeSession?.threadVm?.deliverPendingScrollRequest()
            pendingScroll.requests.collect {
                activeSession?.threadVm?.deliverPendingScrollRequest()
            }
        }
    }

    fun setComposerText(text: String) {
        activeSession?.composerVm?.setText(text)
    }

    fun sendComposerMessage() {
        val session = activeSession ?: return
        if (_liveChannel.value?.isSlotted == false) return
        session.composerVm.send(isReadyNow(session.radioID))
    }

    fun requestComposerFocusNow() {
        activeSession?.composerVm?.requestFocusNow()
    }

    fun insertSharedText(text: String) {
        activeSession?.composerVm?.insertShared(text)
    }

    fun insertQuickReplyText(text: String) {
        activeSession?.composerVm?.insertQuickReply(text)
    }

    fun loadOlderMessages() {
        activeSession?.threadVm?.launchAction { loadOlderMessages() }
    }

    fun loadNewerMessages() {
        activeSession?.threadVm?.launchAction { loadNewerMessages() }
    }

    fun activateSearch() {
        searchController.activate()
    }

    fun updateSearchQuery(query: String) {
        searchController.updateQuery(query)
    }

    fun stepOlderSearchMatch() {
        searchController.stepOlder()
    }

    fun stepNewerSearchMatch() {
        searchController.stepNewer()
    }

    fun selectSearchHit(index: Int) {
        searchController.selectHit(index)
    }

    fun setSearchResultsSheetShowing(showing: Boolean) {
        searchController.setShowingResultsSheet(showing)
    }

    fun dismissSearch() {
        searchController.dismiss()
    }

    fun setNearBottom(nearBottom: Boolean) {
        activeSession?.threadVm?.setNearBottom(nearBottom)
    }

    fun requestScrollToBottom() {
        activeSession?.threadVm?.requestScrollToBottom()
    }

    fun requestPinToBottom() {
        activeSession?.threadVm?.requestPinToBottom()
    }

    fun retryMessage(id: Uuid, isResend: Boolean = false) {
        if (_liveChannel.value?.isSlotted == false) return
        activeSession?.threadVm?.launchAction { retryMessage(id, isResend = isResend) }
    }

    fun deleteMessage(id: Uuid) {
        activeSession?.threadVm?.launchAction { deleteMessage(id) }
    }

    fun retryReaction(reactionID: Uuid) {
        if (_liveChannel.value?.isSlotted == false) return
        activeSession?.threadVm?.launchAction { retryReaction(reactionID) }
    }

    fun deleteReaction(reactionID: Uuid) {
        activeSession?.threadVm?.launchAction { deleteReaction(reactionID) }
    }

    fun clearError() {
        activeSession?.threadVm?.clearError()
    }

    fun clearSendError() {
        activeSession?.threadVm?.clearSendError()
    }

    fun clearErrorBanner() {
        activeSession?.threadVm?.clearErrorBanner()
    }

    fun surfaceReactionFailure(error: Throwable) {
        activeSession?.threadVm?.surfaceReactionFailure(error)
    }

    fun consumeAnchor() {
        activeSession?.threadVm?.consumeAnchor()
    }

    fun handleChannelMessagesCleared() {
        activeSession?.threadVm?.launchAction { loadInitial(ChatPopulateMode.REPLACE) }
    }

    fun handleChannelSenderBlocked() {
        activeSession?.threadVm?.launchAction { handleChannelSenderBlocked() }
    }

    suspend fun sendMessageAdmitting(text: String): Boolean {
        val session = activeSession ?: return false
        if (_liveChannel.value?.isSlotted == false) return false
        return session.threadVm.sendMessageAdmitting(text)
    }

    suspend fun deleteChannel(onDeleted: () -> Unit = {}): Boolean {
        val session = activeSession ?: return false
        val channel = _liveChannel.value ?: return false
        val infoDeps = radioPorts.channelInfoDependencies(session.radioID)
        val service = radioPorts.servicesForRadio(session.radioID)?.channelService
            ?: infoDeps?.channelService?.invoke()
            ?: if (!channel.isSlotted) {
                radioPorts.offlineChannelService?.invoke() ?: infoDeps?.offlineChannelService?.invoke()
            } else {
                null
            }
            ?: return false
        return try {
            service.deleteChannel(channel.radioID, channel.id)
            session.composerVm.setText("")
            infoDeps?.clearChannelNotifications?.invoke(channel.id, channel.radioID)
            infoDeps?.removeChannelShortcut?.invoke(channel.id, channel.radioID)
            radioPorts.onConversationsChanged()
            onDeleted()
            true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
            session.threadVm.surfaceReactionFailure(error)
            false
        }
    }

    fun replyToMessage(id: Uuid) {
        val session = activeSession ?: return
        val composer = session.composerVm
        val message = session.threadVm.messageByID(id)
        applyChatReply(
            ChatReplyRequest(
                hasMessage = message != null,
                isChannel = _liveChannel.value != null,
                senderNodeName = message?.senderNodeName,
                contactName = _liveContact.value?.name,
                unknownLabel = displayConfig.value.unknownSenderLabel,
                messageText = message?.text.orEmpty(),
                currentDraft = composer.state.value.text,
                replyWithQuote = displayPreferences.value.replyWithQuote,
            ),
        ) { text ->
            composer.setText(text)
            composer.requestFocus()
        }
    }

    fun reactToMessage(item: MessageItem, emoji: String) {
        val session = activeSession ?: return
        viewModelScope.launch {
            liveStores.recentEmojisStore.recordUsage(emoji)
            liveStores.frequentEmojisStore.recordUsage(emoji)
            _recentEmojis.value = liveStores.recentEmojisStore.recentEmojis
            _frequentEmojis.value = liveStores.frequentEmojisStore.recentEmojis
            val services = radioPorts.servicesForRadio(session.radioID)
            val svc = services?.reactionService ?: return@launch
            val store = services.reactionStore
            val sender = services.reactionSender
            val dto = liveStores.store(session.radioID)?.fetchMessage(item.id) ?: return@launch
            val result = svc.react(
                emoji = emoji,
                message = dto,
                localNodeName = reactionSenderName(localNodeNameForRadio(session.radioID)),
                store = store,
                sender = sender,
            )
            if (result is ReactionSendResult.Failed) session.threadVm.surfaceReactionFailure(result.error)
        }
    }

    suspend fun fetchMessage(id: Uuid): MessageDto? {
        val session = activeSession ?: return null
        return liveStores.store(session.radioID)?.fetchMessage(id)
    }

    suspend fun fetchMessageRepeats(id: Uuid): List<MessageRepeatDto> {
        val session = activeSession ?: return emptyList()
        return liveStores.store(session.radioID)?.fetchMessageRepeats(id) ?: emptyList()
    }

    fun messageAvailable(id: Uuid): Boolean = activeSession?.threadVm?.messageByID(id) != null

    fun previewImageBytes(ref: ImageReference): ByteArray? = activeSession?.threadVm?.previewImageBytes(ref)

    fun manualPreviewFetch(messageID: Uuid) {
        activeSession?.threadVm?.manualPreviewFetch(messageID)
    }

    fun requestPreviewFetch(messageID: Uuid) {
        activeSession?.threadVm?.requestPreviewFetch(messageID)
    }

    fun retryPreviewFetch(messageID: Uuid) {
        activeSession?.threadVm?.retryPreviewFetch(messageID)
    }

    fun onInlineImageLoadFailed(messageID: Uuid) {
        activeSession?.threadVm?.onInlineImageLoadFailed(messageID)
    }

    fun mapSnapshotStore(): MapSnapshotStore? = liveStores.mapSnapshotStore()
    fun locationService(): LocationService? = radioPorts.locationService()
    fun nodeCoordinate(): LatLng? = radioPorts.nodeCoordinate()
    fun userLocation(): UserLocation? = (locationService()?.currentLocation?.value ?: nodeCoordinate())
        ?.let { UserLocation(it.latitude, it.longitude) }
    fun contactService(): ContactService? = activeSession?.let { session ->
        radioPorts.servicesForRadio(session.radioID)?.contactService
    }
    fun contactStore(): ContactStore? = liveStores.contactStore() ?: contactService()?.store
    fun currentRadioId(): Uuid? = activeSession?.radioID
    fun localNodeNameForActiveRadio(): String? = activeSession?.let { localNodeNameForRadio(it.radioID) }
    suspend fun fetchDiscoveredRepeaters(radioID: Uuid): List<DiscoveredNodeRecord> =
        liveStores.discoveredRepeaters(radioID)
    fun mapDisplayPreferences(): MapDisplayPreferencesStore? = radioPorts.mapDisplayPreferences
    fun reactionDetailsOrSessionStore(): ReactionStore? = liveStores.reactionDetailsStore()
        ?: activeSession?.let { radioPorts.servicesForRadio(it.radioID)?.reactionStore }
    suspend fun loadEmojiCatalog(): EmojiCatalog = liveStores.loadEmojiCatalog()
    fun channelInfoDependencies(): ChannelInfoController.Dependencies? =
        activeSession?.let { radioPorts.channelInfoDependencies(it.radioID) }
    suspend fun loadSavedChannelForInfo(): ChannelDto? {
        val current = _liveChannel.value ?: return null
        return channelInfoDependencies()?.savedChannel?.invoke(current) ?: current
    }
    fun refreshChannelAfterInfoDismiss() {
        val session = activeSession ?: return
        val current = _liveChannel.value ?: return
        viewModelScope.launch {
            val service = channelInfoDependencies()?.channelService?.invoke()
            applyChannelInfoDismiss(
                current = current,
                radioId = session.radioID,
                hasService = service != null,
                load = { channelId -> service?.getChannel(channelId) },
                assign = ::assignLiveChannel,
            )
        }
    }

    private fun assignLiveChannel(channel: ChannelDto?) {
        _liveChannel.value = channel
        _isChannelUnslotted.value = channel != null && !channel.isSlotted
    }
    fun selfPublicKey(): ByteArray? = radioPorts.selfPublicKey()
    fun deviceHashSize(): Int = radioPorts.deviceHashSize()?.takeIf { it > 0 } ?: 1
    fun supportsChannelData(): Boolean =
        activeSession?.let { radioPorts.servicesForRadio(it.radioID)?.supportsChannelData == true } == true
    fun setPixelPaintShowsGrid(showsGrid: Boolean) {
        radioPorts.setPixelPaintShowsGrid(showsGrid)
    }

    private fun reconcileThreadSession(resolved: ChatDestination?, restoreGeneration: Int) {
        if (resolved == null) {
            closeActiveSession(resetOutputs = true)
            return
        }
        val conversationID = resolved.conversationID
        val radioID = conversationID.radioID
        val registry = liveStores.registry(radioID)
        val threadStore = liveStores.store(radioID)
        val draftEditors = liveStores.draftEditors()
        if (registry == null || threadStore == null || draftEditors == null) {
            closeActiveSession(resetOutputs = true)
            return
        }
        val key = ThreadKey(conversationID, restoreGeneration)
        val current = activeSession
        if (current != null && current.key == key && !current.threadVm.isDisposed) {
            current.destination = resolved
            resolved.contact?.let { _liveContact.value = it }
            resolved.channel?.let(::assignLiveChannel)
            current.threadVm.applyEnvInputs()
            return
        }
        closeActiveSession(resetOutputs = false)
        val sessionJob = SupervisorJob(viewModelScope.coroutineContext[Job])
        val sessionScope = CoroutineScope(viewModelScope.coroutineContext + sessionJob)
        _liveContact.value = resolved.contact
        assignLiveChannel(resolved.channel)

        val sessionRefs = ActiveThreadSessionRefs(
            destination = resolved,
            senderTables = ChannelSenderTableStore.tables(radioID),
        )
        val threadVm = ChatThreadViewModel(
            conversationID = conversationID,
            coordinator = registry.coordinator(conversationID),
            scope = sessionScope,
            dependencies = ChatThreadViewModel.Dependencies(
                errorMessages = { errorMessages },
                store = { liveStores.store(radioID) },
                messageService = { radioPorts.servicesForRadio(radioID)?.messageService },
                currentContact = { _liveContact.value },
                currentChannel = { _liveChannel.value },
                unreadCount = {
                    sessionRefs.destination.contact?.unreadCount
                        ?: sessionRefs.destination.channel?.unreadCount
                        ?: 0
                },
                isReady = { isReadyNow(radioID) },
                envInputs = { buildCurrentEnvInputs(radioID) },
                resolveSender = channelAwareSenderResolver(
                    tables = { sessionRefs.senderTables },
                    unknownLabel = { displayConfig.value.unknownSenderLabel },
                ),
                incomingAvatarTable = { sessionRefs.senderTables.incomingAvatars },
                activeConversation = radioPorts.activeConversation,
                mapSnapshotStore = liveStores.mapSnapshotStore,
                inlineImageDimensions = liveStores.inlineImageDimensions,
                linkPreviewCache = liveStores.linkPreviewCache,
                malwareFilter = liveStores.malwareFilter,
                reactionService = { radioPorts.servicesForRadio(radioID)?.reactionService },
                reactionStore = {
                    liveStores.reactionDetailsStore() ?: radioPorts.servicesForRadio(radioID)?.reactionStore
                },
                pendingScrollRequest = { pendingScrollSource?.peek() },
                consumePendingScrollRequest = { requestID -> pendingScrollSource?.consume(requestID) == true },
                onTransientSearchHighlight = { messageID, tokens ->
                    searchController.applyTransientHighlight(messageID, tokens)
                },
                onConversationsChanged = { radioPorts.onConversationsChanged() },
            ),
        )
        val initialNodeName = localNodeNameForRadio(radioID)
        val initialSupportsChannelData = radioPorts.servicesForRadio(radioID)?.supportsChannelData == true
        val composerVm = ComposerViewModel(
            scope = sessionScope,
            draftEditor = draftEditors.editor(conversationID),
            maxBytes = composerByteBudget(conversationID, initialNodeName),
            onSend = { text -> threadVm.launchAction { sendMessage(text) } },
            isChannel = conversationID.conversation is ChatConversationID.ConversationKey.Channel,
            senderNameByteCount = composerSenderNameByteCount(initialNodeName),
            supportsChannelData = initialSupportsChannelData,
        )
        val session = ActiveThreadSession(
            key = key,
            radioID = radioID,
            threadVm = threadVm,
            composerVm = composerVm,
            scope = sessionScope,
            refs = sessionRefs,
        )
        activeSession = session
        configureSearchForSession(session)
        _hasLiveSession.value = true
        launchSessionCollectors(session)
    }

    private fun configureSearchForSession(session: ActiveThreadSession) {
        val conversationID = session.key.conversationID
        val title = session.destination.title
        val scope = when (val key = conversationID.conversation) {
            is ChatConversationID.ConversationKey.Dm -> ChatSearchController.SearchScope.Dm(
                radioID = conversationID.radioID,
                contactID = key.contactID,
                title = title,
            )
            is ChatConversationID.ConversationKey.Channel -> ChatSearchController.SearchScope.Channel(
                radioID = conversationID.radioID,
                channelID = key.channelID,
                title = title,
            )
        }
        searchController.configure(
            searchScope = scope,
            searchAction = { searchScope, query, limit ->
                val store = liveStores.store(conversationID.radioID) ?: return@configure emptyList()
                when (searchScope) {
                    is ChatSearchController.SearchScope.Dm ->
                        store.searchDirectMessages(searchScope.radioID, searchScope.contactID, query, limit)
                    is ChatSearchController.SearchScope.Channel ->
                        store.searchChannelMessages(searchScope.radioID, searchScope.channelID, query, limit)
                    is ChatSearchController.SearchScope.Room -> emptyList()
                }
            },
            onLoadHit = { hit ->
                session.threadVm.jumpToMessageForSearch(hit.id)
            },
            onScrollToHit = { messageID ->
                session.threadVm.scrollToMessage(messageID)
            },
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun launchSessionCollectors(session: ActiveThreadSession) {
        val conversationID = session.key.conversationID
        val radioID = session.radioID
        val scope = session.scope
        val threadVm = session.threadVm
        val composerVm = session.composerVm

        scope.launch {
            threadVm.renderState.collect { state ->
                _threadRenderState.value = state
            }
        }
        scope.launch {
            composerVm.state.collect { state ->
                _composerState.value = state
            }
        }
        scope.launch {
            composerVm.channelRichDraft.collect { draft ->
                _channelRichDraft.value = draft
            }
        }
        scope.launch {
            connectionState
                .flatMapLatest {
                    radioPorts.servicesForRadio(radioID)
                        ?.activeIdentity
                        ?.map { it?.radioId == conversationID.radioID }
                        ?: flowOf(false)
                }
                .distinctUntilChanged()
                .collect { owns ->
                    _ownsLiveRadio.value = owns
                    val liveName = if (owns) radioPorts.localNodeNameState.value else null
                    val supportsChannelData = owns && radioPorts.servicesForRadio(radioID)?.supportsChannelData == true
                    composerVm.updateChannelBudget(
                        maxBytes = composerByteBudget(conversationID, liveName),
                        senderNameByteCount = composerSenderNameByteCount(liveName),
                        supportsChannelData = supportsChannelData,
                    )
                    threadVm.applyEnvInputs()
                }
        }
        scope.launch {
            combine(
                radioPorts.displayPreferences,
                radioPorts.networkOffline,
                radioPorts.localNodeNameState,
                _liveChannel,
                connectionState,
            ) { prefs, offline, liveName, channel, _ ->
                EnvRefreshSignal(
                    prefs = prefs,
                    offline = offline,
                    liveName = liveName.takeIf { _ownsLiveRadio.value },
                    suppressesMapPreviews = suppressesMapPreviews(channel),
                    supportsChannelData = _ownsLiveRadio.value &&
                        radioPorts.servicesForRadio(radioID)?.supportsChannelData == true,
                )
            }.distinctUntilChanged().collect { signal ->
                composerVm.updateChannelBudget(
                    maxBytes = composerByteBudget(conversationID, signal.liveName),
                    senderNameByteCount = composerSenderNameByteCount(signal.liveName),
                    supportsChannelData = signal.supportsChannelData,
                )
                threadVm.applyEnvInputs()
            }
        }
        scope.launch {
            radioPorts.appBackground.collect { composerVm.flushDraft() }
        }
        scope.launch {
            threadVm.renderState
                .map { state ->
                    Triple(
                        state.completedInitialLoadGeneration,
                        state.firstSnapshot,
                        pendingScrollSource?.requests?.value?.requestID,
                    )
                }
                .distinctUntilChanged()
                .collect {
                    threadVm.deliverPendingScrollRequest()
                }
        }
        launchSessionConnectivityCollectors(session)
    }

    private fun launchSessionConnectivityCollectors(session: ActiveThreadSession) {
        val conversationID = session.key.conversationID
        val radioID = session.radioID
        val scope = session.scope
        val threadVm = session.threadVm
        val composerVm = session.composerVm

        scope.launch {
            connectionState.collectLatest {
                val contactService = radioPorts.servicesForRadio(radioID)?.contactService
                val contactStore = liveStores.contactStore() ?: contactService?.store
                suspend fun reloadContactsAndSenders() {
                    val contacts = loadContacts(contactStore, radioID)
                    _savedContacts.value = contacts
                    val nextTables = ChannelSenderTables.from(contacts)
                    ChannelSenderTableStore.replace(radioID, nextTables)
                    session.senderTables = nextTables
                    threadVm.refreshSenderNames()
                    session.destination.contact?.id?.let { id ->
                        contactStore?.fetchContact(id)?.let { _liveContact.value = it }
                    }
                    _liveChannel.value?.let { current ->
                        val chService = radioPorts.channelInfoDependencies(radioID)?.channelService?.invoke()
                        val updated = chService?.getChannel(current.id)
                            ?: radioPorts.channelInfoDependencies(radioID)?.savedChannel?.invoke(current)
                        updated?.let(::assignLiveChannel)
                    }
                }
                reloadContactsAndSenders()
                collectContactUiReloads(contactService, radioPorts.contactListInvalidations) {
                    reloadContactsAndSenders()
                }
            }
        }
        scope.launch {
            threadVm.renderState
                .map { it.contactRefreshSignal }
                .distinctUntilChanged()
                .collect { signal ->
                    val contactID = session.destination.contact?.id
                    val store = liveStores.contactStore() ?: radioPorts.servicesForRadio(radioID)?.contactService?.store
                    refreshLiveContact(
                        id = contactID,
                        signal = signal,
                        load = { id -> store?.fetchContact(id) },
                        assign = { _liveContact.value = it },
                    )
                }
        }
        scope.launch {
            connectionState
                .map { radioPorts.servicesForRadio(radioID)?.contactService }
                .distinctUntilChanged()
                .collectLatest { service ->
                    collectClearedContacts(service?.events()) { clearedId ->
                        threadVm.handleMessagesCleared(clearedId)
                    }
                }
        }
        scope.launch {
            connectionState
                .map { state -> state.canCollectThreadEvents to radioPorts.servicesForRadio(radioID)?.messageService }
                .distinctUntilChanged()
                .collectLatest { (canCollect, _) ->
                    startThreadCollection(
                        canCollect = canCollect,
                        isLoaded = threadVm.renderState.value.isLoaded,
                        start = {
                            threadVm.start(
                                safeFlow { radioPorts.incomingEventsFor(radioID) },
                                safeFlow { radioPorts.statusEventsFor(radioID) },
                            )
                        },
                        refresh = { threadVm.loadInitial(ChatPopulateMode.REFRESH_WINDOW) },
                        stop = { threadVm.stop() },
                    )
                }
        }
        scope.launch {
            if (composerVm.acceptsDraft) {
                val reply = radioPorts.consumeQuickReplyDraft(conversationID) { composerVm.acceptsDraft }
                composerVm.restoreDraft(reply)
            }
            threadVm.loadInitial()
        }
    }

    private fun closeActiveSession(resetOutputs: Boolean) {
        val current = activeSession ?: return
        activeSession = null
        current.scope.cancel()
        disposeChatThread(
            teardownScope = teardownScope ?: viewModelScope,
            composer = current.composerVm,
            viewModel = current.threadVm,
        )
        if (resetOutputs) {
            searchController.dismiss()
            _hasLiveSession.value = false
            _ownsLiveRadio.value = false
            _threadRenderState.value = ChatThreadRenderState.EMPTY
            _composerState.value = ComposerState(maxBytes = ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES)
            _channelRichDraft.value = null
            assignLiveChannel(null)
            _liveContact.value = null
            _savedContacts.value = emptyList()
        }
    }

    private fun localNodeNameForRadio(radioID: Uuid): String? = radioPorts.localNodeNameForRadio(radioID)

    private fun isReadyNow(radioID: Uuid): Boolean =
        connectionState.value.isReady && radioPorts.servicesForRadio(radioID)?.activeRadioId == radioID

    private fun buildCurrentEnvInputs(radioID: Uuid): EnvInputs {
        val prefs = radioPorts.displayPreferences.value
        val config = displayConfig.value
        val suppressed = suppressesMapPreviews(_liveChannel.value)
        return EnvInputs(
            currentUserName = chatEnvUserName(localNodeNameForRadio(radioID)),
            showIncomingSendTime = prefs.showIncomingSendTime,
            autoPlayGIFs = prefs.autoPlayGIFs,
            previewsEnabled = prefs.linkPreviewsEnabled,
            showMapPreviews = chatEnvShowsMapPreviews(prefs.showMapPreviewThumbnails, suppressed),
            isOffline = radioPorts.networkOffline.value,
            isDark = config.isDark,
            mapBasemapIsDark = config.mapBasemapIsDark,
            showIncomingHopCount = prefs.showIncomingHopCount,
            showIncomingRegion = prefs.showIncomingRegion,
            showIncomingHeardCount = prefs.showIncomingHeardCount,
            incomingPathLabels = if (prefs.showIncomingPath) {
                MessagePathLabels(direct = config.directPathLabel, flood = config.floodPathLabel)
            } else {
                null
            },
        )
    }

    override fun onCleared() {
        searchController.cancelTasks()
        pendingScrollJob?.cancel()
        closeActiveSession(resetOutputs = false)
        super.onCleared()
    }

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(@Assisted route: ChatRoute, @Assisted savedStateHandle: SavedStateHandle): ChatThreadScreenViewModel
    }

    companion object {
        private val EMPTY_ERROR_MESSAGES = ChatErrorMessages(
            notConnected = "",
            sendFailed = "",
            invalidRecipient = "",
            messageTooLong = "",
            loadConversationsFailed = "",
            pinSaveFailed = "",
            readStateSaveFailed = "",
            loadOlderMessagesFailed = "",
            notConnectedToDelete = "",
            servicesUnavailable = "",
            sendQueuePersistFailed = "",
            unableToSend = "",
            loadMessagesFailed = "",
            deleteConversationFailed = "",
            deleteMessageFailed = "",
            deleteTimedOut = "",
            sessionError = { null },
            channelDataUnsupported = "",
        )
    }
}

private data class EnvRefreshSignal(
    val prefs: ChatDisplayPreferences,
    val offline: Boolean,
    val liveName: String?,
    val suppressesMapPreviews: Boolean,
    val supportsChannelData: Boolean,
)

internal fun composerSenderNameByteCount(localNodeName: String?): Int =
    localNodeName?.utf8BytePrefix(ChatConstants.MAX_USABLE_NAME_BYTES)?.encodeToByteArray()?.size
        ?: ChatConstants.MAX_USABLE_NAME_BYTES

internal fun composerByteBudget(conversationID: ChatConversationID, localNodeName: String?): Int =
    when (conversationID.conversation) {
        is ChatConversationID.ConversationKey.Dm -> ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES
        is ChatConversationID.ConversationKey.Channel ->
            ChatConstants.maxChannelMessageLength(composerSenderNameByteCount(localNodeName))
    }

private fun saveChatRoute(savedStateHandle: SavedStateHandle, route: ChatRoute) {
    when (route) {
        is ChatRoute.Direct -> {
            savedStateHandle[KEY_CHAT_ROUTE_KIND] = ROUTE_KIND_DIRECT
            when (val contact = route.contact) {
                is ContactRef.ById -> {
                    savedStateHandle[KEY_CHAT_ROUTE_REF_KIND] = REF_KIND_ID
                    savedStateHandle[KEY_CHAT_ROUTE_ID] = contact.id.value
                }
                is ContactRef.ByPublicKey -> {
                    savedStateHandle[KEY_CHAT_ROUTE_REF_KIND] = REF_KIND_PUBLIC_KEY
                    savedStateHandle[KEY_CHAT_ROUTE_ID] = contact.publicKeyHex
                }
            }
            savedStateHandle[KEY_CHAT_ROUTE_TITLE] = route.displayTitle
        }
        is ChatRoute.Channel -> {
            if (!route.channel.isPersistable) return
            savedStateHandle[KEY_CHAT_ROUTE_KIND] = ROUTE_KIND_CHANNEL
            when (val channel = route.channel) {
                is ChannelRef.ById -> {
                    savedStateHandle[KEY_CHAT_ROUTE_REF_KIND] = REF_KIND_ID
                    savedStateHandle[KEY_CHAT_ROUTE_ID] = channel.id.value
                }
                is ChannelRef.BySlot -> {
                    savedStateHandle[KEY_CHAT_ROUTE_REF_KIND] = REF_KIND_SLOT
                    savedStateHandle[KEY_CHAT_ROUTE_ID] = channel.slotIndex.toString()
                }
                is ChannelRef.BySecret -> return
            }
            savedStateHandle[KEY_CHAT_ROUTE_TITLE] = route.displayTitle
        }
        is ChatRoute.Room -> {
            savedStateHandle[KEY_CHAT_ROUTE_KIND] = ROUTE_KIND_ROOM
            savedStateHandle[KEY_CHAT_ROUTE_REF_KIND] = REF_KIND_ID
            savedStateHandle[KEY_CHAT_ROUTE_ID] = route.sessionId
            savedStateHandle[KEY_CHAT_ROUTE_TITLE] = route.displayTitle
            savedStateHandle[KEY_CHAT_ROUTE_CONNECTED] = route.isConnected
        }
    }
}

private fun restoreChatRoute(savedStateHandle: SavedStateHandle): ChatRoute? {
    val id = savedStateHandle.get<String>(KEY_CHAT_ROUTE_ID) ?: return null
    val refKind = savedStateHandle.get<String>(KEY_CHAT_ROUTE_REF_KIND)
    val title = savedStateHandle.get<String>(KEY_CHAT_ROUTE_TITLE)
    return when (savedStateHandle.get<String>(KEY_CHAT_ROUTE_KIND)) {
        ROUTE_KIND_DIRECT -> {
            val ref = when (refKind) {
                REF_KIND_PUBLIC_KEY -> ContactRef.ByPublicKey(id)
                else -> Uuid.parseOrNull(id)?.let(ContactRef::ById) ?: ContactRef.ByPublicKey(id)
            }
            ChatRoute.Direct(contact = ref, displayTitle = title)
        }
        ROUTE_KIND_CHANNEL -> {
            val ref = when (refKind) {
                REF_KIND_SLOT -> id.toIntOrNull()?.let(ChannelRef::BySlot) ?: return null
                else -> Uuid.parseOrNull(id)?.let(ChannelRef::ById) ?: return null
            }
            ChatRoute.Channel(channel = ref, displayTitle = title)
        }
        ROUTE_KIND_ROOM -> ChatRoute.Room(
            sessionId = id,
            displayTitle = title,
            isConnected = savedStateHandle.get<Boolean>(KEY_CHAT_ROUTE_CONNECTED) != false,
        )
        else -> null
    }
}

private fun <T> safeFlow(producer: suspend () -> Flow<T>): Flow<T> = flow { emitAll(producer()) }
