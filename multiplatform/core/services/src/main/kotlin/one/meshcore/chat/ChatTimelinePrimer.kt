package one.meshcore.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.chat.reactions.ReactionParser
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid

class ChatTimelinePrimer(private val hooks: Hooks) {
    data class Hooks(
        val registry: () -> ChatCoordinatorRegistry?,
        val store: () -> ChatCoordinatorStore?,
        val isConversationActive: suspend (ChatConversationID) -> Boolean,
        val unknownLabel: suspend () -> String,
        val warmPreviews: suspend (Conversation) -> Unit = {},
        val loadContacts: suspend (Uuid) -> List<ContactDto> = { emptyList() },
        val envInputs: suspend () -> EnvInputs = { EnvInputs.DEFAULT },
    )

    suspend fun prefetch(conversation: Conversation) {
        val id = conversation.coordinatorID() ?: return
        if (hooks.isConversationActive(id)) return
        val existing = hooks.registry()?.existingCoordinator(id)
        if (existing != null && existing.renderState.phase == ChatRenderState.LoadPhase.LOADED) return
        prime(conversation)
    }

    suspend fun prime(conversation: Conversation) {
        val id = conversation.coordinatorID() ?: return
        if (hooks.isConversationActive(id)) return
        val registry = hooks.registry() ?: return
        val store = hooks.store() ?: return
        warmSenderTables(conversation)
        val coordinator = registry.coordinator(id)
        val writer = coordinator.bindWriter(this, ChatWriterRole.PRIME) ?: return
        val window = store.fetchMessageWindow(
            id,
            null,
            ChatCoordinator.initialPageSize(conversation.unreadCount),
        )
        if (hooks.isConversationActive(id) || !writer.isCurrent) return
        val isDM = conversation is Conversation.Direct
        val unfiltered = window.messages
        val isHidden: (MessageDto) -> Boolean = { message ->
            isHiddenOutgoingReaction(message) { ReactionParser.isSentReactionText(it.text, isDM) }
        }
        val lastReadWatermark = when (conversation) {
            is Conversation.Direct -> conversation.contact.lastReadWatermark
            is Conversation.Channel -> conversation.channel.lastReadWatermark
            is Conversation.Room -> conversation.session.lastReadWatermark
        }
        val hasUnreadReminder = when (conversation) {
            is Conversation.Direct -> conversation.contact.hasUnreadReminder
            is Conversation.Channel -> conversation.channel.hasUnreadReminder
            is Conversation.Room -> conversation.session.hasUnreadReminder
        }
        val dividerMessageID = computeNewMessagesDivider(
            messages = unfiltered,
            lastReadWatermark = lastReadWatermark,
            unreadCount = conversation.unreadCount,
            hasUnreadReminder = hasUnreadReminder,
            isDM = isDM,
            isHiddenReaction = { message, _ -> isHidden(message) },
        )
        val visible = unfiltered.filterNot(isHidden)
        val env = bakeEnv(conversation, hooks.envInputs())
        val tables = senderTables(conversation)
        val resolveSender = channelAwareSenderResolver(tables, unknownLabel = hooks.unknownLabel())
        val incomingAvatars = { tables().incomingAvatars }
        val inputs = buildThreadInputs(
            messages = visible,
            dividerMessageID = dividerMessageID,
            resolveSender = resolveSender,
            context = MessageBuildContext(
                currentUserName = env.currentUserName,
                envInputs = env,
                incomingAvatarTable = incomingAvatars,
            ),
        )
        val built = inputs.map { (message, perMessage) ->
            MessageFragmentBuilder.makeItem(message, perMessage, env)
        }
        writer.replaceAll(visible)
        writer.updateRenderState {
            it.copy(
                items = built,
                itemIndexByID = built.indexByID(),
                hasMoreMessages = window.hasMore,
                totalFetchedCount = unfiltered.size,
                isLoadingOlder = false,
            )
        }
        hooks.warmPreviews(conversation)
    }

