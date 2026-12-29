package one.meshcore.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.backup.OutgoingReactionRow
import one.meshcore.chat.linkpreview.LinkPreviewCache
import one.meshcore.chat.linkpreview.LinkPreviewController
import one.meshcore.chat.linkpreview.clear
import one.meshcore.chat.linkpreview.previewState
import one.meshcore.chat.linkpreview.rehydrate
import one.meshcore.chat.reactions.ReactionParser
import one.meshcore.chat.reactions.ReactionService
import one.meshcore.chat.reactions.ReactionStore
import one.meshcore.map.MapSnapshotStore
import one.meshcore.map.shouldClearMapSnapshotFailures
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.urlsafety.MalwareDomainFilter
import kotlin.concurrent.Volatile

class ChatThreadViewModel(
    val conversationID: ChatConversationID,
    internal val coordinator: ChatCoordinator,
    val scope: CoroutineScope,
    val dependencies: Dependencies,
) : AutoCloseable {
    internal var writer: ChatTimelineWriter? = null

    data class Dependencies(
        val errorMessages: () -> ChatErrorMessages,
        val store: () -> ChatThreadStore?,
        val messageService: () -> MessageService?,
        val currentContact: () -> ContactDto?,
        val currentChannel: () -> ChannelDto? = { null },
        val unreadCount: () -> Int,
        val isReady: () -> Boolean,
        val envInputs: () -> EnvInputs,
        val resolveSender: SenderNameResolver,
        val incomingAvatarTable: () -> Map<String, IncomingAvatarIdentity> = { emptyMap() },
        val activeConversation: ActiveConversationSink = ActiveConversationSink.NONE,
        val mapSnapshotStore: () -> MapSnapshotStore? = { null },
        val inlineImageDimensions: () -> InlineImageDimensionsStore? = { null },
        val linkPreviewCache: () -> LinkPreviewCache? = { null },
        val malwareFilter: () -> MalwareDomainFilter? = { null },
        val reactionService: () -> ReactionService? = { null },
        val reactionStore: () -> ReactionStore? = { null },
        val pendingScrollRequest: () -> ChatScrollRequest?,
        val consumePendingScrollRequest: (Uuid) -> Boolean,
        val onTransientSearchHighlight: (Uuid, List<String>) -> Unit = { _, _ -> },
        val onConversationsChanged: suspend () -> Unit = {},
    )

    internal val threadRenderState = MutableStateFlow(ChatThreadRenderState.EMPTY)

    val renderState: StateFlow<ChatThreadRenderState> = threadRenderState.asStateFlow()

    internal var loadGeneration = 0uL
    internal var completedInitialLoadGeneration: ULong? = null
    internal var buildInFlight = false
    internal var dividerMessageID: Uuid? = null
    internal var isBufferingTailArrivals = false
    internal val pendingTailArrivals = mutableListOf<MessageDto>()
    internal var isAtBottom = true
    internal var unreadWhileScrolledUp = 0
    internal var scrollToken = 0
    internal var scrollCommand: ScrollCommand? = null

    internal var didStageOpen = false

    internal var openUnreadCount = dependencies.unreadCount()

    internal var initialLoadSettled = false

    internal var anchorConsumed = false

    internal var openScrollIssued = false
    internal var contactRefreshSignal = 0
    internal var errorMessage: String? = null
    internal var sendErrorMessage: String? = null
    internal var errorBannerMessage: String? = null
    internal var channelSenderIndex = ChannelSenderIndex.EMPTY
    internal var lastEnvWasOffline: Boolean? = null
    internal var lastAppliedEnv: EnvInputs? = null
    internal var failedOutgoingReactionsByMessageID: Map<Uuid, List<OutgoingReactionRow>> = emptyMap()
    val messages: ChatErrorMessages get() = dependencies.errorMessages()

    internal var eventJobs: List<Job> = emptyList()

    @Volatile
    var isDisposed: Boolean = false
        internal set

    private val scopeSupervisor = SupervisorJob()
    internal val ownedScope = CoroutineScope(scope.coroutineContext + scopeSupervisor)
    internal val parentCompletion = scope.coroutineContext[Job]?.invokeOnCompletion { scopeSupervisor.cancel() }

    internal val isDM: Boolean get() = conversationID.conversation is ChatConversationID.ConversationKey.Dm

    internal val linkPreviewController: LinkPreviewController? =
        dependencies.linkPreviewCache()?.let { cache ->
            LinkPreviewController(
                cache = cache,
                malwareFilter = dependencies.malwareFilter() ?: MalwareDomainFilter { null },
                scope = scope,
                isChannelMessage = {
                    conversationID.conversation is ChatConversationID.ConversationKey.Channel
                },
                onRebuild = { id -> rebuildRenderItem(id) },
            )
        }

    internal val inlineImagePrefetcher: InlineImagePrefetcher? =
        dependencies.linkPreviewCache()?.let { cache ->
            InlineImagePrefetcher(
                cache = cache,
                dimensionsStore = dependencies.inlineImageDimensions(),
            )
        }

    internal val admission = ChatThreadAdmission(this)
    internal val sendActions = ChatThreadSend(this, admission)

    init {
        bind()
    }

    override fun close() {
        cleanup()
    }
}

