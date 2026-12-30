package one.meshcore.chat

import kotlinx.coroutines.delay
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.MessageDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.channel.displayName
import one.meshcore.chat.linkpreview.LinkPreviewUrlExtractor
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.ChannelRef
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.ContactRef
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore

data class ConversationReadState(
    val unreadCount: Int,
    val lastReadWatermark: Long? = null,
    val hasUnreadReminder: Boolean = false,
) {
    val hasUnread: Boolean
        get() = unreadCount > 0 || hasUnreadReminder
}

interface ChatThreadUnreadStore {
    suspend fun fetchUnreadCount(conversation: ChatConversationID): Int? = null

    suspend fun fetchReadState(conversation: ChatConversationID): ConversationReadState? =
        fetchUnreadCount(conversation)?.let { ConversationReadState(unreadCount = it) }

    suspend fun clearUnread(conversation: ChatConversationID)
}

enum class ChatWriterRole {
    PRIME,
    INTERACTIVE,
}

fun Conversation.matchesChatRoute(route: ChatRoute): Boolean = when (this) {
    is Conversation.Direct ->
        route is ChatRoute.Direct &&
            when (val ref = route.contact) {
                is ContactRef.ById -> ref.id == id
                is ContactRef.ByPublicKey ->
                    contact.publicKey.toUppercaseHex().equals(ref.publicKeyHex, ignoreCase = true)
            }
    is Conversation.Channel ->
        route is ChatRoute.Channel &&
            when (val ref = route.channel) {
                is ChannelRef.ById -> ref.id == id
                is ChannelRef.BySecret -> channel.secret.toUppercaseHex().equals(ref.secretHex, ignoreCase = true)
                is ChannelRef.BySlot -> channel.slotIndex == ref.slotIndex
            }
    is Conversation.Room -> route is ChatRoute.Room && route.sessionId == id.value
}

interface ConversationListWrites {
    suspend fun setContactMuted(contactID: Uuid, isMuted: Boolean)

    suspend fun setChannelNotificationLevel(channelID: Uuid, level: NotificationLevel)

    suspend fun setSessionNotificationLevel(sessionID: Uuid, level: NotificationLevel)

    suspend fun setContactPinned(contactID: Uuid, isPinned: Boolean)

    suspend fun setChannelPinned(channelID: Uuid, isPinned: Boolean)

    suspend fun setSessionPinned(sessionID: Uuid, isPinned: Boolean)

    suspend fun clearDirectConversation(contactID: Uuid)

    suspend fun leaveRoom(session: RemoteNodeSessionDto)

    suspend fun setConversationReadState(conversation: Conversation, isRead: Boolean) {}
}

fun conversationSections(pinned: List<Conversation>, others: List<Conversation>): List<ConversationSection> {
    if (pinned.isEmpty()) return others.map { ConversationSection.Row(it) }
    return buildList {
        add(ConversationSection.Header(ConversationSection.Kind.PINNED))
        pinned.forEach { add(ConversationSection.Row(it)) }
        if (others.isNotEmpty()) {
            add(ConversationSection.Header(ConversationSection.Kind.OTHER))
            others.forEach { add(ConversationSection.Row(it)) }
        }
    }
}

sealed interface ConversationSection {
    data class Header(val kind: Kind) : ConversationSection

    data class Row(val conversation: Conversation) : ConversationSection

    enum class Kind { PINNED, OTHER }
}

data class ConversationSnapshot(
    val pinned: List<Conversation> = emptyList(),
    val others: List<Conversation> = emptyList(),
) {
    val all: List<Conversation> get() = pinned + others

    companion object {
        val EMPTY = ConversationSnapshot()
    }
}

class DMSendBudget(directAttempts: Int = DEFAULT_DIRECT_ATTEMPTS, floodAttempts: Int = DEFAULT_FLOOD_ATTEMPTS) {
    val directAttempts: Int = directAttempts.coerceIn(DIRECT_RANGE)
    val floodAttempts: Int = floodAttempts.coerceIn(FLOOD_RANGE)
    val totalAttempts: Int get() = directAttempts + floodAttempts

