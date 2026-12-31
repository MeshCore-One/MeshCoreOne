package one.meshcore.chat

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.MessageDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.channel.ChannelService
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rustffi.RadioId
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.sequentialTestUuid
import uniffi.mc1_codecs.PreparedChannelMessage

fun buildInputs(id: Uuid): MessageBuildInputs = MessageBuildInputs(
    messageID = id,
    baseColor = BaseColorSlot.INCOMING,
    senderResolution = NodeNameResolution(displayName = "Sender", matchKind = NodeNameMatchKind.EXACT),
    showTimestamp = false,
    showDirectionGap = false,
    showSenderName = false,
    showNewMessagesDivider = false,
)

data class ConversationListTestHooks(
    val isReady: Boolean = true,
    val isReaction: (MessageDto) -> Boolean = { false },
    val channelService: () -> ChannelService? = { null },
    val clearChannelNotifications: suspend (Uuid, Uuid) -> Unit = { _, _ -> },
    val updateBadge: suspend () -> Unit = {},
    val clearDeliveredNotifications: suspend (Conversation) -> Unit = {},
)

class FakeConversationListStore : ConversationListStore {
    var contacts: List<ContactDto> = emptyList()
    var contactIDs: Set<Uuid> = emptySet()
    var fetchContactIDsFailure: Throwable? = null
    var beforeContactIDsFetch: suspend () -> Unit = {}
    var channels: List<ChannelDto> = emptyList()
    var rooms: List<RoomMembershipDto> = emptyList()
    var contactPreviews: Map<Uuid, List<MessageDto>> = emptyMap()
    var channelPreviews: Map<Uuid, List<MessageDto>> = emptyMap()
    var failedSendKeys: FailedSendConversationKeys = FailedSendConversationKeys()

    val failingIds: MutableSet<Uuid> = mutableSetOf()

    var clearDirectFailure: Throwable? = null

    var writeFailure: Throwable? = null
    var beforePinWrite: suspend () -> Unit = {}

    var fetchContactsFailure: Throwable? = null

    var fetchChannelsFailure: Throwable? = null

    var fetchRoomsFailure: Throwable? = null

    var fetchFailedSendFailure: Throwable? = null

    var fetchContactPreviewFailure: Throwable? = null

    var fetchChannelPreviewFailure: Throwable? = null

    val notificationLevelWrites: MutableList<Pair<Uuid, NotificationLevel?>> = mutableListOf()
    val pinnedWrites: MutableList<Pair<Uuid, Boolean>> = mutableListOf()
    val readStateWrites: MutableList<Pair<Uuid, Boolean>> = mutableListOf()
    val clearedDirects: MutableList<Uuid> = mutableListOf()
    val leftRooms: MutableList<Uuid> = mutableListOf()

    override suspend fun fetchConversationContacts(radioID: Uuid): List<ContactDto> {
        fetchContactsFailure?.let { throw it }
        return contacts
    }

    override suspend fun fetchContactIDs(radioID: Uuid): Set<Uuid> {
        beforeContactIDsFetch()
        fetchContactIDsFailure?.let { throw it }
        return contactIDs
    }

    override suspend fun fetchChannels(radioID: Uuid): List<ChannelDto> {
        fetchChannelsFailure?.let { throw it }
        return channels
    }

    override suspend fun fetchRoomMemberships(radioID: Uuid): List<RoomMembershipDto> {
        fetchRoomsFailure?.let { throw it }
        return rooms
    }

    override suspend fun fetchFailedSendConversationKeys(radioID: Uuid): FailedSendConversationKeys {
        fetchFailedSendFailure?.let { throw it }
        return failedSendKeys
    }

    override suspend fun fetchLastContactMessages(
        radioID: Uuid,
        contactIDs: List<Uuid>,
        limit: Int,
    ): Map<Uuid, List<MessageDto>> {
        fetchContactPreviewFailure?.let { throw it }
        return contactPreviews.filterKeys { it in contactIDs }
    }

    override suspend fun fetchLastChannelMessages(
        channels: List<ChannelPreviewKey>,
        limit: Int,
    ): Map<Uuid, List<MessageDto>> {
        fetchChannelPreviewFailure?.let { throw it }
        return channelPreviews.filterKeys { id -> channels.any { it.id == id } }
    }

    override suspend fun setContactMuted(contactID: Uuid, isMuted: Boolean) {
        failIfArmed(contactID)
        notificationLevelWrites += contactID to if (isMuted) NotificationLevel.MUTED else NotificationLevel.ALL
    }

