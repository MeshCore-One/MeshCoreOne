package one.meshcore.chat

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import one.meshcore.model.ContactType
import one.meshcore.model.MessageDirection
import one.meshcore.model.Uuid
import one.meshcore.settings.PersistentLogger
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

enum class BaseColorSlot {
    OUTGOING,
    INCOMING,
}

data class MessagePageCursor(val sortDate: Double, val timestamp: Long, val createdAt: Double, val id: Uuid) :
    Comparable<MessagePageCursor> {
    fun isOlderThan(other: MessagePageCursor): Boolean = compareTo(other) < 0

    fun isNewerThan(other: MessagePageCursor): Boolean = compareTo(other) > 0

    override fun compareTo(other: MessagePageCursor): Int {
        sortDate.compareTo(other.sortDate).takeIf { it != 0 }?.let { return it }
        timestamp.compareTo(other.timestamp).takeIf { it != 0 }?.let { return it }
        createdAt.compareTo(other.createdAt).takeIf { it != 0 }?.let { return it }
        return id.value.lowercase().compareTo(other.id.value.lowercase())
    }
}

data class MessageCursorPage(
    val messages: List<MessageDto>,
    val hasMore: Boolean,
    val boundaryCursor: MessagePageCursor?,
)

data class CenteredMessageWindow(
    val messages: List<MessageDto>,
    val hasMoreOlder: Boolean,
    val hasMoreNewer: Boolean,
    val oldestCursor: MessagePageCursor?,
    val newestCursor: MessagePageCursor?,
)

fun MessageDto.toPageCursor(): MessagePageCursor = MessagePageCursor(
    sortDate = sortDate,
    timestamp = timestamp,
    createdAt = createdAt,
    id = id,
)

interface ChatCoordinatorStore {
    suspend fun fetchMessage(id: Uuid): MessageDto?

    suspend fun fetchMessages(ids: List<Uuid>): Map<Uuid, MessageDto> = buildMap {
        for (id in ids) {
            fetchMessage(id)?.let { put(id, it) }
        }
    }

    suspend fun fetchDirectMessages(contactID: Uuid, limit: Int, offset: Int): List<MessageDto>

    suspend fun fetchDirectMessagesBefore(contactID: Uuid, cursor: MessagePageCursor, limit: Int): List<MessageDto> =
        emptyList()

    suspend fun fetchDirectMessagesBeforePage(
        contactID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ): MessageCursorPage {
        val rows = fetchDirectMessagesBefore(contactID, cursor, limit)
        return MessageCursorPage(
            messages = rows,
            hasMore = rows.size == limit,
            boundaryCursor = rows.firstOrNull()?.toPageCursor(),
        )
    }

    suspend fun fetchDirectMessagesAfter(contactID: Uuid, cursor: MessagePageCursor, limit: Int): MessageCursorPage =
        MessageCursorPage(
            messages = emptyList(),
            hasMore = false,
            boundaryCursor = null,
        )

    suspend fun fetchChannelMessages(radioID: Uuid, channelID: Uuid, limit: Int, offset: Int): List<MessageDto>

    suspend fun fetchChannelMessagesBefore(
        radioID: Uuid,
        channelID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ): List<MessageDto> = emptyList()

    suspend fun fetchChannelMessagesBeforePage(
        radioID: Uuid,
        channelID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ): MessageCursorPage {
        val rows = fetchChannelMessagesBefore(radioID, channelID, cursor, limit)
        return MessageCursorPage(
            messages = rows,
            hasMore = rows.size == limit,
            boundaryCursor = rows.firstOrNull()?.toPageCursor(),
        )
    }

    suspend fun fetchChannelMessagesAfter(
        radioID: Uuid,
        channelID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ): MessageCursorPage = MessageCursorPage(
        messages = emptyList(),
        hasMore = false,
        boundaryCursor = null,
    )

    suspend fun fetchCenteredMessageWindow(
        conversation: ChatConversationID,
        targetMessageID: Uuid,
        olderCount: Int,
        newerCount: Int,
    ): CenteredMessageWindow? = null

