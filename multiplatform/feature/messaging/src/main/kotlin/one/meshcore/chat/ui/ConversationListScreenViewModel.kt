package one.meshcore.chat.ui

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactoryKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.channel.ChannelService
import one.meshcore.chat.ChatErrorMessages
import one.meshcore.chat.ChatFilter
import one.meshcore.chat.ChatPreviewPrewarmer
import one.meshcore.chat.ChatTimelinePrimer
import one.meshcore.chat.Conversation
import one.meshcore.chat.ConversationListState
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.MessageStatusEvent
import one.meshcore.chat.NewChatContactFilter
import one.meshcore.chat.reactions.ReactionParser
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.core.resources.R
import one.meshcore.di.ListInvalidationBus
import one.meshcore.model.Uuid
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.DEFAULT_MESH_SEQ_LABEL
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.removeDeliveredForChannel
import one.meshcore.notification.removeDeliveredForRoom
import one.meshcore.room.RoomServerEvent
import one.meshcore.runExceptionFallback
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.settings.ActivePartitionTracker

private const val KEY_SEARCH_TEXT = "conversationSearchText"
private const val KEY_FILTER = "conversationFilter"
private const val KEY_SHOW_NEW_CHAT = "conversationShowNewChat"
private const val KEY_NEW_CHAT_SEARCH_TEXT = "conversationNewChatSearchText"

@Immutable
data class NewChatState(
    val contacts: List<ContactDto> = emptyList(),
    val searchText: String = "",
    val isLoading: Boolean = false,
    val hasLoadedOnce: Boolean = false,
)

