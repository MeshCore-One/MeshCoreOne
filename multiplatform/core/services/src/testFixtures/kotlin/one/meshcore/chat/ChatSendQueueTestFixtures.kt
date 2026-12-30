package one.meshcore.chat

import one.meshcore.backup.MessageDto
import one.meshcore.model.MessageDirection
import one.meshcore.model.Uuid
import one.meshcore.testing.chat.ChatFixtures

val TEST_SENDER_RESOLVER = SenderNameResolver { message ->
    val name = message.senderNodeName ?: if (message.isOutgoing) "Me" else "Them"
    NodeNameResolution(displayName = name, matchKind = NodeNameMatchKind.EXACT)
}

fun incomingThreadRows(count: Int): List<MessageDto> = (0 until count).map { index ->
    ChatFixtures.message(
        text = "row-$index",
        timestamp = 1_000L + index,
        createdAt = 1_000.0 + index,
        direction = MessageDirection.INCOMING,
        status = one.meshcore.model.MessageStatus.Received,
        contactID = ChatFixtures.CONTACT,
        admittedSeq = (index + 1).toLong(),
    )
}

class FakeChatThreadStore(var rows: List<MessageDto> = emptyList()) : ChatThreadStore {
    var clearUnreadCalls = 0
        private set

    var clearUnreadFailure: Throwable? = null
    var markFailedSendsSeenCalls = 0
    val deletedIds = mutableListOf<Uuid>()

    var deleteFailureText: String? = null

    var deleteFailure: Throwable? = null

    var fetchFailure: Throwable? = null
    val retriedPendingSends = mutableListOf<PendingSendDto>()

    val fetchLimits = mutableListOf<Int>()
    val fetchOffsets = mutableListOf<Int>()
    val fetchCursors = mutableListOf<MessagePageCursor>()
    var beforePageFetch: suspend () -> Unit = {}
    var beforeWindowFetch: suspend () -> Unit = {}

    var storedUnreadCount: Int? = null
    var storedLastReadWatermark: Long? = null
    var storedHasUnreadReminder: Boolean = false

    override suspend fun fetchUnreadCount(conversation: ChatConversationID): Int? = storedUnreadCount

    override suspend fun fetchReadState(conversation: ChatConversationID): ConversationReadState? =
        storedUnreadCount?.let {
            ConversationReadState(
                unreadCount = it,
                lastReadWatermark = storedLastReadWatermark,
                hasUnreadReminder = storedHasUnreadReminder,
            )
        }

    var extraFetch: (suspend (Uuid) -> MessageDto?)? = null
    var extraHasPendingSend: (suspend (Uuid) -> Boolean)? = null

    override suspend fun fetchMessage(id: Uuid): MessageDto? =
        rows.firstOrNull { it.id == id } ?: extraFetch?.invoke(id)

    override suspend fun hasPendingSend(messageID: Uuid): Boolean = extraHasPendingSend?.invoke(messageID) ?: false

    override suspend fun fetchDirectMessages(contactID: Uuid, limit: Int, offset: Int): List<MessageDto> =
        page(limit, offset)

    override suspend fun fetchDirectMessagesBefore(
        contactID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ): List<MessageDto> = pageBefore(cursor, limit)

    override suspend fun fetchChannelMessages(
        radioID: Uuid,
        channelID: Uuid,
        limit: Int,
        offset: Int,
    ): List<MessageDto> = page(limit, offset)

    override suspend fun fetchChannelMessagesBefore(
        radioID: Uuid,
        channelID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ): List<MessageDto> = pageBefore(cursor, limit)

    override suspend fun fetchMessageWindow(
        conversation: ChatConversationID,
        anchorSortDate: Double?,
        floorLimit: Int,
    ): MessageWindow {
        beforeWindowFetch()
        fetchFailure?.let { throw it }
        val limit = if (anchorSortDate == null) {
            floorLimit
        } else {
            maxOf(floorLimit, rows.count { it.sortDate >= anchorSortDate })
        }
        fetchLimits += limit
        val hasMore = rows.size > limit
        val end = rows.size
        val start = (end - limit).coerceIn(0, rows.size)
        return MessageWindow(messages = rows.subList(start, end), hasMore = hasMore)
    }

    private suspend fun page(limit: Int, offset: Int): List<MessageDto> {
        fetchOffsets += offset
        beforePageFetch()
        fetchFailure?.let { throw it }
        fetchLimits += limit
        val end = (rows.size - offset).coerceIn(0, rows.size)
        val start = (end - limit).coerceIn(0, rows.size)
        return rows.subList(start, end)
    }

    private suspend fun pageBefore(cursor: MessagePageCursor, limit: Int): List<MessageDto> {
        fetchCursors += cursor
        beforePageFetch()
        fetchFailure?.let { throw it }
        fetchLimits += limit
        return rows.filter { it.toPageCursor().isOlderThan(cursor) }.takeLast(limit)
    }

    override suspend fun fetchDirectMessagesBeforePage(
        contactID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ): MessageCursorPage = pageBeforeCursorPage(cursor, limit)

