package one.meshcore.chat

import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.model.ContactType
import one.meshcore.model.TextType
import one.meshcore.model.Uuid
import one.meshcore.rust.ffi.toFfiBytes
import uniffi.mc1_ffi.FfiSessionAction

private data class OutgoingDirectDraft(
    val id: Uuid,
    val radioID: Uuid,
    val contactID: Uuid,
    val text: String,
    val timestamp: Long,
    val textType: TextType,
    val replyToID: Uuid?,
)

private fun validateDirectMessage(contact: ContactDto, text: String) {
    val type = ContactType.fromRaw(contact.typeRawValue)
    if (type == ContactType.REPEATER || type == ContactType.SENSOR) {
        throw MessageServiceException.InvalidRecipient()
    }
    if (text.encodeToByteArray().size > ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES) {
        throw MessageServiceException.MessageTooLong()
    }
}

private fun MessageService.createOutgoingMessage(draft: OutgoingDirectDraft): MessageDto = pendingOutgoingMessage(
    id = draft.id,
    radioID = draft.radioID,
    text = draft.text,
    timestamp = draft.timestamp,
    textType = draft.textType,
    isChannelMessage = false,
).copy(contactID = draft.contactID, replyToID = draft.replyToID)

private fun prepareDirectMessage(contact: ContactDto, text: String): String {
    val prepared = MeshSeqCodec.canonicalPastedText(text) ?: text
    validateDirectMessage(contact, prepared)
    return prepared
}

suspend fun MessageService.sendDirectMessage(
    text: String,
    to: ContactDto,
    textType: TextType = TextType.PLAIN,
    replyToID: Uuid? = null,
): MessageDto {
    val preparedText = prepareDirectMessage(to, text)
    val messageID = newMessageId()
    val timestamp = now().toLong()
    val draft = createOutgoingMessage(
        OutgoingDirectDraft(
            id = messageID,
            radioID = to.radioID,
            contactID = to.id,
            text = preparedText,
            timestamp = timestamp,
            textType = textType,
            replyToID = replyToID,
        ),
    )
    callRustSendAction {
        dispatchSessionAction(
            FfiSessionAction.EnqueueDirectMessage(
                messageId = messageID.toFfiBytes(),
                contactId = to.id.toFfiBytes(),
                text = preparedText,
                textType = textType.raw.toUByte(),
                replyToId = replyToID?.toFfiBytes(),
                isResend = false,
                isSingleAttempt = false,
            ),
        )
    }
    return store.fetchMessage(messageID) ?: draft
}

suspend fun MessageService.enqueueDM(envelope: DirectMessageEnvelope) {
    if (activeRadioId() == null) throw MessageServiceException.NotConnected()
    val saved = if (envelope.messageText == null) store.fetchMessage(envelope.messageID) else null
    val text = envelope.messageText ?: saved?.text
        ?: throw MessageServiceException.PersistenceError(IllegalStateException("Message text missing"))
    val textType = if (envelope.messageText != null) envelope.textType else saved?.textType ?: envelope.textType
    val replyToId = if (envelope.messageText != null) envelope.replyToID else saved?.replyToID
    callRustSendAction {
        dispatchSessionAction(
            FfiSessionAction.EnqueueDirectMessage(
                messageId = envelope.messageID.toFfiBytes(),
                contactId = envelope.contactID.toFfiBytes(),
                text = text,
                textType = textType.raw.toUByte(),
                replyToId = replyToId?.toFfiBytes(),
                isResend = envelope.isResend,
                isSingleAttempt = envelope.isSingleAttempt,
            ),
        )
    }
}

suspend fun MessageService.retryDM(envelope: DirectMessageEnvelope) {
    if (activeRadioId() == null) throw MessageServiceException.NotConnected()
    callRustSendAction {
        dispatchSessionAction(
            FfiSessionAction.StageDirectMessageRetry(
                messageId = envelope.messageID.toFfiBytes(),
                contactId = envelope.contactID.toFfiBytes(),
                isResend = envelope.isResend,
                isSingleAttempt = envelope.isSingleAttempt,
                refreshedText = envelope.messageText,
            ),
        )
    }
}

suspend fun MessageService.createPendingMessage(
    text: String,
    to: ContactDto,
    textType: TextType = TextType.PLAIN,
    replyToID: Uuid? = null,
): MessageDto {
    val preparedText = prepareDirectMessage(to, text)
    val messageID = newMessageId()
    val timestamp = now().toLong()
    return createOutgoingMessage(
        OutgoingDirectDraft(
            id = messageID,
            radioID = to.radioID,
            contactID = to.id,
            text = preparedText,
            timestamp = timestamp,
            textType = textType,
            replyToID = replyToID,
        ),
    )
}
