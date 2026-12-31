package one.meshcore.chat

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import one.meshcore.backup.MessageDto
import one.meshcore.backup.ReactionStatus
import one.meshcore.chat.reactions.ReactionParser
import one.meshcore.chat.reactions.channelReactionTarget
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.TextType
import one.meshcore.model.Uuid
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toFfiChannelId
import one.meshcore.rust.ffi.toFfiContactId
import one.meshcore.rust.stores.toDomainDto
import one.meshcore.rust.toException
import one.meshcore.rustffi.RadioId
import uniffi.mc1_app.OpError
import uniffi.mc1_codecs.PreparedChannelMessage
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiSessionAction
import uniffi.mc1_store.MessagePayloadKind as RustMessagePayloadKind

private const val STATUS_EVENT_BUFFER_CAPACITY = 64

internal typealias SendDirectMessageAction = suspend (
    messageId: Uuid,
    contactId: Uuid,
    text: String,
    textType: TextType,
    replyToId: Uuid?,
    isResend: Boolean,
    isSingleAttempt: Boolean,
) -> MessageDto

internal typealias SendChannelMessageAction = suspend (
    messageId: Uuid,
    channelId: Uuid,
    text: String,
    textType: TextType,
    isResend: Boolean,
    forceGroupText: Boolean,
) -> MessageDto

internal typealias SendChannelDatagramAction = suspend (
    messageId: Uuid,
    channelId: Uuid,
    payloadKind: RustMessagePayloadKind,
    mediaBlob: ByteArray,
    isResend: Boolean,
) -> MessageDto