    override suspend fun fetchChannelMessagesBeforePage(
        radioID: Uuid,
        channelID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ): MessageCursorPage = pageBeforeCursorPage(cursor, limit)

    override suspend fun fetchDirectMessagesAfter(
        contactID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ): MessageCursorPage = pageAfterCursorPage(cursor, limit)

    override suspend fun fetchChannelMessagesAfter(
        radioID: Uuid,
        channelID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ): MessageCursorPage = pageAfterCursorPage(cursor, limit)

    override suspend fun fetchCenteredMessageWindow(
        conversation: ChatConversationID,
        targetMessageID: Uuid,
        olderCount: Int,
        newerCount: Int,
    ): CenteredMessageWindow? {
        beforeWindowFetch()
        fetchFailure?.let { throw it }
        val targetIndex = rows.indexOfFirst { it.id == targetMessageID }
        if (targetIndex < 0) return null
        val start = (targetIndex - olderCount).coerceAtLeast(0)
        val end = (targetIndex + newerCount + 1).coerceAtMost(rows.size)
        val slice = rows.subList(start, end)
        return CenteredMessageWindow(
            messages = slice,
            hasMoreOlder = start > 0,
            hasMoreNewer = end < rows.size,
            oldestCursor = slice.firstOrNull()?.toPageCursor(),
            newestCursor = slice.lastOrNull()?.toPageCursor(),
        )
    }

    override suspend fun searchDirectMessages(
        radioID: Uuid,
        contactID: Uuid,
        query: ChatSearchQuery,
        limit: Int,
    ): List<ConversationSearchHit> = searchFakeRows(query, limit)

    override suspend fun searchChannelMessages(
        radioID: Uuid,
        channelID: Uuid,
        query: ChatSearchQuery,
        limit: Int,
    ): List<ConversationSearchHit> = searchFakeRows(query, limit)

    private suspend fun pageBeforeCursorPage(cursor: MessagePageCursor, limit: Int): MessageCursorPage {
        fetchCursors += cursor
        beforePageFetch()
        fetchFailure?.let { throw it }
        fetchLimits += limit
        val older = rows.filter { it.toPageCursor().isOlderThan(cursor) }
        val page = older.takeLast(limit)
        return MessageCursorPage(
            messages = page,
            hasMore = older.size > page.size,
            boundaryCursor = page.firstOrNull()?.toPageCursor(),
        )
    }

    private suspend fun pageAfterCursorPage(cursor: MessagePageCursor, limit: Int): MessageCursorPage {
        fetchCursors += cursor
        beforePageFetch()
        fetchFailure?.let { throw it }
        fetchLimits += limit
        val newer = rows.filter { it.toPageCursor().isNewerThan(cursor) }
        val page = newer.take(limit)
        return MessageCursorPage(
            messages = page,
            hasMore = newer.size > page.size,
            boundaryCursor = page.lastOrNull()?.toPageCursor(),
        )
    }

    private fun searchFakeRows(query: ChatSearchQuery, limit: Int): List<ConversationSearchHit> {
        if (query.isEmpty || limit <= 0) return emptyList()
        return rows.asReversed()
            .filter { row ->
                query.matches(
                    rawText = row.text,
                    senderName = row.senderNodeName,
                    fallbackHexPrefix = row.senderKeyPrefix?.toHexPrefix(),
                )
            }
            .take(limit)
            .map { row ->
                ConversationSearchHit(
                    id = row.id,
                    sortDate = row.sortDate,
                    timestamp = row.timestamp,
                    text = row.text,
                    senderName = row.senderNodeName,
                    authorKeyPrefix = row.senderKeyPrefix,
                    isOutgoing = row.isOutgoing,
                )
            }
    }

    override suspend fun deleteMessage(id: Uuid) {
        deleteFailure?.let { throw it }
        deleteFailureText?.let { error(it) }
        deletedIds += id
        rows = rows.filterNot { it.id == id }
    }

    override suspend fun clearUnread(conversation: ChatConversationID) {
        clearUnreadFailure?.let { throw it }
        clearUnreadCalls += 1
    }

    var markFailedSendsSeenFailure: Throwable? = null

    override suspend fun markFailedSendsSeen(conversation: ChatConversationID) {
        markFailedSendsSeenFailure?.let { throw it }
        markFailedSendsSeenCalls += 1
    }

    val markedMentionIds = mutableListOf<Uuid>()
    var markMentionSeenFailure: Throwable? = null

    override suspend fun markMentionSeen(id: Uuid) {
        markMentionSeenFailure?.let { throw it }
        markedMentionIds += id
        rows = rows.map { if (it.id == id) it.copy(mentionSeen = true) else it }
    }

    override suspend fun markConversationMentionsSeen(conversation: ChatConversationID): List<Uuid> {
        val unseen = rows.filter { it.containsSelfMention && !it.mentionSeen }.map { it.id }
        unseen.forEach { markMentionSeen(it) }
        return unseen
    }
}
