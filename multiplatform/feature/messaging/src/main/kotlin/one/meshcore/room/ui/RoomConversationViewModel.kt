package one.meshcore.room.ui

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.chat.ChatConstants
import one.meshcore.chat.ChatScrollRequest
import one.meshcore.chat.ChatSearchQuery
import one.meshcore.chat.ComposerState
import one.meshcore.chat.ComposerViewModel
import one.meshcore.chat.ConversationSearchHit
import one.meshcore.chat.TimelineJumpOutcome
import one.meshcore.chat.ui.ChatSearchController
import one.meshcore.chat.ui.ChatSearchUiState
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.core.resources.R
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.ListInvalidationBus
import one.meshcore.di.RadioActionsPort
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.mcoimg.MCOImageContent
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.meshseq.ParsedMeshSeqMessage
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.notification.ActiveConversationState
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.clearActiveConversation
import one.meshcore.notification.setActiveRoom
import one.meshcore.remotenode.RemoteNodeEvent
import one.meshcore.remotenode.canPost
import one.meshcore.remotenode.ui.resolveRemoteNodeErrorText
import one.meshcore.room.RoomMembershipStore
import one.meshcore.room.RoomNotificationSink
import one.meshcore.room.RoomOfflineHistoryStore
import one.meshcore.room.RoomServerEvent
import one.meshcore.room.RoomServerService
import one.meshcore.room.fetchLatestMessages
import one.meshcore.room.fetchMessagesOlderThan
import one.meshcore.room.fetchSession
import one.meshcore.room.markAsRead
import one.meshcore.room.markFailedSendsSeen
import one.meshcore.room.postMessage
import one.meshcore.room.refreshMessages
import one.meshcore.room.retryMessage
import one.meshcore.room.startSessionKeepAlive
import one.meshcore.room.stopSessionKeepAlive
import one.meshcore.room.stopSessionKeepAliveAsync
import one.meshcore.runReportingException
import one.meshcore.settings.PersistentLogger
import one.meshcore.suspendRunCatching
import one.meshcore.suspendRunCatchingException
import one.meshcore.ui.localizedForAppLocale