fun ChatThreadViewModel.bind() {
    writer = coordinator.bindWriter(
        owner = this,
        role = ChatWriterRole.INTERACTIVE,
        renderItemRebuilder = { id -> rebuildRenderItem(id) },
        renderStateInvalidated = { buildItems() },
    )
    if (coordinator.renderState.items.isNotEmpty()) {
        publish()
    }
}

fun ChatThreadViewModel.start(incoming: Flow<IncomingMessageEvent>, status: Flow<MessageStatusEvent>) {
    eventJobs.forEach { it.cancel() }
    val jobs = mutableListOf(
        scope.launch { incoming.collect { handleIncoming(it) } },
        scope.launch { status.collect { handleStatus(it) } },
    )
    dependencies.mapSnapshotStore()?.let { store ->
        jobs += scope.launch {
            store.resolutions.collect { buildItems() }
        }
    }
    dependencies.inlineImageDimensions()?.let { store ->
        jobs += scope.launch {
            store.resolutions.collect { buildItems() }
        }
    }
    eventJobs = jobs
}

fun ChatThreadViewModel.stop() {
    eventJobs.forEach { it.cancel() }
    eventJobs = emptyList()
}

suspend fun ChatThreadViewModel.handleMessagesCleared(contactID: Uuid) {
    val key = conversationID.conversation
    if (key is ChatConversationID.ConversationKey.Dm && key.contactID == contactID) {
        loadInitial(ChatPopulateMode.REPLACE)
    }
}

suspend fun ChatThreadViewModel.handleChannelSenderBlocked() {
    val key = conversationID.conversation
    if (key is ChatConversationID.ConversationKey.Channel) {
        loadInitial(ChatPopulateMode.REPLACE)
    }
}

suspend fun ChatThreadViewModel.handleIncoming(event: IncomingMessageEvent) {
    when (event) {
        is IncomingMessageEvent.DirectMessageReceived -> {
            val key = conversationID.conversation
            if (key is ChatConversationID.ConversationKey.Dm && key.contactID == event.contactID) {
                admission.admit(event.message)
                markOpenThreadMentionSeen(event.message)
            }
        }

        is IncomingMessageEvent.ChannelMessageReceived -> {
            val key = conversationID.conversation
            if (key is ChatConversationID.ConversationKey.Channel &&
                key.channelID == event.channelID &&
                event.message.radioID == conversationID.radioID
            ) {
                admission.admit(event.message)
                markOpenThreadMentionSeen(event.message)
            }
        }
    }
}

suspend fun ChatThreadViewModel.handleStatus(event: MessageStatusEvent) {
    when (event) {
        is MessageStatusEvent.StatusResolved -> {
            writer?.applyStatusUpdate(event.messageID, event.status, event.roundTripTime)
            if (event.timestampUpdated) {
                writer?.enqueueReload(event.messageID)
            }
            publish()
        }

        is MessageStatusEvent.Resent -> {
            writer?.enqueueReload(event.messageID)
            dependencies.onConversationsChanged()
        }
        is MessageStatusEvent.Failed -> {
            writer?.enqueueReload(event.messageID)
            presentFailedOutgoingReaction(event.messageID)
            markFailedSendSeenIfCurrent(event.messageID)
            dependencies.onConversationsChanged()
        }
        is MessageStatusEvent.Retrying -> writer?.enqueueReload(event.messageID)
        is MessageStatusEvent.HeardRepeatRecorded -> writer?.enqueueReload(event.messageID)
        is MessageStatusEvent.ReactionCommitted -> writer?.enqueueReload(event.messageID)
        is MessageStatusEvent.ReactionStatusResolved -> {
            writer?.enqueueReload(event.messageID)
            refreshFailedOutgoingReactions()
            if (event.status.isFailed) {
                markFailedReactionSeenIfCurrent(event.contactID, event.channelID, event.messageID)
            }
            dependencies.onConversationsChanged()
        }
        is MessageStatusEvent.ReactionDeleted -> {
            writer?.enqueueReload(event.messageID)
            removeFailedOutgoingReaction(event.reactionID)
            publish()
            dependencies.onConversationsChanged()
        }
        is MessageStatusEvent.MessagesRegionUpdated ->
            writer?.enqueueReload(event.messageIDs.toSet())

        is MessageStatusEvent.RoutingChanged -> {
            val key = conversationID.conversation
            if (key is ChatConversationID.ConversationKey.Dm && key.contactID == event.contactID) {
                contactRefreshSignal += 1
                publish()
            }
        }
    }
}

