package one.meshcore.chat

import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessagePayloadKind
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.model.TextType
import one.meshcore.model.Uuid
import one.meshcore.rust.ffi.toFfiRadioId
import one.meshcore.rust.toException
import uniffi.mc1_codecs.PreparedChannelMessage
import uniffi.mc1_ffi.FfiException

private data class OutgoingChannelDraft(
    val id: Uuid,
    val radioID: Uuid,
    val channelID: Uuid,
    val text: String,
    val timestamp: Long,
    val textType: TextType,
    val mcoImageSenderName: String? = null,
)

private fun MessageService.createOutgoingChannelMessage(draft: OutgoingChannelDraft): MessageDto =
    pendingOutgoingMessage(
        id = draft.id,
        radioID = draft.radioID,
        text = draft.text,
        timestamp = draft.timestamp,
        textType = draft.textType,
        isChannelMessage = true,
    ).copy(
        channelID = draft.channelID,
        senderNodeName = draft.mcoImageSenderName,
    )

suspend fun MessageService.sendChannelMessage(
    text: String,
    channelID: Uuid,
    radioID: Uuid,
    textType: TextType = TextType.PLAIN,
): Pair<Uuid, Long> {
    val prepared = prepareChannelMessageViaRust(text, radioID)
    val messageID = newMessageId()
    val committed = callRustSendAction {
        sendChannelMessageAction(
            messageID,
            channelID,
            prepared.canonicalText,
            textType,
            false,
            prepared.forceGroupText,
        )
    }
    return committed.id to committed.timestamp
}

suspend fun MessageService.sendChannelDatagram(
    channelID: Uuid,
    payloadKind: MessagePayloadKind,
    mediaBlob: ByteArray,
    isResend: Boolean = false,
): Pair<Uuid, Long> {
    if (activeRadioId() == null) throw MessageServiceException.NotConnected()
    require(payloadKind != MessagePayloadKind.TEXT) { "Channel datagram requires MCO_IMAGE or MESH_SEQ payloadKind" }
    val messageID = newMessageId()
    val committed = enqueueChannelDatagramReturning(
        messageID = messageID,
        channelID = channelID,
        payloadKind = payloadKind,
        mediaBlob = mediaBlob,
        isResend = isResend,
    )
    return committed.id to committed.timestamp
}

suspend fun MessageService.enqueueChannelDatagram(
    messageID: Uuid,
    channelID: Uuid,
    payloadKind: MessagePayloadKind,
    mediaBlob: ByteArray,
    isResend: Boolean = false,
) {
    enqueueChannelDatagramReturning(
        messageID = messageID,
        channelID = channelID,
        payloadKind = payloadKind,
        mediaBlob = mediaBlob,
        isResend = isResend,
    )
}

private suspend fun MessageService.enqueueChannelDatagramReturning(
    messageID: Uuid,
    channelID: Uuid,
    payloadKind: MessagePayloadKind,
    mediaBlob: ByteArray,
    isResend: Boolean = false,
): MessageDto {
    if (activeRadioId() == null) throw MessageServiceException.NotConnected()
    val ffiKind = when (payloadKind) {
        MessagePayloadKind.MCO_IMAGE -> uniffi.mc1_store.MessagePayloadKind.MCO_IMAGE
        MessagePayloadKind.MESH_SEQ -> uniffi.mc1_store.MessagePayloadKind.MESH_SEQ
        MessagePayloadKind.TEXT -> throw MessageServiceException.SendFailed("Unsupported datagram payload kind: TEXT")
    }
    return callRustSendAction {
        sendChannelDatagramAction(
            messageID,
            channelID,
            ffiKind,
            mediaBlob,
            isResend,
        )
    }
}

