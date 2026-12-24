package one.meshcore.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.chat.linkpreview.LinkPreviewCache
import one.meshcore.chat.reactions.ReactionService
import one.meshcore.map.MapSnapshotStore
import one.meshcore.model.Uuid
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.urlsafety.MalwareDomainFilter

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LongParameterList")
fun TestScope.makeThreadViewModel(
    store: FakeChatThreadStore = FakeChatThreadStore(),
    storeProvider: () -> ChatThreadStore? = { store },
    conversationID: ChatConversationID = ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT),
    unreadCount: () -> Int = { 0 },
    isReady: () -> Boolean = { true },
    currentContact: () -> ContactDto? = { null },
    messageService: () -> MessageService? = { null },
    envInputs: () -> EnvInputs = { EnvInputs(currentUserName = "Me", showIncomingSendTime = false) },
    activeConversation: ActiveConversationSink = ActiveConversationSink.NONE,
    linkPreviewCache: () -> LinkPreviewCache? = { null },
    malwareFilter: () -> MalwareDomainFilter? = { null },
    reactionService: () -> ReactionService? = { null },
    pendingScrollRequest: () -> ChatScrollRequest? = { null },
    consumePendingScrollRequest: (Uuid) -> Boolean = { false },
    onTransientSearchHighlight: (Uuid, List<String>) -> Unit = { _, _ -> },
    onConversationsChanged: suspend () -> Unit = {},
    mapSnapshotStore: () -> MapSnapshotStore? = { null },
    inlineImageDimensions: () -> InlineImageDimensionsStore? = { null },
    errorMessages: () -> ChatErrorMessages = { ChatErrorMessages.developerEnglish() },
    coordinator: ChatCoordinator? = null,
    viewModelScope: CoroutineScope = backgroundScope,
): Pair<ChatThreadViewModel, ChatCoordinator> {
    val coordinatorInstance = coordinator ?: ChatCoordinator(
        conversationID = conversationID,
        store = store,
        scope = backgroundScope,
        computeDispatcher = StandardTestDispatcher(testScheduler),
    )
    val viewModel = ChatThreadViewModel(
        conversationID = conversationID,
        coordinator = coordinatorInstance,
        scope = viewModelScope,
        dependencies = ChatThreadViewModel.Dependencies(
            errorMessages = errorMessages,
            store = storeProvider,
            messageService = messageService,
            currentContact = currentContact,
            unreadCount = unreadCount,
            isReady = isReady,
            envInputs = envInputs,
            resolveSender = TEST_SENDER_RESOLVER,
            activeConversation = activeConversation,
            linkPreviewCache = linkPreviewCache,
            malwareFilter = malwareFilter,
            reactionService = reactionService,
            pendingScrollRequest = pendingScrollRequest,
            consumePendingScrollRequest = consumePendingScrollRequest,
            onTransientSearchHighlight = onTransientSearchHighlight,
            onConversationsChanged = onConversationsChanged,
            mapSnapshotStore = mapSnapshotStore,
            inlineImageDimensions = inlineImageDimensions,
        ),
    )
    return viewModel to coordinatorInstance
}

fun FakeChatThreadStore.asMessageStore(): MessageStore = object : MessageStore {
    override suspend fun fetchMessage(id: Uuid): MessageDto? = this@asMessageStore.fetchMessage(id)

    override suspend fun updateMessageText(id: Uuid, text: String) {
        rows = rows.map { if (it.id == id) it.copy(text = text) else it }
    }
}