    private suspend fun warmSenderTables(conversation: Conversation) {
        if (conversation !is Conversation.Channel) return
        val contacts = hooks.loadContacts(conversation.channel.radioID)
        val tables = ChannelSenderTables.from(contacts)
        ChannelSenderTableStore.replace(conversation.channel.radioID, tables)
    }
}

private fun bakeEnv(conversation: Conversation, env: EnvInputs): EnvInputs {
    val channel = (conversation as? Conversation.Channel)?.channel
    return if (suppressesMapPreviews(channel)) env.copy(showMapPreviews = false) else env
}

private fun senderTables(conversation: Conversation): () -> ChannelSenderTables = {
    when (conversation) {
        is Conversation.Channel -> ChannelSenderTableStore.tables(conversation.channel.radioID)
        is Conversation.Direct, is Conversation.Room -> ChannelSenderTables.EMPTY
    }
}

private fun Conversation.coordinatorID(): ChatConversationID? = when (this) {
    is Conversation.Direct -> ChatConversationID.dm(contact.radioID, contact.id)
    is Conversation.Channel -> ChatConversationID.channel(channel.radioID, channel.id)
    is Conversation.Room -> null
}

class ChatTimelineWriter internal constructor(
    private val coordinator: ChatCoordinator,
    private val generation: ULong,
    val role: ChatWriterRole,
) {
    val isCurrent: Boolean
        get() = generation == coordinator.writerGeneration

    private inline fun ifCurrent(body: () -> Unit) {
        if (isCurrent) body()
    }

    fun replaceAll(newMessages: List<MessageDto>) {
        ifCurrent { coordinator.replaceAll(newMessages) }
    }

    fun prepend(older: List<MessageDto>) {
        ifCurrent { coordinator.prepend(older) }
    }

    fun append(message: MessageDto): Boolean {
        var appended = false
        ifCurrent { appended = coordinator.append(message) }
        return appended
    }

    fun update(messageID: Uuid, transform: (MessageDto) -> MessageDto) {
        ifCurrent { coordinator.update(messageID, transform) }
    }

    fun remove(messageID: Uuid) {
        ifCurrent { coordinator.remove(messageID) }
    }

    fun replaceMessagesPreservingByID(reordered: List<MessageDto>) {
        ifCurrent { coordinator.replaceMessagesPreservingByID(reordered) }
    }

    fun applyStatusUpdate(
        messageID: Uuid,
        status: MessageStatus,
        roundTripTime: Long? = null,
        userInitiated: Boolean = false,
    ) {
        ifCurrent {
            coordinator.applyStatusUpdate(messageID, status, roundTripTime, userInitiated)
        }
    }

    fun applyMentionSeen(messageID: Uuid) {
        ifCurrent { coordinator.applyMentionSeen(messageID) }
    }

    fun enqueueReload(updatedMessageIDs: Set<Uuid>) {
        ifCurrent { coordinator.enqueueReload(updatedMessageIDs) }
    }

    fun enqueueReload(messageID: Uuid) {
        ifCurrent { coordinator.enqueueReload(messageID) }
    }

    fun updateRenderState(transform: (ChatRenderState) -> ChatRenderState) {
        ifCurrent { coordinator.updateRenderState(transform) }
    }

    fun beginLoading() {
        ifCurrent { coordinator.beginLoading() }
    }

    fun markLoaded() {
        ifCurrent { coordinator.markLoaded() }
    }

    fun appendRenderItem(item: MessageItem) {
        ifCurrent { coordinator.appendRenderItem(item) }
    }

    fun updateRenderItem(id: Uuid, transform: (MessageItem) -> MessageItem) {
        ifCurrent { coordinator.updateRenderItem(id, transform) }
    }

    fun removeRenderItem(id: Uuid) {
        ifCurrent { coordinator.removeRenderItem(id) }
    }

    fun rebuildItems(
        inputs: List<Pair<MessageDto, MessageBuildInputs>>,
        envInputs: EnvInputs,
        onCancel: (() -> Unit)? = null,
        postApply: (() -> Unit)? = null,
    ) {
        ifCurrent { coordinator.rebuildItems(inputs, envInputs, onCancel, postApply) }
    }

    suspend fun <T> performWindowOperation(operation: suspend () -> T): T =
        coordinator.performWindowOperation(operation)
}

