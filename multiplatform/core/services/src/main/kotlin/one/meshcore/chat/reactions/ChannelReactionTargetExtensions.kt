package one.meshcore.chat.reactions

import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessagePayloadKind
import one.meshcore.chat.datagramDataField
import one.meshcore.chat.isOutgoing
import one.meshcore.rust.ffi.toFfiChannelId
import uniffi.mc1_codecs.MessageTransport
import uniffi.mc1_ffi.channelReactionTargetForTransport

fun MessageDto.channelReactionTarget(localNodeName: String?): ChannelReactionTarget? {
    val ch = channelID?.toFfiChannelId() ?: return null
    val transport = when (payloadKind) {
        MessagePayloadKind.MCO_IMAGE -> MessageTransport.CHANNEL_DATA_MCO_IMAGE
        MessagePayloadKind.MESH_SEQ -> MessageTransport.CHANNEL_DATA_MESH_SEQ
        MessagePayloadKind.TEXT -> MessageTransport.TEXT
    }
    val blob = if (transport != MessageTransport.TEXT) {
        mediaBlob?.takeIf { it.isNotEmpty() } ?: datagramDataField ?: return null
    } else {
        null
    }
    return channelReactionTargetForTransport(
        transport = transport,
        channelId = ch,
        isOutgoing = isOutgoing,
        text = text,
        timestamp = timestamp.toUInt(),
        senderTimestamp = senderTimestamp?.toUInt(),
        senderNodeName = senderNodeName,
        localNodeName = localNodeName,
        mediaBlob = blob,
    )?.let { ChannelReactionTarget(senderName = it.senderName, messageHash = it.messageHash) }
}
