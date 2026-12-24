package one.meshcore.chat.reactions

import one.meshcore.backup.MessageDto
import one.meshcore.chat.datagramDataField
import one.meshcore.chat.isOutgoing
import uniffi.mc1_codecs.MessageTransport
import uniffi.mc1_ffi.channelReactionTargetForTransport
import uniffi.mc1_ffi.inferMessageTransport

fun MessageDto.channelReactionTarget(localNodeName: String?): ChannelReactionTarget? {
    val ch = channelIndex ?: return null
    val transport = inferMessageTransport(
        channelIndex = ch.toUByte(),
        isOutgoing = isOutgoing,
        text = text,
        senderTimestamp = senderTimestamp?.toUInt(),
        senderNodeName = senderNodeName,
        deduplicationKey = deduplicationKey,
    )
    if (transport != MessageTransport.TEXT && datagramDataField == null) return null
    return channelReactionTargetForTransport(
        transport = transport,
        channelIndex = ch.toUByte(),
        isOutgoing = isOutgoing,
        text = text,
        timestamp = timestamp.toUInt(),
        senderTimestamp = senderTimestamp?.toUInt(),
        senderNodeName = senderNodeName,
        localNodeName = localNodeName,
    )?.let { ChannelReactionTarget(senderName = it.senderName, messageHash = it.messageHash) }
}