    override suspend fun setChannelNotificationLevel(channelID: Uuid, level: NotificationLevel) {
        failIfArmed(channelID)
        notificationLevelWrites += channelID to level
    }

    override suspend fun setSessionNotificationLevel(sessionID: Uuid, level: NotificationLevel) {
        failIfArmed(sessionID)
        notificationLevelWrites += sessionID to level
    }

    override suspend fun setContactPinned(contactID: Uuid, isPinned: Boolean) {
        beforePinWrite()
        failIfArmed(contactID)
        pinnedWrites += contactID to isPinned
        contacts = contacts.map { row -> if (row.id == contactID) row.copy(isPinned = isPinned) else row }
    }

    override suspend fun setChannelPinned(channelID: Uuid, isPinned: Boolean) {
        beforePinWrite()
        failIfArmed(channelID)
        pinnedWrites += channelID to isPinned
        channels = channels.map { row -> if (row.id == channelID) row.copy(isPinned = isPinned) else row }
    }

    override suspend fun setSessionPinned(sessionID: Uuid, isPinned: Boolean) {
        beforePinWrite()
        failIfArmed(sessionID)
        pinnedWrites += sessionID to isPinned
        rooms = rooms.map { row -> if (row.id == sessionID) row.copy(isPinned = isPinned) else row }
    }

    override suspend fun clearDirectConversation(contactID: Uuid) {
        clearDirectFailure?.let { throw it }
        failIfArmed(contactID)
        clearedDirects += contactID
        contacts = contacts.filterNot { it.id == contactID }
    }

    override suspend fun leaveRoom(room: RoomMembershipDto) {
        failIfArmed(room.id)
        leftRooms += room.id
        rooms = rooms.filterNot { it.id == room.id }
    }

    override suspend fun setConversationReadState(conversation: Conversation, isRead: Boolean) {
        failIfArmed(conversation.id)
        when (conversation) {
            is Conversation.Direct -> contacts = contacts.withReadState(conversation.id, ContactDto::id) { row ->
                val next = ReadStateCounts(row.unreadCount, row.unreadMentionCount).after(isRead)
                row.copy(unreadCount = next.unreadCount, unreadMentionCount = next.unreadMentionCount)
            }
            is Conversation.Channel -> channels = channels.withReadState(conversation.id, ChannelDto::id) { row ->
                val next = ReadStateCounts(row.unreadCount, row.unreadMentionCount).after(isRead)
                row.copy(unreadCount = next.unreadCount, unreadMentionCount = next.unreadMentionCount)
            }
            is Conversation.Room -> rooms = rooms.withReadState(conversation.id, RoomMembershipDto::id) { row ->
                val next = ReadStateCounts(row.unreadCount, unreadMentionCount = 0).after(isRead)
                row.copy(unreadCount = next.unreadCount)
            }
        }
        readStateWrites += conversation.id to isRead
    }

    private fun failIfArmed(id: Uuid) {
        writeFailure?.let { throw it }
        if (id in failingIds) error("armed failure for $id")
    }
}

private inline fun <T> List<T>.withReadState(id: Uuid, idOf: (T) -> Uuid, transform: (T) -> T): List<T> {
    var found = false
    val next = map { row ->
        if (idOf(row) != id) {
            row
        } else {
            found = true
            transform(row)
        }
    }
    if (!found) error("Read-state target missing")
    return next
}

sealed interface RecordedRustSend {
    data class Dm(
        val messageId: Uuid,
        val contactId: Uuid,
        val text: String,
        val isResend: Boolean,
        val isSingleAttempt: Boolean,
    ) : RecordedRustSend

    data class Channel(
        val messageId: Uuid,
        val channelId: Uuid,
        val text: String,
        val isResend: Boolean,
        val forceGroupText: Boolean = false,
    ) : RecordedRustSend

    data class Reaction(val messageId: Uuid?, val targetMessageId: Uuid, val emoji: String, val senderName: String) :
        RecordedRustSend

    data class RetryReaction(val reactionId: Uuid) : RecordedRustSend

    data class DeleteReaction(val reactionId: Uuid) : RecordedRustSend

    data object Other : RecordedRustSend
}