    suspend fun fetchMessageWindow(
        conversation: ChatConversationID,
        anchorSortDate: Double?,
        floorLimit: Int,
    ): MessageWindow {
        val messages = when (val key = conversation.conversation) {
            is ChatConversationID.ConversationKey.Dm ->
                fetchDirectMessages(key.contactID, floorLimit, 0)
            is ChatConversationID.ConversationKey.Channel ->
                fetchChannelMessages(conversation.radioID, key.channelID, floorLimit, 0)
        }
        return MessageWindow(messages = messages, hasMore = messages.size == floorLimit)
    }
}

data class ChatErrorMessages(
    val notConnected: String,
    val sendFailed: String,
    val invalidRecipient: String,
    val messageTooLong: String,
    val loadConversationsFailed: String,
    val pinSaveFailed: String,
    val readStateSaveFailed: String,
    val loadOlderMessagesFailed: String,
    val notConnectedToDelete: String,
    val servicesUnavailable: String,
    val sendQueuePersistFailed: String,
    val unableToSend: String,
    val loadMessagesFailed: String,
    val deleteConversationFailed: String,
    val deleteMessageFailed: String,
    val deleteTimedOut: String,
    val sessionError: (Throwable) -> String?,
    val channelDataUnsupported: String = "",
    val channelNotSlotted: String = "",
) {
    fun userFacing(error: Throwable, otherwise: String): String = when (error) {
        is MessageServiceException.NotConnected -> notConnected
        is MessageServiceException.SendFailed -> sendFailed
        is MessageServiceException.InvalidRecipient -> invalidRecipient
        is MessageServiceException.MessageTooLong -> messageTooLong
        is MessageServiceException.ChannelDataUnsupported -> channelDataUnsupported.ifEmpty { otherwise }
        is MessageServiceException.ChannelNotSlotted -> channelNotSlotted.ifEmpty { otherwise }
        is MessageServiceException.SessionError -> sessionError(error.cause ?: error) ?: otherwise
        else -> otherwise
    }

    companion object {
        fun developerEnglish(): ChatErrorMessages = ChatErrorMessages(
            notConnected = "Not connected to device.",
            sendFailed = "Send failed.",
            invalidRecipient = "Cannot send messages to this recipient.",
            messageTooLong = "Message exceeds the maximum allowed length.",
            loadConversationsFailed = "Couldn't load conversations.",
            pinSaveFailed = "Couldn't save pin.",
            readStateSaveFailed = "Couldn't save the read state. Try again.",
            loadOlderMessagesFailed = "Failed to load older messages",
            notConnectedToDelete = "Connect to your radio to delete this conversation.",
            servicesUnavailable = "Services not available",
            sendQueuePersistFailed = "Couldn't queue your message. Try again.",
            unableToSend = "Please ensure your device is connected and try again.",
            loadMessagesFailed = "Failed to load messages",
            deleteConversationFailed = "Failed to delete conversation.",
            deleteMessageFailed = "Failed to delete message.",
            deleteTimedOut = "The radio did not respond. Please try again.",
            sessionError = { null },
            channelDataUnsupported = "This image needs radio firmware 1.15 or later.",
            channelNotSlotted = "This channel is not assigned to a radio slot.",
        )
    }
}

object NewChatContactFilter {
    fun eligibleContacts(contacts: List<ContactDto>, searchText: String): List<ContactDto> {
        val eligible = contacts.filter {
            !it.isBlocked && it.contactType == ContactType.CHAT
        }
        if (searchText.isEmpty()) return eligible
        return eligible.filter { it.displayName.containsIgnoringCaseAndDiacritics(searchText) }
    }
}