class ChatPrewarmRefresher(
    private val hooks: Hooks,
    private val scope: CoroutineScope,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
) {
    data class Hooks(
        val registry: () -> ChatCoordinatorRegistry?,
        val store: () -> ChatCoordinatorStore?,
        val isConversationActive: suspend (ChatConversationID) -> Boolean,
        val unknownLabel: suspend () -> String,
        val conversation: suspend (ChatConversationID) -> Conversation? = { null },
        val loadContacts: suspend (Uuid) -> List<ContactDto> = { emptyList() },
        val warmPreviews: suspend (Conversation) -> Unit = {},
        val envInputs: suspend () -> EnvInputs = { EnvInputs.DEFAULT },
        val isInForeground: suspend () -> Boolean = { true },
    )

    private val inFlight = mutableMapOf<ChatConversationID, Job>()
    private val inFlightMutex = Mutex()

    internal suspend fun inFlightIds(): Set<ChatConversationID> = inFlightMutex.withLock { inFlight.keys.toSet() }

    suspend fun noteDirectMessage(radioID: Uuid, contactID: Uuid) {
        schedule(ChatConversationID.dm(radioID, contactID))
    }

    suspend fun noteChannelMessage(radioID: Uuid, channelID: Uuid) {
        schedule(ChatConversationID.channel(radioID, channelID))
    }

    private suspend fun schedule(id: ChatConversationID) {
        if (!hooks.isInForeground()) {
            evictClosed(id)
            return
        }
        val scheduled = inFlightMutex.withLock {
            val existing = hooks.registry()?.existingCoordinator(id)
            if (inFlight[id] == null && existing?.renderState?.phase == ChatRenderState.LoadPhase.LOADED) {
                lateinit var job: Job
                job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        if (debounceMs > 0L) delay(debounceMs)
                        refresh(id)
                    } finally {
                        withContext(NonCancellable) {
                            inFlightMutex.withLock {
                                if (inFlight[id] === job) inFlight.remove(id)
                            }
                        }
                    }
                }
                inFlight[id] = job
                job
            } else {
                null
            }
        }
        scheduled?.start()
    }

    suspend fun handleEnterBackground() {
        val pending = inFlightMutex.withLock { inFlight.toMap().also { inFlight.clear() } }
        for ((id, job) in pending) {
            job.cancel()
            if (!hooks.isConversationActive(id)) hooks.registry()?.remove(id)
        }
    }

    private suspend fun evictClosed(id: ChatConversationID) {
        if (hooks.isConversationActive(id)) return
        val registry = hooks.registry() ?: return
        val pending = inFlightMutex.withLock { inFlight.remove(id) }
        val warm = registry.existingCoordinator(id)?.renderState?.phase == ChatRenderState.LoadPhase.LOADED
        if (pending == null && !warm) return
        pending?.cancel()
        registry.remove(id)
    }

    suspend fun cancelPending() {
        val pending = inFlightMutex.withLock {
            inFlight.values.toList().also { inFlight.clear() }
        }
        pending.forEach { it.cancel() }
        pending.joinAll()
    }

    private suspend fun refresh(id: ChatConversationID) {
        if (hooks.isConversationActive(id)) return
        val registry = hooks.registry() ?: return
        val existing = registry.existingCoordinator(id) ?: return
        if (existing.renderState.phase != ChatRenderState.LoadPhase.LOADED) return
        val conversation = hooks.conversation(id) ?: return
        if (!hooks.isInForeground()) {
            evictClosed(id)
            return
        }
        ChatTimelinePrimer(
            ChatTimelinePrimer.Hooks(
                registry = hooks.registry,
                store = hooks.store,
                isConversationActive = hooks.isConversationActive,
                warmPreviews = hooks.warmPreviews,
                loadContacts = hooks.loadContacts,
                envInputs = hooks.envInputs,
                unknownLabel = hooks.unknownLabel,
            ),
        ).prime(conversation)
        if (!hooks.isInForeground()) evictClosed(id)
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS: Long = 250L
    }
}