    companion object {
        const val DEFAULT_DIRECT_ATTEMPTS = 4
        const val DEFAULT_FLOOD_ATTEMPTS = 4
        val DIRECT_RANGE = 1..4
        val FLOOD_RANGE = 0..4

        val ENABLED_FLOOD_RANGE = 1..4
        val SINGLE_ATTEMPT = DMSendBudget(1, 0)

        fun floodAttempts(enablingFallback: Boolean, stored: Int): Int {
            if (!enablingFallback) return 0
            if (stored <= 0) return DEFAULT_FLOOD_ATTEMPTS
            return stored
        }

        fun menuFloodAttempts(stored: Int): Int = if (stored in ENABLED_FLOOD_RANGE) stored else DEFAULT_FLOOD_ATTEMPTS

        fun clampedMenuFloodAttempts(value: Int): Int = value.coerceIn(ENABLED_FLOOD_RANGE)

        fun clampedDirectAttempts(value: Int): Int = value.coerceIn(DIRECT_RANGE)

        suspend fun current(preferences: PreferencesStore): DMSendBudget {
            val values = preferences.snapshot()
            return DMSendBudget(
                values[PersistenceKeys.DM_DIRECT_ATTEMPTS] as? Int ?: DEFAULT_DIRECT_ATTEMPTS,
                values[PersistenceKeys.DM_FLOOD_ATTEMPTS] as? Int ?: DEFAULT_FLOOD_ATTEMPTS,
            )
        }
    }
}

sealed interface DeliveryContext {
    data object Live : DeliveryContext

    data class InitialSync(val anchorEpochSeconds: Double) : DeliveryContext
}

fun sortDate(context: DeliveryContext, receiveTimeEpochSeconds: Double): Double = when (context) {
    is DeliveryContext.Live -> receiveTimeEpochSeconds
    is DeliveryContext.InitialSync -> context.anchorEpochSeconds
}

// Persisted draft key format ({radioID}|dm|{contactID} or {radioID}|ch|{channelID},
// uppercase Uuid); changing it strands existing drafts.
val ChatConversationID.draftStorageKey: String
    get() = when (val key = conversation) {
        is ChatConversationID.ConversationKey.Dm -> "${radioID.value}|dm|${key.contactID.value}"
        is ChatConversationID.ConversationKey.Channel -> "${radioID.value}|ch|${key.channelID.value}"
    }

enum class ChatFilter {
    ALL,
    UNREAD,
    DIRECT_MESSAGES,
    CHANNELS,
    ROOMS,
    ;

    val includesDirectMessages: Boolean
        get() = this != CHANNELS && this != ROOMS

    val includesChannels: Boolean
        get() = this != DIRECT_MESSAGES && this != ROOMS

    val includesRooms: Boolean
        get() = this != DIRECT_MESSAGES && this != CHANNELS

    fun matchesConversationKind(conversation: Conversation): Boolean = when (this) {
        ALL, UNREAD -> true
        DIRECT_MESSAGES -> conversation is Conversation.Direct
        CHANNELS -> conversation is Conversation.Channel
        ROOMS -> conversation is Conversation.Room
    }

    companion object {
        val searchScopes: List<ChatFilter> = listOf(ALL, DIRECT_MESSAGES, CHANNELS, ROOMS)
    }
}

fun List<Conversation>.filtered(
    filter: ChatFilter,
    searchText: String,
    unnamedChannelName: (Int) -> String,
): List<Conversation> {
    if (searchText.isNotEmpty()) {
        return this.filter { conversation ->
            conversation.searchName(unnamedChannelName).containsIgnoringCaseAndDiacritics(searchText)
        }
    }

    return when (filter) {
        ChatFilter.ALL -> this
        ChatFilter.UNREAD -> this.filter { it.isUnread && !it.isMuted }
        ChatFilter.DIRECT_MESSAGES -> this.filter { it is Conversation.Direct }
        ChatFilter.CHANNELS -> this.filter { it is Conversation.Channel }
        ChatFilter.ROOMS -> this.filter { it is Conversation.Room }
    }
}

private fun Conversation.searchName(unnamedChannelName: (Int) -> String): String = when (this) {
    is Conversation.Channel -> channel.displayName(unnamedChannelName)
    else -> displayName
}

object ChatInitialScrollPolicy {
    sealed interface FirstSnapshotDecision {
        data object Withhold : FirstSnapshotDecision

        data class Present(val target: Uuid?) : FirstSnapshotDecision
    }

    fun firstSnapshotDecision(
        hasConsumed: Boolean,
        unreadCount: Int,
        initialLoadSettled: Boolean,
        dividerMessageID: Uuid?,
        dividerRowOnScreen: Boolean,
    ): FirstSnapshotDecision {
        if (hasConsumed || unreadCount <= 0) return FirstSnapshotDecision.Present(null)
        val divider = dividerMessageID
        if (divider != null) {
            // Present only when the flag-bearing row is on screen: id membership alone can be a prior bake without the
            // flag, and presenting that spends the one-shot before a later rebake grows a row under the input bar.
            return if (dividerRowOnScreen) {
                FirstSnapshotDecision.Present(divider)
            } else {
                FirstSnapshotDecision.Withhold
            }
        }
        return if (initialLoadSettled) {
            FirstSnapshotDecision.Present(null)
        } else {
            FirstSnapshotDecision.Withhold
        }
    }
}