fun computeNewMessagesDivider(
    messages: List<MessageDto>,
    lastReadWatermark: Long? = null,
    unreadCount: Int,
    hasUnreadReminder: Boolean = false,
    isDM: Boolean,
    isHiddenReaction: (MessageDto, Boolean) -> Boolean = { _, _ -> false },
): Uuid? {
    val hasUnreadBacklog = unreadCount > ChatThreadConstants.NEW_MESSAGES_DIVIDER_THRESHOLD
    if (!hasUnreadBacklog && !hasUnreadReminder) return null
    val visible = messages.filterNot { isHiddenReaction(it, isDM) }
    if (visible.isEmpty()) return null
    if (lastReadWatermark == null) {
        return visible.firstOrNull { it.direction == MessageDirection.INCOMING }?.id ?: visible.first().id
    }
    val firstAfterWatermark = visible.firstOrNull {
        it.direction == MessageDirection.INCOMING && it.admittedSeq > lastReadWatermark
    } ?: visible.firstOrNull { it.admittedSeq > lastReadWatermark }
    if (firstAfterWatermark != null) return firstAfterWatermark.id
    return if (hasUnreadReminder) visible.last().id else null
}

fun isHiddenOutgoingReaction(message: MessageDto, isReaction: (MessageDto) -> Boolean): Boolean {
    if (!message.isOutgoing) return false
    if (message.status.hasFailed) return false
    return isReaction(message)
}

@Suppress("TooGenericExceptionCaught")
suspend fun runChatThreadStatusWrite(scope: CoroutineScope, block: suspend () -> Unit) {
    try {
        withContext(NonCancellable) { block() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        PersistentLogger(scope, category = "ChatThreadViewModel")
            .warning("Chat status write failed: ${error::class.simpleName}")
    }
}

class ScrollRenderWaiter(val messageID: Uuid, val token: Uuid, val resume: () -> Unit)

suspend fun ChatCoordinator.waitForHonorableScrollRender(messageID: Uuid) {
    val alreadySatisfied = synchronized(stateLock) {
        renderState.itemIndexByID[messageID] != null || !renderState.hasMoreMessages
    }
    if (alreadySatisfied) return
    suspendCancellableCoroutine { continuation ->
        val token = Uuid.random()
        val once = OnceResume(continuation)
        var replaced: ScrollRenderWaiter? = null
        var resumeImmediately = false
        synchronized(stateLock) {
            if (renderState.itemIndexByID[messageID] != null || !renderState.hasMoreMessages) {
                resumeImmediately = true
            } else {
                replaced = scrollRenderWaiter
                scrollRenderWaiter = ScrollRenderWaiter(messageID, token, once::resume)
            }
        }
        replaced?.let(::scheduleScrollRenderResume)
        if (resumeImmediately) {
            once.resume()
            return@suspendCancellableCoroutine
        }
        continuation.invokeOnCancellation { finishScrollRenderWait(token) }
    }
}

internal fun ChatCoordinator.takeHonorableScrollRenderWaiterLocked(
    previous: ChatRenderState,
    updated: ChatRenderState,
): ScrollRenderWaiter? {
    val waiter = scrollRenderWaiter ?: return null
    val countGrew = updated.totalFetchedCount > previous.totalFetchedCount
    val historyEnded = previous.hasMoreMessages && !updated.hasMoreMessages
    val targetIndexed = previous.itemIndexByID[waiter.messageID] == null &&
        updated.itemIndexByID[waiter.messageID] != null
    if (!countGrew && !historyEnded && !targetIndexed) return null
    scrollRenderWaiter = null
    return waiter
}

private fun ChatCoordinator.finishScrollRenderWait(token: Uuid) {
    synchronized(stateLock) {
        val waiter = scrollRenderWaiter ?: return
        if (waiter.token != token) return
        scrollRenderWaiter = null
    }
}

internal fun ChatCoordinator.scheduleScrollRenderResume(waiter: ScrollRenderWaiter) {
    scope.launch {
        yield()
        waiter.resume()
    }
}

private class OnceResume(private val continuation: CancellableContinuation<Unit>) {
    private val pending = AtomicBoolean(true)

    fun resume() {
        if (!pending.compareAndSet(true, false)) return
        if (continuation.isActive) continuation.resume(Unit)
    }
}