private suspend fun ChatThreadViewModel.presentFailedOutgoingReaction(messageID: Uuid) {
    val store = dependencies.store() ?: return
    val message = store.fetchMessage(messageID) ?: return
    if (!message.isOutgoing || message.status != MessageStatus.FAILED || !isReactionText(message)) return
    val current = when (val key = conversationID.conversation) {
        is ChatConversationID.ConversationKey.Dm ->
            message.radioID == conversationID.radioID && message.contactID == key.contactID
        is ChatConversationID.ConversationKey.Channel ->
            message.radioID == conversationID.radioID && message.channelID == key.channelID
    }
    if (!current) return
    sendErrorMessage = messages.unableToSend
    publish()
}

// Non-suspending because the host cancels the thread scope during dispose;
// launching a release on it would leave the conversation claimed.
fun ChatThreadViewModel.cleanup() {
    isDisposed = true
    eventJobs.forEach { it.cancel() }
    eventJobs = emptyList()
    ownedScope.cancel()
    parentCompletion?.dispose()
    linkPreviewController?.clear()
    coordinator.releaseWriter(this)
    writer = null
    dependencies.activeConversation.clearActiveAsync(conversationID)
}

fun ChatThreadViewModel.launchAction(action: suspend ChatThreadViewModel.() -> Unit): Job? =
    ownedScope.launch { this@launchAction.action() }

suspend fun ChatThreadViewModel.sendMessage(text: String) = sendActions.sendMessage(text)

suspend fun ChatThreadViewModel.sendMessageAdmitting(text: String): Boolean = sendActions.sendMessageAdmitting(text)

suspend fun ChatThreadViewModel.retryMessage(messageID: Uuid, isResend: Boolean = false) =
    sendActions.retryMessage(messageID, isResend)

suspend fun ChatThreadViewModel.deleteMessage(messageID: Uuid) = sendActions.deleteMessage(messageID)

suspend fun ChatThreadViewModel.retryReaction(reactionID: Uuid) = sendActions.retryReaction(reactionID)

suspend fun ChatThreadViewModel.deleteReaction(reactionID: Uuid) = sendActions.deleteReaction(reactionID)

fun ChatThreadViewModel.surfaceReactionFailure(error: Throwable) {
    errorMessage = messages.userFacing(error, messages.sendFailed)
    publish()
}

fun ChatThreadViewModel.clearError() {
    errorMessage = null
    publish()
}

fun ChatThreadViewModel.clearSendError() {
    sendErrorMessage = null
    publish()
}

fun ChatThreadViewModel.clearErrorBanner() {
    errorBannerMessage = null
    publish()
}

suspend fun ChatThreadViewModel.notifyConversationsChanged() = dependencies.onConversationsChanged()

fun ChatThreadViewModel.setNearBottom(atBottom: Boolean) {
    if (isAtBottom == atBottom) return
    isAtBottom = atBottom
    if (atBottom) unreadWhileScrolledUp = 0
    publish()
}

fun ChatThreadViewModel.requestScrollToBottom() {
    if (coordinator.renderState.hasNewerMessages) {
        ownedScope.launch { returnToLiveTail() }
        return
    }
    landAtBottom()
    publish()
}

fun ChatThreadViewModel.requestPinToBottom() {
    if (!isAtBottom || coordinator.renderState.hasNewerMessages) return
    landAtBottom()
    publish()
}

internal fun ChatThreadViewModel.scrollToMessage(messageId: Uuid, animated: Boolean = true) {
    scrollToken += 1
    scrollCommand = ScrollCommand.ToMessage(messageId, scrollToken, animated = animated)
    isAtBottom = false
    publish()
}

internal fun ChatThreadViewModel.markOpenThreadMentionSeen(message: MessageDto) {
    if (message.containsSelfMention && !message.mentionSeen) onMentionSeen(message.id)
}

fun ChatThreadViewModel.onMentionSeen(messageId: Uuid) {
    val item = coordinator.renderState.items.firstOrNull { it.id == messageId } ?: return
    if (!item.envelope.containsSelfMention || item.envelope.mentionSeen) return
    scope.launch {
        runChatThreadStatusWrite(scope) { dependencies.store()?.markMentionSeen(messageId) }
        writer?.applyMentionSeen(messageId)
        publish()
    }
}

internal fun ChatThreadViewModel.isReactionText(message: MessageDto): Boolean = if (isDM) {
    ReactionParser.parseDM(message.text) != null
} else {
    ReactionParser.parse(message.text) != null
}