class RecordingRustEngineStepper(
    var beforeSend: (suspend () -> Unit)? = null,
    var sendError: (() -> Throwable?)? = null,
    var prepareChannelMessage: (suspend (RadioId, String, Boolean, String?) -> PreparedChannelMessage)? = null,
) {
    val sends = mutableListOf<RecordedRustSend>()

    internal suspend fun dispatch(action: uniffi.mc1_ffi.FfiSessionAction) {
        beforeSend?.invoke()
        sendError?.invoke()?.let { throw it }
        sends += when (action) {
            is uniffi.mc1_ffi.FfiSessionAction.StageDirectMessageRetry -> RecordedRustSend.Dm(
                messageId = action.messageId.toMc1Uuid(),
                contactId = action.contactId.toMc1Uuid(),
                text = action.refreshedText.orEmpty(),
                isResend = action.isResend,
                isSingleAttempt = action.isSingleAttempt,
            )
            is uniffi.mc1_ffi.FfiSessionAction.EnqueueReaction -> RecordedRustSend.Reaction(
                messageId = action.reactionId?.toMc1Uuid(),
                targetMessageId = action.targetMessageId.toMc1Uuid(),
                emoji = action.emoji,
                senderName = action.senderName,
            )
            is uniffi.mc1_ffi.FfiSessionAction.RetryReaction -> RecordedRustSend.RetryReaction(
                reactionId = action.reactionId.toMc1Uuid(),
            )
            is uniffi.mc1_ffi.FfiSessionAction.DeleteReaction -> RecordedRustSend.DeleteReaction(
                reactionId = action.reactionId.toMc1Uuid(),
            )
            else -> RecordedRustSend.Other
        }
    }

    internal suspend fun sendDirectMessage(
        radioID: Uuid,
        now: () -> Double,
        messageId: Uuid,
        contactId: Uuid,
        text: String,
        textType: one.meshcore.model.TextType,
        replyToId: Uuid?,
        isResend: Boolean,
        isSingleAttempt: Boolean,
    ): MessageDto {
        beforeSend?.invoke()
        sendError?.invoke()?.let { throw it }
        sends += RecordedRustSend.Dm(
            messageId = messageId,
            contactId = contactId,
            text = text,
            isResend = isResend,
            isSingleAttempt = isSingleAttempt,
        )
        return MessageDto(
            id = messageId,
            radioID = radioID,
            text = text,
            timestamp = now().toLong(),
            createdAt = now(),
            direction = one.meshcore.model.MessageDirection.OUTGOING,
            status = one.meshcore.model.MessageStatus.pendingFor(isChannelMessage = false),
            textType = textType,
            pathLength = 0,
            heardRepeats = 0,
            sendCount = 1,
            retryAttempt = 0,
            maxRetryAttempts = 0,
            linkPreviewFetched = false,
            containsSelfMention = false,
            mentionSeen = false,
            timestampCorrected = false,
            contactID = contactId,
            replyToID = replyToId,
        )
    }

    internal suspend fun sendChannelMessage(
        radioID: Uuid,
        now: () -> Double,
        messageId: Uuid,
        channelId: Uuid,
        text: String,
        textType: one.meshcore.model.TextType,
        isResend: Boolean,
        forceGroupText: Boolean,
    ): MessageDto {
        beforeSend?.invoke()
        sendError?.invoke()?.let { throw it }
        sends += RecordedRustSend.Channel(
            messageId = messageId,
            channelId = channelId,
            text = text,
            isResend = isResend,
            forceGroupText = forceGroupText,
        )
        return MessageDto(
            id = messageId,
            radioID = radioID,
            text = text,
            timestamp = now().toLong(),
            createdAt = now(),
            direction = one.meshcore.model.MessageDirection.OUTGOING,
            status = one.meshcore.model.MessageStatus.pendingFor(isChannelMessage = true),
            textType = textType,
            pathLength = 0,
            heardRepeats = 0,
            sendCount = 1,
            retryAttempt = 0,
            maxRetryAttempts = 0,
            linkPreviewFetched = false,
            containsSelfMention = false,
            mentionSeen = false,
            timestampCorrected = false,
            channelID = channelId,
        )
    }

    internal suspend fun sendChannelDatagram(
        radioID: Uuid,
        now: () -> Double,
        messageId: Uuid,
        channelId: Uuid,
        payloadKind: uniffi.mc1_store.MessagePayloadKind,
        mediaBlob: ByteArray,
        isResend: Boolean,
    ): MessageDto {
        beforeSend?.invoke()
        sendError?.invoke()?.let { throw it }
        sends += RecordedRustSend.Other
        return MessageDto(
            id = messageId,
            radioID = radioID,
            text = "",
            timestamp = now().toLong(),
            createdAt = now(),
            direction = one.meshcore.model.MessageDirection.OUTGOING,
            status = one.meshcore.model.MessageStatus.pendingFor(isChannelMessage = true),
            textType = one.meshcore.model.TextType.PLAIN,
            pathLength = 0,
            heardRepeats = 0,
            sendCount = 1,
            retryAttempt = 0,
            maxRetryAttempts = 0,
            linkPreviewFetched = false,
            containsSelfMention = false,
            mentionSeen = false,
            timestampCorrected = false,
            channelID = channelId,
            payloadKind = when (payloadKind) {
                uniffi.mc1_store.MessagePayloadKind.MCO_IMAGE -> one.meshcore.backup.MessagePayloadKind.MCO_IMAGE
                uniffi.mc1_store.MessagePayloadKind.MESH_SEQ -> one.meshcore.backup.MessagePayloadKind.MESH_SEQ
                uniffi.mc1_store.MessagePayloadKind.TEXT -> one.meshcore.backup.MessagePayloadKind.TEXT
            },
            mediaBlob = mediaBlob,
        )
    }

    internal suspend fun prepareChannel(
        radioId: RadioId,
        text: String,
        forceGroupText: Boolean,
        senderNameOverride: String?,
    ): PreparedChannelMessage = prepareChannelMessage?.invoke(radioId, text, forceGroupText, senderNameOverride)
        ?: PreparedChannelMessage(
            canonicalText = text,
            senderNodeName = null,
            forceGroupText = true,
            wireByteCount = text.encodeToByteArray().size.toUInt(),
            maxWireBytes = ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES.toUInt(),
        )
}