suspend fun MessageService.enqueueChannel(envelope: ChannelMessageEnvelope) {
    if (envelope.payloadKind != MessagePayloadKind.TEXT) {
        enqueueChannelDatagram(
            messageID = envelope.messageID,
            channelID = envelope.channelID,
            payloadKind = envelope.payloadKind,
            mediaBlob = envelope.mediaBlob ?: ByteArray(0),
            isResend = envelope.isResend,
        )
        return
    }
    if (activeRadioId() == null) throw MessageServiceException.NotConnected()
    callRustSendAction {
        sendChannelMessageAction(
            envelope.messageID,
            envelope.channelID,
            envelope.messageText,
            envelope.textType,
            envelope.isResend,
            envelope.forceGroupText,
        )
    }
}

suspend fun MessageService.retryChannel(envelope: ChannelMessageEnvelope) {
    if (envelope.payloadKind != MessagePayloadKind.TEXT) {
        enqueueChannelDatagram(
            messageID = envelope.messageID,
            channelID = envelope.channelID,
            payloadKind = envelope.payloadKind,
            mediaBlob = envelope.mediaBlob ?: ByteArray(0),
            isResend = true,
        )
        return
    }
    if (activeRadioId() == null) throw MessageServiceException.NotConnected()
    callRustSendAction {
        sendChannelMessageAction(
            envelope.messageID,
            envelope.channelID,
            envelope.messageText,
            envelope.textType,
            true,
            envelope.forceGroupText,
        )
    }
}

data class PendingChannelMessage(val message: MessageDto, val forceGroupText: Boolean)

suspend fun MessageService.createPendingChannelMessage(
    text: String,
    channelID: Uuid,
    radioID: Uuid,
    textType: TextType = TextType.PLAIN,
): PendingChannelMessage {
    val prepared = prepareChannelMessageViaRust(text, radioID)
    val messageID = newMessageId()
    val timestamp = now().toLong()
    val dto = createOutgoingChannelMessage(
        OutgoingChannelDraft(
            id = messageID,
            radioID = radioID,
            channelID = channelID,
            text = prepared.canonicalText,
            timestamp = timestamp,
            textType = textType,
            mcoImageSenderName = prepared.senderNodeName,
        ),
    )
    return PendingChannelMessage(message = dto, forceGroupText = prepared.forceGroupText)
}

suspend fun MessageService.prepareMCOImageForResend(message: MessageDto): MessageDto {
    if (message.isDatagramMCOImage && message.text.isEmpty()) return message
    if (message.mcoImage == null) return message
    val refreshedText =
        if (message.channelID != null) {
            prepareChannelMCOImageTextForResend(message)
        } else {
            val next = MCOImageCodec.refreshNonce(message.text)
            if (next.encodeToByteArray().size > ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES) {
                throw MessageServiceException.MessageTooLong()
            }
            next
        }
    return message.copy(text = refreshedText)
}

private suspend fun MessageService.prepareChannelMCOImageTextForResend(message: MessageDto): String {
    val storedSenderName = message.senderNodeName?.takeIf { it.isNotEmpty() }
    val prepared = prepareChannelMessageViaRust(
        text = message.text,
        radioID = message.radioID,
        forceGroupText = false,
        senderNameOverride = storedSenderName,
    )
    val refreshed = MCOImageCodec.refreshNonce(prepared.canonicalText)
    if (prepared.forceGroupText && refreshed.encodeToByteArray().size > prepared.maxWireBytes.toInt()) {
        throw MessageServiceException.MessageTooLong()
    }
    return refreshed
}

private suspend fun MessageService.prepareChannelMessageViaRust(
    text: String,
    radioID: Uuid,
    forceGroupText: Boolean = false,
    senderNameOverride: String? = null,
): PreparedChannelMessage = try {
    prepareChannelMessageAction(
        radioID.toFfiRadioId(),
        text,
        forceGroupText,
        senderNameOverride,
    )
} catch (error: FfiException) {
    throw when (error) {
        is FfiException.MessageTooLong -> MessageServiceException.MessageTooLong()
        is FfiException.ChannelDataUnsupported -> MessageServiceException.ChannelDataUnsupported()
        is FfiException.NotConnected -> MessageServiceException.NotConnected()
        is FfiException.InvalidArgument -> MessageServiceException.SendFailed(error.detail, error)
        else -> error.toException()
    }
}