enum class ChatPopulateMode {
    REPLACE,

    REFRESH_WINDOW,
}

class ChatPreviewPrewarmer(
    private val store: () -> ChatThreadStore?,
    private val radioId: () -> Uuid?,
    private val prefetcher: () -> InlineImagePrefetcher?,
    private val previewsEnabled: () -> Boolean,
    private val shouldAutoResolve: (isChannelMessage: Boolean) -> Boolean,
) {
    suspend fun prewarm(conversation: Conversation) {
        if (conversation is Conversation.Room) return
        if (!previewsEnabled()) return
        val prefetcher = prefetcher() ?: return
        val store = store() ?: return
        val radioID = radioId() ?: return
        val isChannel = conversation is Conversation.Channel
        val conversationId = when (conversation) {
            is Conversation.Direct -> ChatConversationID.dm(radioID, conversation.contact.id)
            is Conversation.Channel -> ChatConversationID.channel(radioID, conversation.channel.id)
            is Conversation.Room -> return
        }
        val messages = store.fetchMessageWindow(conversationId, null, PREVIEW_WARM_TAIL).messages
        val allowImageProbes = shouldAutoResolve(isChannel)
        for (message in messages) {
            if (LinkPreviewUrlExtractor.extractAll(message.text).isEmpty()) continue
            prefetcher.prefetch(
                text = message.text,
                isChannelMessage = isChannel,
                allowImageProbes = allowImageProbes,
            )
        }
    }

    suspend fun prewarmTop(conversations: List<Conversation>) {
        if (!previewsEnabled()) return
        for (conversation in conversations.take(DEFAULT_CAPACITY)) {
            prewarm(conversation)
            delay(STAGGER_MS)
        }
    }

    companion object {
        const val PREVIEW_WARM_TAIL: Int = 10

        const val DEFAULT_CAPACITY: Int = 16

        const val STAGGER_MS: Long = 30
    }
}

data class ChatRenderState(
    val items: List<MessageItem>,
    val itemIndexByID: Map<Uuid, Int>,
    val hasMoreMessages: Boolean,
    val isLoadingOlder: Boolean,
    val totalFetchedCount: Int,
    val phase: LoadPhase = LoadPhase.UNINITIALIZED,
    val hasNewerMessages: Boolean = false,
    val isLoadingNewer: Boolean = false,
    val oldestCursor: MessagePageCursor? = null,
    val newestCursor: MessagePageCursor? = null,
) {
    enum class LoadPhase {
        UNINITIALIZED,
        LOADING,
        LOADED,
    }

    fun updatingItem(id: Uuid, transform: (MessageItem) -> MessageItem): ChatRenderState {
        val index = itemIndexByID[id] ?: return this
        val updated = transform(items[index])
        if (updated == items[index]) return this
        val newItems = items.toMutableList().also { it[index] = updated }
        return copy(items = newItems)
    }

    fun removingItem(id: Uuid): ChatRenderState {
        if (!itemIndexByID.containsKey(id)) return this
        val newItems = items.filterNot { it.id == id }
        return copy(items = newItems, itemIndexByID = newItems.indexByID())
    }

    fun appendingItem(item: MessageItem): ChatRenderState {
        val newItems = items + item
        val newIndex = itemIndexByID + (item.id to newItems.size - 1)
        return copy(items = newItems, itemIndexByID = newIndex)
    }

    companion object {
        val EMPTY = ChatRenderState(
            items = emptyList(),
            itemIndexByID = emptyMap(),
            hasMoreMessages = true,
            isLoadingOlder = false,
            totalFetchedCount = 0,
            phase = LoadPhase.UNINITIALIZED,
        )
    }
}

enum class ChatScrollDeliveryMode {
    EDGE_FALLBACK,
    CENTERED_WINDOW,
}

data class ChatScrollRequest(
    val requestID: Uuid,
    val conversationID: String,
    val messageID: Uuid,
    val deliveryMode: ChatScrollDeliveryMode = ChatScrollDeliveryMode.EDGE_FALLBACK,
    val highlightTokens: List<String> = emptyList(),
)

interface MessageStore {
    suspend fun fetchMessage(id: Uuid): MessageDto?

    suspend fun fetchDeviceNodeName(radioID: Uuid): String? = null

    suspend fun fetchDevice(radioID: Uuid): DeviceDto? = null
}
