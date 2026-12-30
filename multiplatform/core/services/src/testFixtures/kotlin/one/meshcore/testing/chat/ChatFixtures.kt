package one.meshcore.testing.chat

import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.model.ChannelKind
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.NotificationLevel
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.TextType
import one.meshcore.model.Uuid
import one.meshcore.testing.sequentialTestUuid
import one.meshcore.testing.testChannelDto
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testRoomSessionDto

fun putU32be(bytes: ByteArray, offset: Int, value: Int) {
    bytes[offset] = ((value ushr 24) and 0xFF).toByte()
    bytes[offset + 1] = ((value ushr 16) and 0xFF).toByte()
    bytes[offset + 2] = ((value ushr 8) and 0xFF).toByte()
    bytes[offset + 3] = (value and 0xFF).toByte()
}

object ChatFixtures {
    val RADIO: Uuid = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
    val CONTACT: Uuid = Uuid.normalized("BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB")
    val CHANNEL: Uuid = Uuid.normalized("CCCCCCCC-CCCC-CCCC-CCCC-CCCCCCCCCCCC")

    const val BASE_EPOCH_SECONDS: Double = 1_700_000_000.0

    private var idCounter = 0

    fun freshUuid(): Uuid {
        idCounter += 1
        return sequentialTestUuid(idCounter)
    }

    @Suppress("LongParameterList")
    fun message(
        id: Uuid = freshUuid(),
        text: String = "hello",
        timestamp: Long = BASE_EPOCH_SECONDS.toLong(),
        createdAt: Double = BASE_EPOCH_SECONDS,
        sortDate: Double? = null,
        direction: MessageDirection = MessageDirection.OUTGOING,
        status: MessageStatus = MessageStatus.DM_SENT,
        contactID: Uuid? = CONTACT,
        channelID: Uuid? = null,
        senderNodeName: String? = null,
        senderTimestamp: Long? = null,
        timestampCorrected: Boolean = false,
        admittedSeq: Long = 0L,
    ): MessageDto = MessageDto(
        id = id,
        radioID = RADIO,
        text = text,
        timestamp = timestamp,
        createdAt = createdAt,
        direction = direction,
        status = status,
        textType = TextType.PLAIN,
        pathLength = 0,
        admittedSeq = admittedSeq,
        heardRepeats = 0,
        sendCount = 1,
        retryAttempt = 0,
        maxRetryAttempts = 0,
        linkPreviewFetched = false,
        containsSelfMention = false,
        mentionSeen = false,
        timestampCorrected = timestampCorrected,
        contactID = contactID,
        channelID = channelID,
        sortDateRaw = sortDate,
        senderNodeName = senderNodeName,
        senderTimestamp = senderTimestamp,
    )

    @Suppress("LongParameterList")
    fun dmMessage(
        timestamp: Long,
        createdAt: Double = BASE_EPOCH_SECONDS,
        sortDate: Double? = null,
        direction: MessageDirection = MessageDirection.INCOMING,
        id: Uuid = freshUuid(),
        admittedSeq: Long = 0L,
    ): MessageDto = message(
        id = id,
        text = "msg-$timestamp",
        timestamp = timestamp,
        createdAt = createdAt,
        sortDate = sortDate,
        direction = direction,
        status = if (direction == MessageDirection.INCOMING) MessageStatus.Received else MessageStatus.DM_DELIVERED,
        contactID = CONTACT,
        channelID = null,
        admittedSeq = admittedSeq,
    )

    @Suppress("LongParameterList")
    fun channelMessage(
        timestamp: Long,
        createdAt: Double = BASE_EPOCH_SECONDS,
        senderName: String? = null,
        direction: MessageDirection = MessageDirection.INCOMING,
        id: Uuid = freshUuid(),
        channelID: Uuid = CHANNEL,
        admittedSeq: Long = 0L,
    ): MessageDto = message(
        id = id,
        text = "msg-$timestamp",
        timestamp = timestamp,
        createdAt = createdAt,
        direction = direction,
        status = if (direction == MessageDirection.INCOMING) MessageStatus.Received else MessageStatus.CHANNEL_SENT,
        contactID = null,
        channelID = channelID,
        senderNodeName = senderName,
        admittedSeq = admittedSeq,
    )

    @Suppress("LongParameterList")
    fun contact(
        name: String,
        isBlocked: Boolean = false,
        isMuted: Boolean = false,
        isFavorite: Boolean = false,
        isPinned: Boolean = false,
        unreadCount: Int = 0,
        unreadMentionCount: Int = 0,
        lastMessageDate: Double? = null,
        nickname: String? = null,
        id: Uuid = freshUuid(),
    ): ContactDto = testContactDto(
        id = id,
        radioID = RADIO,
        name = name,
        isBlocked = isBlocked,
        isMuted = isMuted,
        isFavorite = isFavorite,
        isPinned = isPinned,
        unreadCount = unreadCount,
        unreadMentionCount = unreadMentionCount,
        nickname = nickname,
        lastMessageDate = lastMessageDate,
    )

    fun directContact(): ContactDto = contact(name = "Alice", id = CONTACT)

    @Suppress("LongParameterList")
    fun channel(
        name: String,
        unreadCount: Int = 0,
        unreadMentionCount: Int = 0,
        notificationLevel: NotificationLevel = NotificationLevel.ALL,
        isPinned: Boolean = false,
        lastMessageDate: Double? = null,
        slotIndex: Int? = 0,
        kind: ChannelKind = ChannelKind.PRIVATE,
        id: Uuid = freshUuid(),
    ): ChannelDto = testChannelDto(
        id = id,
        radioID = RADIO,
        name = name,
        secret = ByteArray(0),
        unreadCount = unreadCount,
        unreadMentionCount = unreadMentionCount,
        notificationLevel = notificationLevel,
        isPinned = isPinned,
        lastMessageDate = lastMessageDate,
        slotIndex = slotIndex,
        kind = kind,
    )

    @Suppress("LongParameterList")
    fun room(
        name: String,
        unreadCount: Int = 0,
        notificationLevel: NotificationLevel = NotificationLevel.ALL,
        isPinned: Boolean = false,
        lastMessageDate: Double? = null,
        id: Uuid = freshUuid(),
        role: RemoteNodeRole = RemoteNodeRole.ROOM_SERVER,
    ): RemoteNodeSessionDto = testRoomSessionDto(
        id = id,
        radioID = RADIO,
        name = name,
        role = role,
        unreadCount = unreadCount,
        notificationLevel = notificationLevel,
        isPinned = isPinned,
        lastMessageDate = lastMessageDate,
    )
}