class RoomConversationViewModel(
    scope: CoroutineScope? = null,
    internal val session: RoomMembershipDto,
    val dependencies: Dependencies,
    autoStartPresence: Boolean = true,
) : ViewModel(),
    AutoCloseable {
    @Suppress("LongParameterList")
    @AssistedInject
    constructor(
        @Assisted session: RoomMembershipDto,
        @Assisted trackActiveNotifications: Boolean,
        appContext: Context,
        activeSession: ActiveSessionProvider,
        appState: AppSessionCoordinator,
        roomMembershipStore: RoomMembershipStore,
        notificationCoordinator: NotificationCoordinator,
        activeConversation: ActiveConversationState,
        radioActionsPort: RadioActionsPort,
        listInvalidationBus: ListInvalidationBus,
        @AppCoroutineScope appScope: CoroutineScope,
    ) : this(
        scope = null,
        session = session,
        dependencies = Dependencies(
            roomServerService = { activeSession.services?.roomServerService },
            offlineHistoryStore = { roomMembershipStore },
            notifications = if (trackActiveNotifications) {
                object : RoomNotificationSink {
                    override suspend fun setActiveRoom(sessionID: Uuid) =
                        notificationCoordinator.setActiveRoom(sessionID)

                    override fun clearActiveRoomAsync(sessionID: Uuid) {
                        appScope.launch {
                            if (activeConversation.activeRoomSessionID() != sessionID) return@launch
                            notificationCoordinator.clearActiveConversation()
                        }
                    }
                }
            } else {
                RoomNotificationSink.NONE
            },
            servicesChanged = appState.connectionState,
            errorText = { error ->
                val localized = appContext.localizedForAppLocale()
                resolveRoomServerErrorText(localized, error) ?: resolveRemoteNodeErrorText(localized, error)
            },
            loadFailedMessage = {
                appContext.localizedForAppLocale().getString(R.string.android_chats_error_load_messages_failed)
            },
            sendFailedMessage = {
                appContext.localizedForAppLocale().getString(R.string.localizable_error_room_server_send_failed)
            },
            onViewed = {
                radioActionsPort.refreshUnread()
                listInvalidationBus.notifyChanged()
            },
            isRadioReady = { appState.connectionState.value.isReady },
            searchRoomMessages = { targetRadioId, targetSessionId, query, limit ->
                roomMembershipStore.searchRoomMessages(targetRadioId, targetSessionId, query, limit)
            },
            searchErrorMessage = { appContext.localizedForAppLocale().getString(R.string.chats_search_error) },
            searchMessageUnavailableMessage = {
                appContext.localizedForAppLocale().getString(R.string.chats_search_message_unavailable)
            },
        ),
    )

    internal val scope: CoroutineScope = scope ?: viewModelScope
    internal val stateUpdates = MutableStateFlow(RoomConversationState.fromSession(session))
    val state: StateFlow<RoomConversationState> = stateUpdates.asStateFlow()

    var currentSession: RoomMembershipDto = session
        internal set

    internal var reloadJob: Job? = null
    internal var prebakeJob: Job? = null
    internal var isClosed = false
    internal var sessionRevision = 0L
    internal var loadGeneration = 0L
    internal val loadBusyFlow = MutableStateFlow(false)
    internal val fetchSessionAction: (suspend (Uuid) -> RoomMembershipDto?) =
        dependencies.fetchSession ?: { id -> dependencies.roomServerService()?.fetchSession(id) }

    internal var isAtBottom = true
    internal var unreadWhileScrolledUp = 0
    internal var lastMessageCount = 0
    internal var lastNewestMessageId: Uuid? = null
    internal var scrollToBottomVersion = 0
    internal var scrollToMessageTargetId: Uuid? = null
    internal var scrollToMessageVersion = 0
    internal var isRefreshing = false
    private val scopeSupervisor = SupervisorJob()
    internal val senderScope = CoroutineScope(this.scope.coroutineContext + scopeSupervisor)
    private val parentCompletion = this.scope.coroutineContext[Job]?.invokeOnCompletion { scopeSupervisor.cancel() }

    internal val composerVm: ComposerViewModel = ComposerViewModel.inMemory(
        scope = senderScope,
        maxBytes = ChatConstants.MAX_ROOM_POST_LENGTH_BYTES,
        onSend = { text -> dispatchRoomSend(text) },
        computeDispatcher = dependencies.computeDispatcher,
    )
    internal var composerStateJob: Job? = null

    internal val searchController = ChatSearchController(
        scope = senderScope,
        searchErrorMessage = dependencies.searchErrorMessage,
        messageUnavailableMessage = dependencies.searchMessageUnavailableMessage,
    )
    val searchState: StateFlow<ChatSearchUiState> = searchController.state

    internal var serverEventJob: Job? = null
    internal var sessionEventJob: Job? = null
    internal var servicesChangedJob: Job? = null
    internal var initialLoadJob: Job? = null
    internal var foregroundJob: Job? = null
    internal var keepAliveSessionID: Uuid? = null
    var isDisposed: Boolean = false
        internal set

    internal var boundService: RoomServerService? = null
    internal var boundServicesChanged: Flow<Any?>? = null

    init {
        configureSearch()
        if (autoStartPresence) {
            startPresence()
        }
        composerStateJob = senderScope.launch {
            composerVm.state.collect { composer ->
                stateUpdates.update { current ->
                    if (!current.composerChanged(composer)) {
                        current
                    } else {
                        current.copy(
                            composingText = composer.text,
                            unicastMeshSeqCanSend = composer.externalBudgetCanSend,
                            suppressCharacterCount = composer.suppressCharacterCount,
                            isCoolingDown = composer.isCoolingDown,
                            focusRequest = composer.focusRequest,
                        )
                    }
                }
            }
        }
    }

    private fun RoomConversationState.composerChanged(composer: ComposerState): Boolean {
        val textChanged = composingText != composer.text ||
            unicastMeshSeqCanSend != composer.externalBudgetCanSend ||
            suppressCharacterCount != composer.suppressCharacterCount
        return textChanged || isCoolingDown != composer.isCoolingDown || focusRequest != composer.focusRequest
    }

    internal fun syncLoadBusy() {
        val current = stateUpdates.value
        loadBusyFlow.value = current.isLoading || current.isLoadingOlder
    }

    internal fun updateMessages(next: List<RoomMessageDto>) {
        val prevState = stateUpdates.value
        val retained = LinkedHashMap<Uuid, RoomMessagePrebaked>(next.size)
        val pending = ArrayList<RoomMessageDto>()
        for (message in next) {
            val cached = prevState.prebakedMessages[message.id]
            val matchesCache = cached != null &&
                cached.sourceText == message.text &&
                cached.hasInlineMedia == message.hasInlineMedia
            if (matchesCache) {
                retained[message.id] = cached
            } else if (!message.hasInlineMedia || !hasInlineMediaPrefix(message.text)) {
                retained[message.id] = RoomMessagePrebaked(
                    sourceText = message.text,
                    mcoImage = null,
                    parsedMeshSeq = null,
                    hasInlineMedia = message.hasInlineMedia,
                )
            } else {
                pending += message
            }
        }
        updateUnreadForMessages(next, wasLoaded = prevState.hasLoadedOnce)
        stateUpdates.update {
            it.copy(
                messages = next,
                prebakedMessages = retained,
                unreadWhileScrolledUp = unreadWhileScrolledUp,
            )
        }
        prebakeJob?.cancel()
        prebakeJob = null
        if (pending.isEmpty() || isClosed) return
        val expectedMessages = next
        prebakeJob = scope.launch {
            val baked = withContext(dependencies.computeDispatcher) {
                buildMap<Uuid, RoomMessagePrebaked>(pending.size) {
                    for (message in pending) {
                        currentCoroutineContext().ensureActive()
                        val decoded = dependencies.decodeInlineMedia(message.text)
                        put(
                            message.id,
                            RoomMessagePrebaked(
                                sourceText = message.text,
                                mcoImage = decoded.mcoImage,
                                parsedMeshSeq = decoded.parsedMeshSeq,
                                hasInlineMedia = message.hasInlineMedia,
                            ),
                        )
                    }
                }
            }
            if (!isClosed && stateUpdates.value.messages === expectedMessages) {
                stateUpdates.update { it.copy(prebakedMessages = it.prebakedMessages + baked) }
                dependencies.onPrebaked()
            }
        }
    }

    private fun hasInlineMediaPrefix(text: String): Boolean =
        MCOImageCodec.hasMCOImagePrefix(text) || text.contains(MeshSeqCodec.TEXT_PREFIX)

    suspend fun loadMessages(targetSession: RoomMembershipDto = currentSession) {
        val sameSession = currentSession.hasSameRoomIdentity(targetSession)
        val keepAdoptedSnapshot = sessionRevision != 0L && sameSession
        if (!keepAdoptedSnapshot) {
            currentSession = targetSession
            publishSessionMetadata()
        }
        if (!sameSession) {
            stateUpdates.update { it.copy(hasMoreOlder = false) }
        }
        loadGeneration += 1L
        val generation = loadGeneration
        val service = dependencies.roomServerService()
        val offlineStore = dependencies.offlineHistoryStore()
        if (service == null && offlineStore == null) {
            updateMessages(emptyList())
            stateUpdates.update {
                it.copy(hasMoreOlder = false, hasLoadedOnce = true, isLoading = false, errorMessage = null)
            }
            syncLoadBusy()
            return
        }
        stateUpdates.update { it.copy(isLoading = true, errorMessage = null) }
        syncLoadBusy()
        try {
            val windowLimit = maxOf(INITIAL_PAGE_SIZE, stateUpdates.value.messages.size)
            runRoomConversation(
                onFailure = { error ->
                    if (generation == loadGeneration && !isClosed) {
                        val message = dependencies.errorText(error) ?: dependencies.loadFailedMessage()
                        stateUpdates.update { it.copy(errorMessage = message) }
                    }
                },
            ) {
                val fetched = service?.fetchLatestMessages(
                    targetSession.radioID,
                    targetSession.id,
                    windowLimit + 1,
                )
                    ?: offlineStore!!.fetchLatestRoomMessages(
                        targetSession.radioID,
                        targetSession.id,
                        windowLimit + 1,
                    )
                if (isClosed || generation != loadGeneration) return@runRoomConversation
                val hasMore = fetched.size > windowLimit
                val loaded = if (hasMore) fetched.subList(fetched.size - windowLimit, fetched.size) else fetched
                try {
                    if (service != null) {
                        service.markAsRead(targetSession.id)
                        service.markFailedSendsSeen(targetSession.id)
                    } else {
                        offlineStore?.markOfflineRoomViewed(targetSession.id)
                    }
                } finally {
                    if (!isClosed && generation == loadGeneration) {
                        stateUpdates.update { it.copy(hasMoreOlder = hasMore) }
                        updateMessages(loaded)
                    }
                }
                dependencies.onViewed?.invoke(targetSession.id)
            }
            if (generation == loadGeneration && !isClosed) {
                stateUpdates.update { it.copy(hasLoadedOnce = true) }
            }
        } finally {
            if (generation == loadGeneration) {
                stateUpdates.update { it.copy(isLoading = false) }
            }
            syncLoadBusy()
        }
    }

    suspend fun loadOlderMessagesPage(pageSize: Int = PAGE_SIZE) {
        val current = stateUpdates.value
        val isBusy = current.isLoading || current.isLoadingOlder
        if (isClosed || isBusy || !current.hasMoreOlder) return
        val oldest = current.messages.firstOrNull() ?: return
        val service = dependencies.roomServerService()
        val offlineStore = dependencies.offlineHistoryStore()
        if (service == null && offlineStore == null) return
        stateUpdates.update { it.copy(isLoadingOlder = true) }
        syncLoadBusy()
        try {
            runRoomConversation(
                onFailure = { error ->
                    val message = dependencies.errorText(error) ?: dependencies.loadFailedMessage()
                    stateUpdates.update { it.copy(errorMessage = message) }
                },
            ) {
                val fetched = service?.fetchMessagesOlderThan(
                    currentSession.radioID,
                    currentSession.id,
                    oldest,
                    pageSize + 1,
                )
                    ?: offlineStore!!.fetchRoomMessagesOlderThan(
                        radioID = currentSession.radioID,
                        roomMembershipID = currentSession.id,
                        before = oldest,
                        limit = pageSize + 1,
                    )
                val hasMore = fetched.size > pageSize
                val page = if (hasMore) fetched.subList(fetched.size - pageSize, fetched.size) else fetched
                val existing = stateUpdates.value.messages
                val existingIds = existing.mapTo(HashSet()) { it.id }
                val prepended = page.filter { it.id !in existingIds }
                stateUpdates.update { it.copy(hasMoreOlder = hasMore) }
                updateMessages(prepended + existing)
            }
        } finally {
            stateUpdates.update { it.copy(isLoadingOlder = false) }
            syncLoadBusy()
        }
    }

    suspend fun ensureMessageLoaded(targetMessageID: Uuid, maxPages: Int = MAX_SEARCH_JUMP_PAGES): Boolean {
        suspend fun nextPageCanLoad(): Boolean {
            val current = stateUpdates.value
            if (current.isLoading || current.isLoadingOlder) {
                loadBusyFlow.first { !it || isClosed }
            }
            val latest = stateUpdates.value
            return !isClosed && latest.messages.none { it.id == targetMessageID } && latest.hasMoreOlder
        }
        var loadedPages = 0
        var stalled = false
        while (!stalled && loadedPages < maxPages && nextPageCanLoad()) {
            val previousCount = stateUpdates.value.messages.size
            loadOlderMessagesPage()
            val after = stateUpdates.value
            stalled = after.messages.size == previousCount && !after.isLoading && !after.isLoadingOlder
            loadedPages += 1
        }
        return !isClosed && stateUpdates.value.messages.any { it.id == targetMessageID }
    }

    fun appendMessageIfNew(message: RoomMessageDto) {
        val existing = stateUpdates.value.messages
        if (existing.any { it.id == message.id }) return
        val insertion = existing.indexOfFirst { it.timestamp > message.timestamp }
        val index = if (insertion < 0) existing.size else insertion
        updateMessages(existing.toMutableList().apply { add(index, message) })
    }

    suspend fun sendMessage(text: String) {
        val service = dependencies.roomServerService()
        if (service == null || text.isEmpty()) {
            composerVm.setText(text)
            syncComposerState()
            return
        }
        val preparedText = MeshSeqCodec.canonicalPastedText(text) ?: text
        if (preparedText.encodeToByteArray().size > ChatConstants.MAX_ROOM_POST_LENGTH_BYTES) {
            composerVm.setText(text)
            syncComposerState()
            return
        }
        stateUpdates.update { it.copy(isSending = true, errorMessage = null) }
        try {
            runRoomConversation(
                onFailure = { error ->
                    val message = dependencies.errorText(error) ?: dependencies.sendFailedMessage()
                    stateUpdates.update { it.copy(errorMessage = message) }
                },
            ) {
                appendMessageIfNew(service.postMessage(currentSession.id, preparedText))
            }
        } finally {
            stateUpdates.update { it.copy(isSending = false) }
        }
    }

    suspend fun retryMessage(id: Uuid) {
        val service = dependencies.roomServerService() ?: return
        runRoomConversation(
            onFailure = { error ->
                val message = dependencies.errorText(error) ?: dependencies.sendFailedMessage()
                stateUpdates.update { it.copy(errorMessage = message) }
            },
        ) {
            val updated = service.retryMessage(id)
            updateMessages(stateUpdates.value.messages.map { if (it.id == id) updated else it })
        }
    }

    suspend fun refreshSessionNow() {
        val current = currentSession
        val revision = sessionRevision
        val refreshed = readRoomSessionForRefresh(
            read = { fetchSessionAction(current.id) },
            logWarning = dependencies.logWarning ?: { line ->
                PersistentLogger(scope, category = ROOM_CONVERSATION_LOG).warning(line)
            },
        )
        currentCoroutineContext().ensureActive()
        val stillCurrent = revision == sessionRevision && currentSession === current
        if (!isClosed && stillCurrent && refreshed?.hasSameRoomIdentity(current) == true) {
            currentSession = refreshed
            publishSessionMetadata()
        }
    }

    fun adoptSessionSnapshot(snapshot: RoomMembershipDto) {
        if (isClosed || !currentSession.hasSameRoomIdentity(snapshot)) return
        sessionRevision += 1
        currentSession = snapshot
        configureSearch()
        publishSessionMetadata()
    }

    suspend fun handleServerEvent(event: RoomServerEvent) {
        when (event) {
            is RoomServerEvent.StatusUpdated -> handleStatusUpdated(event)
            is RoomServerEvent.ConnectionRecovered ->
                if (event.sessionID == currentSession.id) refreshSessionNow()
            is RoomServerEvent.MessageReceived -> onMessageReceived(event.message, event.sessionID)
        }
    }

    fun onMessageReceived(message: RoomMessageDto, sessionID: Uuid) {
        if (sessionID != currentSession.id) return
        appendMessageIfNew(message)
        scheduleCoalescedReload()
    }

    internal fun scheduleCoalescedReload() {
        if (isClosed || reloadJob?.isActive == true) return
        reloadJob = scope.launch {
            delay(RELOAD_DEBOUNCE_MS)
            loadMessages(currentSession)
        }
    }

    private fun configureSearch() {
        val live = currentSession
        val scopeModel = ChatSearchController.SearchScope.Room(
            radioID = live.radioID,
            sessionID = live.id,
            title = live.name,
            isDisconnectedRoom = !live.isConnected,
        )
        searchController.configure(
            searchScope = scopeModel,
            searchAction = { scope, query, limit ->
                val search = dependencies.searchRoomMessages ?: return@configure emptyList()
                when (scope) {
                    is ChatSearchController.SearchScope.Room ->
                        search(scope.radioID, scope.sessionID, query, limit)
                    else -> emptyList()
                }
            },
            onLoadHit = { hit ->
                if (!stateUpdates.value.hasLoadedOnce) {
                    loadMessages(currentSession)
                }
                val found = ensureMessageLoaded(hit.id)
                if (found) TimelineJumpOutcome.LOADED else TimelineJumpOutcome.MESSAGE_NOT_FOUND
            },
            onScrollToHit = { messageID ->
                scrollToMessage(messageID)
            },
        )
    }

    fun activateSearch() {
        configureSearch()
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

    suspend fun deliverPendingScrollRequest(request: ChatScrollRequest, consume: (Uuid) -> Boolean) {
        if (!stateUpdates.value.hasLoadedOnce) {
            initialLoadJob?.join()
        }
        if (isDisposed) return
        val found = ensureMessageLoaded(request.messageID)
        if (!found) {
            consume(request.requestID)
            return
        }
        if (consume(request.requestID)) {
            scrollToMessage(request.messageID)
            if (request.highlightTokens.isNotEmpty()) {
                searchController.applyTransientHighlight(request.messageID, request.highlightTokens)
            }
        }
    }

    internal fun scrollToMessage(messageID: Uuid) {
        isAtBottom = false
        scrollToMessageTargetId = messageID
        scrollToMessageVersion += 1
        publish()
    }

    fun dispose() {
        disposePresence()
        if (!isClosed) {
            isClosed = true
            stateUpdates.update { it.copy(isLoading = false, isLoadingOlder = false) }
            syncLoadBusy()
            reloadJob?.cancel()
            reloadJob = null
            prebakeJob?.cancel()
            prebakeJob = null
        }
        composerStateJob?.cancel()
        composerStateJob = null
        composerVm.close()
        senderScope.cancel()
        parentCompletion?.dispose()
    }

    override fun close() {
        dispose()
    }

    override fun onCleared() {
        dispose()
        super.onCleared()
    }

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ManualViewModelAssistedFactory {
        fun create(
            @Assisted session: RoomMembershipDto,
            @Assisted trackActiveNotifications: Boolean,
        ): RoomConversationViewModel
    }

    data class Dependencies(
        val roomServerService: () -> RoomServerService?,
        val offlineHistoryStore: () -> RoomOfflineHistoryStore? = { null },
        val fetchSession: (suspend (Uuid) -> RoomMembershipDto?)? = null,
        val notifications: RoomNotificationSink = RoomNotificationSink.NONE,
        // Emits when the per-connection service graph is rebuilt on reconnect; SharedFlow never completes,
        // so without this tick an open room hangs collecting the dead container's events.
        val servicesChanged: Flow<Any?> = emptyFlow(),
        val errorText: (Throwable) -> String? = { null },
        val loadFailedMessage: () -> String,
        val sendFailedMessage: () -> String,
        val onViewed: (suspend (Uuid) -> Unit)? = null,
        // Radio must be ready because room canPost can stay true while BLE is still connecting.
        val isRadioReady: () -> Boolean = { true },
        val searchRoomMessages: (
            suspend (radioID: Uuid, sessionID: Uuid, query: ChatSearchQuery, limit: Int) -> List<ConversationSearchHit>
        )? = null,
        val searchErrorMessage: () -> String = { "" },
        val searchMessageUnavailableMessage: () -> String = { "" },
        val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
        val logWarning: ((String) -> Unit)? = null,
        val onPrebaked: () -> Unit = {},
        val decodeInlineMedia: (String) -> RoomPrebakedMedia = ::decodeRoomInlineMedia,
    )

    companion object {
        const val INITIAL_PAGE_SIZE: Int = 50
        const val PAGE_SIZE: Int = 50
        const val RELOAD_DEBOUNCE_MS: Long = 50
        const val MESSAGE_GROUPING_GAP_SECONDS: Int = 300

        fun shouldShowTimestamp(index: Int, messages: List<RoomMessageDto>): Boolean {
            if (index <= 0) return true
            val gap = kotlin.math.abs(messages[index].timestamp - messages[index - 1].timestamp)
            return gap > MESSAGE_GROUPING_GAP_SECONDS
        }

        fun incomingClusterContinues(earlier: RoomMessageDto, later: RoomMessageDto): Boolean {
            if (earlier.isFromSelf || later.isFromSelf) return false
            val gap = kotlin.math.abs(later.timestamp - earlier.timestamp)
            if (gap > MESSAGE_GROUPING_GAP_SECONDS) return false
            return earlier.author == later.author
        }

        fun incomingBookends(messages: List<RoomMessageDto>): RoomIncomingBookends {
            val nameIDs = mutableSetOf<Uuid>()
            val avatarIDs = mutableSetOf<Uuid>()
            messages.forEachIndexed { index, message ->
                if (message.isFromSelf) return@forEachIndexed
                val previous = messages.getOrNull(index - 1)
                val next = messages.getOrNull(index + 1)
                val continuesFromPrevious = previous?.let { incomingClusterContinues(it, message) } == true
                val continuesToNext = next?.let { incomingClusterContinues(message, it) } == true
                if (!continuesFromPrevious) nameIDs.add(message.id)
                if (!continuesToNext) avatarIDs.add(message.id)
            }
            return RoomIncomingBookends(nameIDs = nameIDs, avatarIDs = avatarIDs)
        }
    }
}

@Immutable
data class RoomPrebakedMedia(val mcoImage: MCOImageContent?, val parsedMeshSeq: ParsedMeshSeqMessage?)

internal fun decodeRoomInlineMedia(text: String): RoomPrebakedMedia {
    val mcoImage = MCOImageCodec.content(text = text)
    val parsedMeshSeq = if (mcoImage == null && text.contains(MeshSeqCodec.TEXT_PREFIX)) {
        MeshSeqCodec.parsedSequenceMessage(text)
    } else {
        null
    }
    return RoomPrebakedMedia(mcoImage = mcoImage, parsedMeshSeq = parsedMeshSeq)
}

@Immutable
data class RoomMessagePrebaked(
    val sourceText: String,
    val mcoImage: MCOImageContent?,
    val parsedMeshSeq: ParsedMeshSeqMessage?,
    val hasInlineMedia: Boolean = true,
)

data class RoomIncomingBookends(val nameIDs: Set<Uuid>, val avatarIDs: Set<Uuid>)

fun RoomMembershipDto.hasSameRoomIdentity(other: RoomMembershipDto): Boolean =
    id == other.id && radioID == other.radioID && publicKey.contentEquals(other.publicKey)

internal const val ROOM_CONVERSATION_LOG = "RoomConversation"
internal const val ROOM_SESSION_REFRESH_FAILED = "Room session refresh failed"
private const val MAX_SEARCH_JUMP_PAGES: Int = 50

private suspend fun RoomConversationViewModel.handleStatusUpdated(event: RoomServerEvent.StatusUpdated) {
    if (stateUpdates.value.messages.none { it.id == event.messageID }) return
    if (event.status.hasFailed) {
        val service = dependencies.roomServerService()
        if (service != null) {
            service.markFailedSendsSeen(currentSession.id)
            dependencies.onViewed?.invoke(currentSession.id)
        }
    }
    scheduleCoalescedReload()
}

private suspend fun runRoomConversation(onFailure: (Throwable) -> Unit, command: suspend () -> Unit) {
    suspendRunCatching { command() }.onFailure(onFailure)
}

private suspend fun readRoomSessionForRefresh(
    read: suspend () -> RoomMembershipDto?,
    logWarning: (String) -> Unit,
): RoomMembershipDto? = suspendRunCatchingException {
    read()
}.getOrElse { error ->
    logWarning("$ROOM_SESSION_REFRESH_FAILED: ${error.message ?: error}")
    null
}

@Immutable
data class RoomConversationState(
    val messages: List<RoomMessageDto> = emptyList(),
    val prebakedMessages: Map<Uuid, RoomMessagePrebaked> = emptyMap(),
    val isLoading: Boolean = false,
    val hasLoadedOnce: Boolean = false,
    val hasMoreOlder: Boolean = false,
    val isLoadingOlder: Boolean = false,
    val isSending: Boolean = false,
    val isRefreshing: Boolean = false,
    val composingText: String = "",
    val unicastMeshSeqCanSend: Boolean? = null,
    val suppressCharacterCount: Boolean = false,
    val errorMessage: String? = null,
    val sessionName: String = "",
    val isConnected: Boolean = false,
    val canPost: Boolean = false,
    val permissionLevel: RoomPermissionLevel = RoomPermissionLevel.GUEST,
    val isAtBottom: Boolean = true,
    val unreadWhileScrolledUp: Int = 0,
    val scrollToBottomVersion: Int = 0,
    val scrollToMessageTargetId: Uuid? = null,
    val scrollToMessageVersion: Int = 0,
    val isCoolingDown: Boolean = false,
    val focusRequest: Int = 0,
) {
    val composer: ComposerState
        get() = ComposerState(
            text = composingText,
            maxBytes = ChatConstants.MAX_ROOM_POST_LENGTH_BYTES,
            isCoolingDown = isCoolingDown,
            focusRequest = focusRequest,
            externalBudgetCanSend = unicastMeshSeqCanSend,
            suppressCharacterCount = suppressCharacterCount,
        )
    companion object {
        fun fromSession(session: RoomMembershipDto): RoomConversationState = RoomConversationState(
            sessionName = session.name,
            isConnected = session.isConnected,
            canPost = session.canPost,
            permissionLevel = session.permissionLevel,
        )
    }
}

internal fun RoomConversationViewModel.updateUnreadForMessages(messages: List<RoomMessageDto>, wasLoaded: Boolean) {
    val count = messages.size
    val newestId = messages.lastOrNull()?.id
    val prevId = lastNewestMessageId
    if (!isAtBottom && newestId != null && newestId != prevId) {
        if (prevId == null) {
            if (wasLoaded) {
                unreadWhileScrolledUp += messages.count { !it.isFromSelf }
            }
        } else {
            val prevIdx = messages.indexOfLast { it.id == prevId }
            if (prevIdx != -1) {
                unreadWhileScrolledUp += messages.subList(prevIdx + 1, count).count { !it.isFromSelf }
            }
        }
    }
    lastMessageCount = count
    lastNewestMessageId = newestId
}

internal fun RoomConversationViewModel.publishSessionMetadata() {
    val live = currentSession
    stateUpdates.update {
        it.copy(
            sessionName = live.name,
            isConnected = live.isConnected,
            canPost = live.canPost,
            permissionLevel = live.permissionLevel,
        )
    }
}

internal fun RoomConversationViewModel.syncComposerState() {
    val composer = composerVm.state.value
    stateUpdates.update {
        it.copy(
            composingText = composer.text,
            unicastMeshSeqCanSend = composer.externalBudgetCanSend,
            suppressCharacterCount = composer.suppressCharacterCount,
            isCoolingDown = composer.isCoolingDown,
            focusRequest = composer.focusRequest,
        )
    }
}

internal fun RoomConversationViewModel.publish() {
    val live = currentSession
    val composer = composerVm.state.value
    stateUpdates.update {
        it.copy(
            isRefreshing = isRefreshing,
            composingText = composer.text,
            unicastMeshSeqCanSend = composer.externalBudgetCanSend,
            suppressCharacterCount = composer.suppressCharacterCount,
            sessionName = live.name,
            isConnected = live.isConnected,
            canPost = live.canPost,
            permissionLevel = live.permissionLevel,
            isAtBottom = isAtBottom,
            unreadWhileScrolledUp = unreadWhileScrolledUp,
            scrollToBottomVersion = scrollToBottomVersion,
            scrollToMessageTargetId = scrollToMessageTargetId,
            scrollToMessageVersion = scrollToMessageVersion,
            isCoolingDown = composer.isCoolingDown,
            focusRequest = composer.focusRequest,
        )
    }
}

fun RoomConversationViewModel.setNearBottom(atBottom: Boolean) {
    if (isAtBottom == atBottom) return
    isAtBottom = atBottom
    if (atBottom) unreadWhileScrolledUp = 0
    publish()
}

fun RoomConversationViewModel.requestScrollToBottom() {
    isAtBottom = true
    unreadWhileScrolledUp = 0
    scrollToBottomVersion += 1
    publish()
}

fun RoomConversationViewModel.requestPinToBottom() {
    if (!isAtBottom) return
    unreadWhileScrolledUp = 0
    scrollToBottomVersion += 1
    publish()
}

internal fun RoomConversationViewModel.startPresence() {
    initialLoadJob = scope.launch {
        // Claim the slot before the first page lands, so a message arriving during the load is
        // suppressed rather than banner-posted for the room the user is already looking at.
        dependencies.notifications.setActiveRoom(session.id)
        loadMessages(session)
        startKeepAliveIfConnected()
    }
    observeServerEvents()
    observeSessionState()
    bindServicesChanged(dependencies.servicesChanged)
}

private fun RoomConversationViewModel.observeServerEvents() {
    if (isDisposed) return
    serverEventJob?.cancel()
    val service = dependencies.roomServerService()
    boundService = service
    if (service == null) return
    serverEventJob = scope.launch {
        service.events.collect { event ->
            handleServerEvent(event)
            if (event is RoomServerEvent.ConnectionRecovered && event.sessionID == currentSession.id) {
                restartKeepAlive()
            }
        }
    }
}

private fun RoomConversationViewModel.observeSessionState() {
    if (isDisposed) return
    sessionEventJob?.cancel()
    val service = dependencies.roomServerService() ?: return
    sessionEventJob = scope.launch {
        service.sessionEvents.collect { event ->
            when (event) {
                is RemoteNodeEvent.SessionStateChanged -> {
                    if (event.sessionID != currentSession.id) return@collect
                    refreshSessionNow()
                    if (event.isConnected) startKeepAliveIfConnected() else stopKeepAlive()
                }
            }
        }
    }
}

fun RoomConversationViewModel.bindServicesChanged(flow: Flow<Any?>) {
    if (isDisposed || flow === boundServicesChanged) return
    boundServicesChanged = flow
    servicesChangedJob?.cancel()
    servicesChangedJob = scope.launch {
        flow.collect {
            if (dependencies.roomServerService() === boundService) return@collect
            observeServerEvents()
            observeSessionState()
            refreshSessionNow()
            restartKeepAlive()
        }
    }
}

fun RoomConversationViewModel.onEnterForeground() {
    if (isDisposed) return
    foregroundJob?.cancel()
    foregroundJob = scope.launch { restartKeepAlive() }
}

private suspend fun RoomConversationViewModel.restartKeepAlive() {
    if (isDisposed) return
    keepAliveSessionID = null
    startKeepAliveIfConnected()
}

private suspend fun RoomConversationViewModel.startKeepAliveIfConnected() {
    if (isDisposed) return
    val live = currentSession
    if (!live.isConnected || keepAliveSessionID == live.id || !dependencies.isRadioReady()) return
    val service = dependencies.roomServerService() ?: return
    service.startSessionKeepAlive(live.id, live.publicKey)
    keepAliveSessionID = live.id
}

private suspend fun RoomConversationViewModel.stopKeepAlive() {
    val running = keepAliveSessionID ?: return
    keepAliveSessionID = null
    dependencies.roomServerService()?.stopSessionKeepAlive(running)
}

internal fun RoomConversationViewModel.disposePresence() {
    if (isDisposed) return
    isDisposed = true
    searchController.cancelTasks()
    initialLoadJob?.cancel()
    initialLoadJob = null
    foregroundJob?.cancel()
    foregroundJob = null
    serverEventJob?.cancel()
    serverEventJob = null
    sessionEventJob?.cancel()
    sessionEventJob = null
    servicesChangedJob?.cancel()
    servicesChangedJob = null
    boundServicesChanged = null
    dependencies.notifications.clearActiveRoomAsync(session.id)
    val running = keepAliveSessionID ?: return
    keepAliveSessionID = null
    dependencies.roomServerService()?.stopSessionKeepAliveAsync(running)
}

fun RoomConversationViewModel.setComposingText(text: String) {
    if (!senderScope.isActive) return
    composerVm.setText(text)
    syncComposerState()
}

fun RoomConversationViewModel.requestComposerFocus() {
    if (!senderScope.isActive) return
    composerVm.requestFocus()
}

private fun RoomConversationViewModel.canPostToRoom(): Boolean =
    currentSession.isConnected && currentSession.canPost && dependencies.isRadioReady()

internal fun RoomConversationViewModel.dispatchRoomSend(trimmed: String) {
    if (isAtBottom) {
        unreadWhileScrolledUp = 0
        scrollToBottomVersion += 1
    }
    publish()
    senderScope.launch {
        sendMessage(trimmed)
        notifyConversationList()
    }
}

fun RoomConversationViewModel.send() {
    if (!senderScope.isActive) return
    composerVm.send(isReady = canPostToRoom())
    syncComposerState()
}

fun RoomConversationViewModel.sendText(text: String) {
    if (!senderScope.isActive || text.isBlank()) return
    if (!composerVm.startCooldownIfReady(isReady = canPostToRoom())) return
    dispatchRoomSend(text)
}

fun RoomConversationViewModel.retry(messageId: Uuid) {
    if (!senderScope.isActive || !dependencies.isRadioReady()) return
    senderScope.launch {
        retryMessage(messageId)
        notifyConversationList()
    }
}

fun RoomConversationViewModel.refreshMessages() {
    if (!senderScope.isActive || isRefreshing) return
    if (!currentSession.isConnected || !dependencies.isRadioReady()) return
    val service = dependencies.roomServerService() ?: return
    val room = currentSession
    isRefreshing = true
    stateUpdates.update { it.copy(errorMessage = null, isRefreshing = true) }
    senderScope.launch {
        try {
            runReportingException(
                onFailure = { error ->
                    if (dependencies.roomServerService() === service) {
                        val message = dependencies.errorText(error) ?: dependencies.loadFailedMessage()
                        stateUpdates.update { it.copy(errorMessage = message) }
                    }
                },
            ) { service.refreshMessages(room.id) }
        } finally {
            isRefreshing = false
            if (senderScope.isActive) stateUpdates.update { it.copy(isRefreshing = false) }
        }
    }
}

fun RoomConversationViewModel.refreshSession() {
    senderScope.launch {
        refreshSessionNow()
    }
}

private suspend fun RoomConversationViewModel.notifyConversationList() {
    dependencies.onViewed?.invoke(session.id)
}

fun RoomConversationViewModel.loadOlderMessages() {
    if (!senderScope.isActive) return
    senderScope.launch {
        loadOlderMessagesPage()
    }
}

fun RoomConversationViewModel.clearError() {
    if (!senderScope.isActive) return
    stateUpdates.update { it.copy(errorMessage = null) }
}