internal fun ChatThreadViewModel.currentEnvInputs(): EnvInputs {
    val env = dependencies.envInputs()
    if (shouldClearMapSnapshotFailures(lastEnvWasOffline == true, env.isOffline)) {
        dependencies.mapSnapshotStore()?.clearFailures()
    }
    lastEnvWasOffline = env.isOffline
    lastAppliedEnv = env
    return env
}

internal fun ChatThreadViewModel.buildItems() {
    val liveWriter = writer?.takeIf { it.isCurrent }
    if (liveWriter == null) {
        buildInFlight = false
        return
    }
    buildInFlight = true
    val env = currentEnvInputs()
    val store = dependencies.mapSnapshotStore()
    val preview = linkPreviewController
    if (preview != null) {
        rehydrateStoredPreviews(coordinator.messages, preview)
    }
    val inputs = buildThreadInputs(
        messages = coordinator.messages,
        dividerMessageID = dividerMessageID,
        resolveSender = dependencies.resolveSender,
        context = MessageBuildContext(
            currentUserName = env.currentUserName,
            mapSnapshotStore = store,
            inlineImageDimensions = dependencies.inlineImageDimensions(),
            envInputs = env,
            linkPreviewController = preview,
            incomingAvatarTable = dependencies.incomingAvatarTable,
        ),
    )
    liveWriter.rebuildItems(inputs, env, onCancel = { buildInFlight = false }) {
        buildInFlight = false
        applyInitialScrollIfReady()
        publish()
    }
}

internal fun ChatThreadViewModel.rebuildRenderItem(id: Uuid) {
    val message = coordinator.messagesByID[id] ?: return
    val index = coordinator.messages.indexOfFirst { it.id == id }
    val previous = if (index > 0) coordinator.messages[index - 1] else null
    val next = if (index >= 0 && index < coordinator.messages.lastIndex) {
        coordinator.messages[index + 1]
    } else {
        null
    }
    val flags = computeDisplayFlags(message, previous, next)
    val env = dependencies.envInputs()
    val inputs = buildInputsForMessage(
        message = message,
        flags = flags,
        dividerMessageID = dividerMessageID,
        resolveSender = dependencies.resolveSender,
        context = MessageBuildContext(
            currentUserName = env.currentUserName,
            mapSnapshotStore = dependencies.mapSnapshotStore(),
            inlineImageDimensions = dependencies.inlineImageDimensions(),
            envInputs = env,
            linkPreviewController = linkPreviewController,
            incomingAvatarTable = dependencies.incomingAvatarTable,
        ),
    )
    val item = MessageFragmentBuilder.makeItem(message, inputs, env)
    writer?.updateRenderItem(id) { item }
    publish()
}

internal fun ChatThreadViewModel.rehydrateStoredPreviews(messages: List<MessageDto>, preview: LinkPreviewController) {
    messages.mapNotNull { message -> storedPreviewData(message)?.let { message.id to it } }
        .filter { (id, _) -> preview.previewState(id) != PreviewLoadState.LOADED }
        .forEach { (id, data) -> preview.rehydrate(id, data, notify = false) }
}

fun ChatThreadViewModel.messageByID(id: Uuid): MessageDto? = coordinator.messagesByID[id]

internal fun ChatThreadViewModel.publish() {
    val coordinatorState = coordinator.renderState
    val phase = if (buildInFlight && coordinatorState.items.isEmpty()) {
        ChatRenderState.LoadPhase.LOADING
    } else {
        coordinatorState.phase
    }
    threadRenderState.value = ChatThreadRenderState(
        items = coordinatorState.items,
        phase = phase,
        hasMoreMessages = coordinatorState.hasMoreMessages,
        isLoadingOlder = coordinatorState.isLoadingOlder,
        hasNewerMessages = coordinatorState.hasNewerMessages,
        isLoadingNewer = coordinatorState.isLoadingNewer,
        newMessagesDividerMessageID = dividerMessageID,
        isAtBottom = isAtBottom,
        unreadWhileScrolledUp = unreadWhileScrolledUp,
        scrollCommand = scrollCommand,
        contactRefreshSignal = contactRefreshSignal,
        completedInitialLoadGeneration = completedInitialLoadGeneration,
        errorMessage = errorMessage,
        sendErrorMessage = sendErrorMessage,
        errorBannerMessage = errorBannerMessage,
        channelSenders = channelSenderIndex.senders,
        channelSenderOrder = channelSenderIndex.order,
        firstSnapshot = currentFirstSnapshot(),
        itemIndexByID = coordinatorState.itemIndexByID,
        failedOutgoingReactionsByMessageID = failedOutgoingReactionsByMessageID,
    )
}

fun ChatThreadViewModel.refreshSenderNames() {
    if (coordinator.messages.isEmpty()) return
    buildItems()
}

fun ChatThreadViewModel.applyEnvInputs() {
    val env = dependencies.envInputs()
    if (env == lastAppliedEnv) return
    buildItems()
}
