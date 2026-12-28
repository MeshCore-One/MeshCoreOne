package one.meshcore.chat

import one.meshcore.backup.MessageDto
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.mcoimg.MCOImageCodecException
import one.meshcore.mcoimg.MCOImageContent
import one.meshcore.mcoimg.MCOImageWireBudget
import one.meshcore.model.TextType
import one.meshcore.model.Uuid
import one.meshcore.rust.toException
import one.meshcore.rustffi.toFfiBytes
import uniffi.mc1_codecs.PreparedChannelMessage
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiSessionAction
import uniffi.mc1_ffi.channelAppDataEnvelopeFramedLen

private data class OutgoingChannelDraft(
    val id: Uuid,
    val radioID: Uuid,
    val channelIndex: Int,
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
    ).copy(
        channelIndex = draft.channelIndex,
        senderNodeName = draft.mcoImageSenderName,
    )

suspend fun MessageService.sendChannelMessage(
    text: String,
    channelIndex: Int,
    radioID: Uuid,
    textType: TextType = TextType.PLAIN,
): Pair<Uuid, Long> {
    val prepared = prepareChannelMessageViaRust(text, radioID)
    val messageID = newMessageId()
    val timestamp = now().toLong()
    callRustSendAction {
        dispatchSessionAction(
            FfiSessionAction.EnqueueChannelMessage(
                messageId = messageID.toFfiBytes(),
                channelIndex = channelIndex.toUByte(),
                text = prepared.canonicalText,
                textType = textType.raw.toUByte(),
                isResend = false,
                forceGroupText = prepared.forceGroupText,
            ),
        )
    }
    return messageID to timestamp
}

suspend fun MessageService.enqueueChannel(envelope: ChannelMessageEnvelope) {
    if (activeRadioId() == null) throw MessageServiceException.NotConnected()
    callRustSendAction {
        dispatchSessionAction(
            FfiSessionAction.EnqueueChannelMessage(
                messageId = envelope.messageID.toFfiBytes(),
                channelIndex = envelope.channelIndex.toUByte(),
                text = envelope.messageText,
                textType = envelope.textType.raw.toUByte(),
                isResend = envelope.isResend,
                forceGroupText = envelope.forceGroupText,
            ),
        )
    }
}

suspend fun MessageService.retryChannel(envelope: ChannelMessageEnvelope) {
    if (activeRadioId() == null) throw MessageServiceException.NotConnected()
    callRustSendAction {
        dispatchSessionAction(
            FfiSessionAction.EnqueueChannelMessage(
                messageId = envelope.messageID.toFfiBytes(),
                channelIndex = envelope.channelIndex.toUByte(),
                text = envelope.messageText,
                textType = envelope.textType.raw.toUByte(),
                isResend = true,
                forceGroupText = envelope.forceGroupText,
            ),
        )
    }
}

data class PendingChannelMessage(val message: MessageDto, val forceGroupText: Boolean)

suspend fun MessageService.createPendingChannelMessage(
    text: String,
    channelIndex: Int,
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
            channelIndex = channelIndex,
            text = prepared.canonicalText,
            timestamp = timestamp,
            textType = textType,
            mcoImageSenderName = prepared.senderNodeName,
        ),
    )
    return PendingChannelMessage(message = dto, forceGroupText = prepared.forceGroupText)
}

suspend fun MessageService.prepareMCOImageForResend(message: MessageDto): MessageDto {
    if (message.mcoImage == null) return message
    val refreshedText =
        if (message.channelIndex != null) {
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
    val prepared = try {
        prepareChannelMessageViaRust(message.text, message.radioID, forceGroupText = false)
    } catch (tooLong: MessageServiceException.MessageTooLong) {
        if (storedSenderName == null) throw tooLong
        val device = store.fetchDevice(message.radioID)
        if (device == null || !device.supportsChannelData) throw tooLong
        val datagramPayload = decodeMcoImagePayload { MCOImageCodec.channelAppPayload(fromText = message.text) }
        val canonical = MCOImageCodec.text(fromAppPayload = datagramPayload)
        requireChannelDataFits(datagramPayload.size, storedSenderName)
        return MCOImageCodec.refreshNonce(canonical)
    }
    val refreshed = MCOImageCodec.refreshNonce(prepared.canonicalText)
    if (prepared.forceGroupText) {
        if (refreshed.encodeToByteArray().size > prepared.maxWireBytes.toInt()) {
            throw MessageServiceException.MessageTooLong()
        }
    } else if (storedSenderName != null) {
        val payload = decodeMcoImagePayload { MCOImageCodec.appPayload(fromText = refreshed) }
        requireChannelDataFits(payload.size, storedSenderName)
    }
    return refreshed
}

private inline fun decodeMcoImagePayload(block: () -> ByteArray): ByteArray = try {
    block()
} catch (_: MCOImageCodecException) {
    throw MessageServiceException.SendFailed("Damaged MCOimg payload")
}

private fun requireChannelDataFits(payloadSize: Int, senderNodeName: String) {
    val wireBytes = channelAppDataEnvelopeFramedLen(
        payloadSize.toUInt(),
        senderNodeName.encodeToByteArray().size.toUInt(),
    )
    if (wireBytes > MCOImageWireBudget.MAXIMUM_CHANNEL_DATA_BYTES.toUInt()) {
        throw MessageServiceException.MessageTooLong()
    }
}

private suspend fun MessageService.prepareChannelMessageViaRust(
    text: String,
    radioID: Uuid,
    forceGroupText: Boolean = false,
): PreparedChannelMessage {
    validateChannelV3RasterPixels(text)
    return try {
        prepareChannelMessageAction(
            radioID.toFfiBytes(),
            text,
            forceGroupText,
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
}

private fun validateChannelV3RasterPixels(text: String) {
    if (!MCOImageCodec.isMCOImageText(text) || MCOImageCodec.isChannelDataText(text)) return
    if (MCOImageCodec.content(text) !is MCOImageContent.Raster) {
        throw MessageServiceException.SendFailed("Damaged MCOimg payload")
    }
}