class MessageService internal constructor(
    internal val store: ChatThreadStore,
    internal val dispatchSessionAction: suspend (FfiSessionAction) -> Unit,
    internal val prepareChannelMessageAction: suspend (RadioId, String, Boolean, String?) -> PreparedChannelMessage,
    internal val sendDirectMessageAction: SendDirectMessageAction,
    internal val sendChannelMessageAction: SendChannelMessageAction,
    internal val sendChannelDatagramAction: SendChannelDatagramAction,
    val activeRadioId: () -> Uuid?,
    identity: MessageServiceIdentity,
) {
    constructor(
        store: ChatThreadStore,
        host: RustRuntimeHost,
        activeRadioId: () -> Uuid?,
        identity: MessageServiceIdentity,
    ) : this(
        store = store,
        dispatchSessionAction = host::dispatch,
        prepareChannelMessageAction = { radioId, text, forceGroupText, senderNameOverride ->
            host.runBlockingIo {
                it.prepareChannelMessage(radioId, text, forceGroupText, senderNameOverride)
            }
        },
        sendDirectMessageAction = { messageId, contactId, text, textType, replyToId, isResend, isSingleAttempt ->
            host.runBlockingWrite {
                it.sendDirectMessageReturning(
                    messageId = messageId.toFfiBytes(),
                    contactId = contactId.toFfiContactId(),
                    text = text,
                    textType = textType.raw.toUByte(),
                    replyToId = replyToId?.toFfiBytes(),
                    isResend = isResend,
                    isSingleAttempt = isSingleAttempt,
                    clock = host.currentClock(),
                )
            }.toDomainDto()
        },
        sendChannelMessageAction = { messageId, channelId, text, textType, isResend, forceGroupText ->
            host.runBlockingWrite {
                it.sendChannelMessageReturning(
                    messageId = messageId.toFfiBytes(),
                    channelId = channelId.toFfiChannelId(),
                    text = text,
                    textType = textType.raw.toUByte(),
                    isResend = isResend,
                    forceGroupText = forceGroupText,
                    clock = host.currentClock(),
                )
            }.toDomainDto()
        },
        sendChannelDatagramAction = { messageId, channelId, payloadKind, mediaBlob, isResend ->
            host.runBlockingWrite {
                it.sendChannelDatagramReturning(
                    messageId = messageId.toFfiBytes(),
                    channelId = channelId.toFfiChannelId(),
                    payloadKind = payloadKind,
                    mediaBlob = mediaBlob,
                    isResend = isResend,
                    clock = host.currentClock(),
                )
            }.toDomainDto()
        },
        activeRadioId = activeRadioId,
        identity = identity,
    )

    internal val now: () -> Double = identity.now
    internal val newMessageId: () -> Uuid = identity.newMessageId
    internal val statusEventsFlow = MutableSharedFlow<MessageStatusEvent>(
        extraBufferCapacity = STATUS_EVENT_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
}

data class MessageServiceIdentity(val now: () -> Double, val newMessageId: () -> Uuid)

internal suspend inline fun <T> callRustSendAction(block: () -> T): T = try {
    block()
} catch (error: FfiException) {
    throw mapRustSendException(error)
}

@PublishedApi
internal fun mapRustSendException(error: FfiException): Throwable = when (error) {
    is FfiException.NotConnected, is FfiException.Closed -> MessageServiceException.NotConnected()
    is FfiException.Op -> if (error.error is OpError.ChannelNotSlotted) {
        MessageServiceException.ChannelNotSlotted()
    } else {
        error.toException()
    }
    else -> error.toException()
}

internal fun MessageService.pendingOutgoingMessage(
    id: Uuid,
    radioID: Uuid,
    text: String,
    timestamp: Long,
    textType: TextType,
    isChannelMessage: Boolean = false,
): MessageDto = MessageDto(
    id = id,
    radioID = radioID,
    text = text,
    timestamp = timestamp,
    createdAt = now(),
    direction = MessageDirection.OUTGOING,
    status = MessageStatus.pendingFor(isChannelMessage),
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
)

suspend fun MessageService.enqueueReaction(
    target: MessageDto,
    emoji: String,
    senderName: String,
    reactionID: Uuid? = newMessageId(),
): Boolean {
    if (target.radioID != activeRadioId()) throw MessageServiceException.NotConnected()
    if (target.channelID != null && target.channelReactionTarget(localNodeName = senderName) == null) return false
    if (target.channelID == null && target.contactID == null) return false
    callRustSendAction {
        dispatchSessionAction(
            FfiSessionAction.EnqueueReaction(
                reactionId = reactionID?.toFfiBytes(),
                targetMessageId = target.id.toFfiBytes(),
                emoji = emoji,
                contactId = target.contactID?.toFfiBytes(),
                channelId = target.channelID?.toFfiChannelId(),
                senderName = senderName,
            ),
        )
    }
    return true
}

suspend fun MessageService.retryReaction(reactionID: Uuid) {
    if (activeRadioId() == null) throw MessageServiceException.NotConnected()
    callRustSendAction {
        dispatchSessionAction(FfiSessionAction.RetryReaction(reactionId = reactionID.toFfiBytes()))
    }
}

suspend fun MessageService.deleteReaction(reactionID: Uuid) {
    callRustSendAction {
        dispatchSessionAction(FfiSessionAction.DeleteReaction(reactionId = reactionID.toFfiBytes()))
    }
}

fun MessageService.statusEvents(): Flow<MessageStatusEvent> = statusEventsFlow.asSharedFlow()

fun liveMessageStatusEvents(messageService: suspend () -> MessageService?): Flow<MessageStatusEvent> = flow {
    val service = messageService() ?: return@flow
    emitAll(service.statusEvents())
}

suspend fun MessageService.notifyMessageFailed(messageID: Uuid) =
    statusEventsFlow.emit(MessageStatusEvent.Failed(messageID))

suspend fun MessageService.notifyHeardRepeatRecorded(messageID: Uuid, count: Int) =
    statusEventsFlow.emit(MessageStatusEvent.HeardRepeatRecorded(messageID, count))

suspend fun MessageService.notifyReactionCommitted(messageID: Uuid, summary: String) =
    statusEventsFlow.emit(MessageStatusEvent.ReactionCommitted(messageID, summary))

suspend fun MessageService.notifyReactionStatusResolved(
    reactionID: Uuid,
    messageID: Uuid,
    status: ReactionStatus,
    summary: String?,
    contactID: Uuid?,
    channelID: Uuid?,
) = statusEventsFlow.emit(
    MessageStatusEvent.ReactionStatusResolved(
        reactionID = reactionID,
        messageID = messageID,
        status = status,
        summary = summary,
        entries = ReactionParser.parseSummaryEntries(summary),
        contactID = contactID,
        channelID = channelID,
    ),
)

suspend fun MessageService.notifyReactionDeleted(
    reactionID: Uuid,
    messageID: Uuid,
    summary: String?,
    contactID: Uuid?,
    channelID: Uuid?,
) = statusEventsFlow.emit(
    MessageStatusEvent.ReactionDeleted(
        reactionID = reactionID,
        messageID = messageID,
        summary = summary,
        entries = ReactionParser.parseSummaryEntries(summary),
        contactID = contactID,
        channelID = channelID,
    ),
)

suspend fun MessageService.notifyMessagesRegionUpdated(messageIDs: List<Uuid>) {
    if (messageIDs.isEmpty()) return
    statusEventsFlow.emit(MessageStatusEvent.MessagesRegionUpdated(messageIDs))
}