class InMemoryMessageStore : MessageStore {
    private val mutex = Mutex()
    private val messages = mutableMapOf<Uuid, MessageDto>()
    private val deviceNodeNames = mutableMapOf<Uuid, String>()
    private val devices = mutableMapOf<Uuid, DeviceDto>()

    fun seedDevice(device: DeviceDto) {
        devices[device.radioID] = device
        deviceNodeNames[device.radioID] = device.nodeName
    }

    fun seedDeviceNodeName(radioID: Uuid, nodeName: String) {
        deviceNodeNames[radioID] = nodeName
    }

    suspend fun saveMessage(message: MessageDto) = mutex.withLock {
        messages[message.id] = message
    }

    override suspend fun fetchMessage(id: Uuid): MessageDto? = mutex.withLock { messages[id] }

    override suspend fun fetchDeviceNodeName(radioID: Uuid): String? = mutex.withLock { deviceNodeNames[radioID] }

    override suspend fun fetchDevice(radioID: Uuid): DeviceDto? = mutex.withLock { devices[radioID] }
}

const val TEST_NOW_SECONDS: Double = 1_700_000_000.0

class SequentialIds {
    private var counter = 0
    fun next(): Uuid {
        counter += 1
        return sequentialTestUuid(counter)
    }
}

fun testMessageService(
    store: MessageStore = InMemoryMessageStore(),
    stepper: RecordingRustEngineStepper = RecordingRustEngineStepper(),
    radioID: Uuid = ChatFixtures.RADIO,
    activeRadioId: () -> Uuid? = { radioID },
    now: () -> Double = { TEST_NOW_SECONDS },
    ids: SequentialIds = SequentialIds(),
    newMessageId: () -> Uuid = ids::next,
): MessageService = MessageService(
    store = store,
    dispatchSessionAction = stepper::dispatch,
    prepareChannelMessageAction = stepper::prepareChannel,
    sendDirectMessageAction = { messageId, contactId, text, textType, replyToId, isResend, isSingleAttempt ->
        stepper.sendDirectMessage(
            radioID = activeRadioId() ?: radioID,
            now = now,
            messageId = messageId,
            contactId = contactId,
            text = text,
            textType = textType,
            replyToId = replyToId,
            isResend = isResend,
            isSingleAttempt = isSingleAttempt,
        )
    },
    sendChannelMessageAction = { messageId, channelId, text, textType, isResend, forceGroupText ->
        stepper.sendChannelMessage(
            radioID = activeRadioId() ?: radioID,
            now = now,
            messageId = messageId,
            channelId = channelId,
            text = text,
            textType = textType,
            isResend = isResend,
            forceGroupText = forceGroupText,
        )
    },
    sendChannelDatagramAction = { messageId, channelId, payloadKind, mediaBlob, isResend ->
        stepper.sendChannelDatagram(
            radioID = activeRadioId() ?: radioID,
            now = now,
            messageId = messageId,
            channelId = channelId,
            payloadKind = payloadKind,
            mediaBlob = mediaBlob,
            isResend = isResend,
        )
    },
    activeRadioId = activeRadioId,
    identity = MessageServiceIdentity(now = now, newMessageId = newMessageId),
)
