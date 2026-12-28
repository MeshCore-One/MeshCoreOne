package one.meshcore.chat

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import one.meshcore.backup.MessageDto
import one.meshcore.chat.reactions.channelReactionTarget
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.TextType
import one.meshcore.model.Uuid
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.toException
import one.meshcore.rustffi.toFfiBytes
import uniffi.mc1_codecs.PreparedChannelMessage
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiSessionAction

private const val STATUS_EVENT_BUFFER_CAPACITY = 64

class MessageService internal constructor(
    internal val store: MessageStore,
    internal val dispatchSessionAction: suspend (FfiSessionAction) -> Unit,
    internal val prepareChannelMessageAction: suspend (ByteArray, String, Boolean, String?) -> PreparedChannelMessage,
    val activeRadioId: () -> Uuid?,
    identity: MessageServiceIdentity,
) {
    constructor(
        store: MessageStore,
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
        activeRadioId = activeRadioId,
        identity = identity,
    )

    internal val now: () -> Double = identity.now
    internal val newMessageId: () -> Uuid = identity.newMessageId
    internal val statusEventsFlow = MutableSharedFlow<MessageStatusEvent>(
        extraBufferCapacity = STATUS_EVENT_BUFFER_CAPACITY,
    )
}

data class MessageServiceIdentity(val now: () -> Double, val newMessageId: () -> Uuid)

internal suspend inline fun callRustSendAction(block: () -> Unit) {
    try {
        block()
    } catch (_: FfiException.NotConnected) {
        throw MessageServiceException.NotConnected()
    } catch (_: FfiException.Closed) {
        throw MessageServiceException.NotConnected()
    } catch (error: FfiException) {
        throw error.toException()
    }
}

internal fun MessageService.pendingOutgoingMessage(
    id: Uuid,
    radioID: Uuid,
    text: String,
    timestamp: Long,
    textType: TextType,
): MessageDto = MessageDto(
    id = id,
    radioID = radioID,
    text = text,
    timestamp = timestamp,
    createdAt = now(),
    direction = MessageDirection.OUTGOING,
    status = MessageStatus.PENDING,
    textType = textType,
    pathLength = 0,
    isRead = false,
    heardRepeats = 0,
    sendCount = 1,
    retryAttempt = 0,
    maxRetryAttempts = 0,
    linkPreviewFetched = false,
    containsSelfMention = false,
    mentionSeen = false,
    timestampCorrected = false,
)

suspend fun MessageService.enqueueReaction(target: MessageDto, emoji: String, senderName: String): Boolean {
    if (target.radioID != activeRadioId()) throw MessageServiceException.NotConnected()
    if (target.channelIndex != null && target.channelReactionTarget(localNodeName = senderName) == null) return false
    if (target.channelIndex == null && target.contactID == null) return false
    callRustSendAction {
        dispatchSessionAction(
            FfiSessionAction.EnqueueReaction(
                messageId = newMessageId().toFfiBytes(),
                targetMessageId = target.id.toFfiBytes(),
                emoji = emoji,
                contactId = target.contactID?.toFfiBytes(),
                channelIndex = target.channelIndex?.toUByte(),
                senderName = senderName,
            ),
        )
    }
    return true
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

suspend fun MessageService.notifyMessagesRegionUpdated(messageIDs: List<Uuid>) {
    if (messageIDs.isEmpty()) return
    statusEventsFlow.emit(MessageStatusEvent.MessagesRegionUpdated(messageIDs))
}