@Suppress("LongParameterList", "TooManyFunctions")
class ConversationListScreenViewModel(
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    internal val store: () -> ConversationListStore? = { null },
    private val contactService: () -> ContactService? = { null },
    internal val channelService: () -> ChannelService? = { null },
    internal val offlineChannelService: (suspend () -> ChannelService?)? = null,
    internal val radioId: () -> Uuid? = { null },
    val connectionState: StateFlow<RadioConnectionState> =
        MutableStateFlow(RadioConnectionState.Disconnected.Idle),
    val selectedRouteFlow: StateFlow<ChatRoute?> = MutableStateFlow(null),
    val listInvalidations: Flow<Unit> = emptyFlow(),
    private val statusEvents: () -> Flow<MessageStatusEvent> = { emptyFlow() },
    private val roomEvents: () -> Flow<RoomServerEvent> = { emptyFlow() },
    internal val clearChannelNotifications: suspend (channelID: Uuid, radioID: Uuid) -> Unit = { _, _ -> },
    internal val updateBadge: suspend () -> Unit = {},
    internal val clearDeliveredNotifications: suspend (Conversation) -> Unit = {},
    internal val removeConversationShortcut: suspend (Conversation) -> Unit = {},
    private val prewarmConversationPreviewsAction: suspend (List<Conversation>) -> Unit = {},
    private val prefetchConversationAction: suspend (Conversation) -> Unit = {},
    internal val mcoImagePreviewLabel: () -> String = { DEFAULT_MCO_IMAGE_PREVIEW_LABEL },
    internal val meshSeqPreviewLabel: () -> String = { DEFAULT_MESH_SEQ_LABEL },
    private val contactStore: () -> ContactStore? = { contactService()?.store },
    internal val errorMessages: (() -> ChatErrorMessages)? = null,
    internal val isReaction: (MessageDto) -> Boolean = { message ->
        ReactionParser.isSentReactionText(message.text, isDM = message.channelID == null)
    },
    private val isReadyOverride: (() -> Boolean)? = null,
    observeLiveUpdates: Boolean = false,
    sessionServices: Flow<RustHostServices?> = MutableStateFlow(null),
    private val searchErrorText: () -> String = { "" },
) : ViewModel() {
    @AssistedInject
    constructor(
        @Assisted savedStateHandle: SavedStateHandle,
        appContext: Context,
        activePartition: ActivePartitionTracker,
        contactStore: ContactStore,
        conversationListStore: ConversationListStore,
        rustHostProvider: RustRuntimeHostProvider,
        activeSession: ActiveSessionProvider,
        appState: AppSessionCoordinator,
        notificationCoordinator: NotificationCoordinator,
        listInvalidationBus: ListInvalidationBus,
        navigationCoordinator: NavigationCoordinator,
        chatPreviewPrewarmer: Lazy<ChatPreviewPrewarmer>,
        chatTimelinePrimer: ChatTimelinePrimer,
    ) : this(
        savedStateHandle = savedStateHandle,
        store = { activeSession.services?.conversationListStore ?: conversationListStore },
        contactService = { activeSession.services?.contactService },
        channelService = { activeSession.services?.channelService },
        offlineChannelService = {
            ChannelService(rustHostProvider.awaitHost(), RustConversationListStore(rustHostProvider))
        },
        radioId = { activePartition.currentRadioId() },
        connectionState = appState.connectionState,
        selectedRouteFlow = navigationCoordinator.chatsSelectedRoute,
        listInvalidations = listInvalidationBus.conversationInvalidations,
        statusEvents = { liveMessageStatusEventsForSession(activeSession) },
        roomEvents = { activeSession.services?.roomServerService?.events ?: emptyFlow() },
        clearChannelNotifications = { channelID, radio ->
            notificationCoordinator.removeDeliveredForChannel(radio, channelID)
            notificationCoordinator.updateBadge()
        },
        updateBadge = { notificationCoordinator.updateBadge() },
        clearDeliveredNotifications = { conversation ->
            when (conversation) {
                is Conversation.Direct ->
                    notificationCoordinator.removeDeliveredForContact(conversation.contact.id)
                is Conversation.Channel -> notificationCoordinator.removeDeliveredForChannel(
                    conversation.channel.radioID,
                    conversation.channel.id,
                )
                is Conversation.Room ->
                    notificationCoordinator.removeDeliveredForRoom(conversation.room.id)
            }
        },
        removeConversationShortcut = { conversation ->
            val key = when (conversation) {
                is Conversation.Direct -> null
                is Conversation.Channel -> ConversationKey.channel(
                    conversation.channel.radioID,
                    conversation.channel.id,
                )
                is Conversation.Room -> ConversationKey.room(conversation.room.id)
            }
            if (key != null) {
                notificationCoordinator.removeConversationShortcuts(listOf(key))
            }
        },
        prewarmConversationPreviewsAction = { conversations ->
            chatPreviewPrewarmer.value.prewarmTop(conversations)
        },
        prefetchConversationAction = { conversation ->
            chatTimelinePrimer.prefetch(conversation)
        },
        mcoImagePreviewLabel = { appContext.getString(R.string.chats_mcoimg_image) },
        meshSeqPreviewLabel = { appContext.getString(R.string.chats_meshseq_sequence) },
        contactStore = { contactStore },
        observeLiveUpdates = true,
        sessionServices = activeSession.servicesFlow,
        searchErrorText = { appContext.getString(R.string.chats_search_error) },
    )

    internal val listState = MutableStateFlow(ConversationListState())
    val state: StateFlow<ConversationListState> = listState.asStateFlow()
    internal val reloadMutex = Mutex()
    internal val failedSendRefreshGeneration = MutableStateFlow(0L)
    internal var loadedRadioID: Uuid? = null
    internal val loadedRadioIDState: Uuid? get() = loadedRadioID
    internal val observedRadioId = MutableStateFlow<Uuid?>(null)

    internal val globalSearchController = GlobalChatSearchController(
        scope = viewModelScope,
        searchAction = { targetRadioId, query, filter, limit ->
            store()?.searchGlobalMessages(targetRadioId, query, filter, limit).orEmpty()
        },
        currentRadioID = radioId,
        errorMessage = searchErrorText,
    )
    val globalSearchState: StateFlow<GlobalChatSearchUiState> get() = globalSearchController.state

    private val _showNewChat = MutableStateFlow(savedStateHandle.get<Boolean>(KEY_SHOW_NEW_CHAT) == true)
    val showNewChat: StateFlow<Boolean> = _showNewChat.asStateFlow()

    private val _newChatState = MutableStateFlow(NewChatState())
    val newChatState: StateFlow<NewChatState> = _newChatState.asStateFlow()

    internal val optionalMessages: ChatErrorMessages? get() = errorMessages?.invoke()

    internal fun isReadyNow(): Boolean = isReadyOverride?.invoke() ?: connectionState.value.isReady

    internal fun ownsReload(store: ConversationListStore, radioID: Uuid): Boolean =
        this.store() === store && radioId() == radioID

    init {
        savedStateHandle.get<String>(KEY_SEARCH_TEXT)?.let(::setSearchText)
        savedStateHandle.get<String>(KEY_FILTER)?.let { name ->
            ChatFilter.entries.firstOrNull { it.name == name }?.let(::setFilter)
        }
        savedStateHandle.get<String>(KEY_NEW_CHAT_SEARCH_TEXT)?.let(::setNewChatSearchText)
        viewModelScope.launch {
            observedRadioId.drop(1).distinctUntilChanged().collect {
                globalSearchController.handleRadioChanged()
            }
        }
        if (observeLiveUpdates) {
            viewModelScope.launch {
                combine(sessionServices, connectionState) { _, _ -> Unit }.collectLatest {
                    reload()
                    prewarmConversationPreviews(listState.value.snapshot.all)
                }
            }
            viewModelScope.launch {
                combine(
                    listState.subscriptionCount.map { it > 0 }.distinctUntilChanged(),
                    sessionServices,
                    connectionState,
                    observedRadioId,
                ) { isForeground, _, _, _ ->
                    if (!isForeground) null else store()?.let { current -> radioId()?.let { id -> current to id } }
                }
                    .distinctUntilChanged()
                    .collectLatest { target ->
                        val (currentStore, radioID) = target ?: return@collectLatest
                        val snapshotFlow = currentStore.observeConversationListSnapshot(radioID)
                        if (snapshotFlow != null) {
                            snapshotFlow
                                .conflate()
                                .collect { snapshot ->
                                    applyObservedSnapshot(currentStore, radioID, snapshot)
                                }
                        } else {
                            combine(
                                currentStore.observeConversationContacts(radioID),
                                currentStore.observeChannels(radioID),
                                currentStore.observeRoomMemberships(radioID),
                            ) { contacts, channels, rooms -> Triple(contacts, channels, rooms) }
                                .conflate()
                                .collect { (contacts, channels, rooms) ->
                                    applyObservedConversations(currentStore, radioID, contacts, channels, rooms)
                                }
                        }
                    }
            }
            viewModelScope.launch {
                connectionState.collectLatest { state ->
                    if (!state.canCollectThreadEvents) return@collectLatest
                    launch {
                        statusEvents().collect { event ->
                            if (shouldRefreshFailedSendIndicators(event)) refreshFailedSendIndicators()
                        }
                    }
                    launch {
                        roomEvents().collect { event ->
                            if (shouldRefreshFailedSendIndicators(event)) refreshFailedSendIndicators()
                        }
                    }
                }
            }
            viewModelScope.launch {
                collectConversationListInvalidations(
                    invalidations = listInvalidations,
                    reload = { reload() },
                    prewarm = { prewarmConversationPreviews(listState.value.snapshot.all) },
                )
            }
        }
    }

    fun currentStore(): ConversationListStore? = store()

    fun currentContactService(): ContactService? = contactService()

    fun currentRadioId(): Uuid? = radioId()

    fun statusEventsFlow(): Flow<MessageStatusEvent> = statusEvents()

    fun roomEventsFlow(): Flow<RoomServerEvent> = roomEvents()

    fun setSearchText(text: String) {
        savedStateHandle[KEY_SEARCH_TEXT] = text
        listState.update { it.copy(searchText = text) }
        globalSearchController.updateSearch(text, listState.value.filter)
    }

    fun setFilter(filter: ChatFilter) {
        savedStateHandle[KEY_FILTER] = filter.name
        listState.update { it.copy(filter = filter) }
        globalSearchController.updateSearch(listState.value.searchText, filter)
    }

    fun retryGlobalSearch() {
        globalSearchController.retry()
    }

    fun setShowNewChat(show: Boolean) {
        savedStateHandle[KEY_SHOW_NEW_CHAT] = show
        _showNewChat.value = show
    }

    fun setNewChatSearchText(text: String) {
        savedStateHandle[KEY_NEW_CHAT_SEARCH_TEXT] = text
        _newChatState.update { it.copy(searchText = text) }
    }

    fun eligibleNewChatContacts(state: NewChatState): List<ContactDto> =
        NewChatContactFilter.eligibleContacts(state.contacts, state.searchText)

    suspend fun loadNewChatContacts() {
        val store = contactStore()
        val radio = radioId()
        if (store == null || radio == null) {
            _newChatState.update {
                it.copy(contacts = emptyList(), isLoading = false, hasLoadedOnce = true)
            }
            return
        }
        _newChatState.update { it.copy(isLoading = true) }
        val loaded = runExceptionFallback({ null }) { store.fetchContacts(radio) }
        _newChatState.update {
            it.copy(contacts = loaded.orEmpty(), isLoading = false, hasLoadedOnce = true)
        }
    }

    suspend fun prewarmConversationPreviews(conversations: List<Conversation>) =
        prewarmConversationPreviewsAction(conversations)

    suspend fun prefetchConversation(conversation: Conversation) = prefetchConversationAction(conversation)

    override fun onCleared() {
        globalSearchController.cancel()
        super.onCleared()
    }

    @AssistedFactory
    @ViewModelAssistedFactoryKey(ConversationListScreenViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): ConversationListScreenViewModel =
            create(extras.createSavedStateHandle())

        fun create(@Assisted savedStateHandle: SavedStateHandle): ConversationListScreenViewModel
    }

    companion object {
        const val CONTACT_PREVIEW_LIMIT = 1
        const val CHANNEL_PREVIEW_LIMIT = 1
        const val DEFAULT_MCO_IMAGE_PREVIEW_LABEL = "Pixel drawing"
        const val RADIO_DELETE_TIMEOUT_MS = 7_000L
    }
}

private fun liveMessageStatusEventsForSession(activeSession: ActiveSessionProvider): Flow<MessageStatusEvent> =
    one.meshcore.chat.liveMessageStatusEvents { activeSession.services?.messageService }
