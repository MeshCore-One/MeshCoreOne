package one.meshcore.chat

import one.meshcore.backup.MessageDto
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.mcoimg.MCOImageContent
import one.meshcore.mcoimg.MCOImageTransport
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.meshseq.MeshSeqContent
import one.meshcore.meshseq.MeshSeqTransport
import uniffi.mc1_codecs.MessageTransport
import uniffi.mc1_ffi.inferMessageTransport

val MessageDto.mcoImage: MCOImageContent?
    get() = MCOImageCodec.content(text)

val MessageDto.isChannelMCOImage: Boolean
    get() = channelIndex != null && MCOImageCodec.isMCOImageText(text)

val MessageDto.isDatagramMCOImage: Boolean
    get() {
        val index = channelIndex ?: return false
        if (!MCOImageCodec.hasMCOImagePrefix(text)) return false
        return inferMessageTransport(
            channelIndex = index.toUByte(),
            isOutgoing = isOutgoing,
            text = text,
            senderTimestamp = senderTimestamp?.toUInt(),
            senderNodeName = senderNodeName,
            deduplicationKey = deduplicationKey,
        ) == MessageTransport.CHANNEL_DATA_MCO_IMAGE
    }

val MessageDto.hasWireSendTime: Boolean
    get() = when {
        isDatagramMeshSeq -> reactionTimestamp != 0L
        isDatagramMCOImage -> isOutgoing
        else -> true
    }

val MessageDto.meshSeq: MeshSeqContent?
    get() = MeshSeqCodec.content(text)

val MessageDto.isMeshSeqText: Boolean
    get() = MeshSeqCodec.isMeshSeqText(text)

val MessageDto.isChannelMeshSeq: Boolean
    get() = channelIndex != null && MeshSeqCodec.isMeshSeqText(text)

val MessageDto.isDatagramMeshSeq: Boolean
    get() {
        val index = channelIndex ?: return false
        if (!text.contains(MeshSeqCodec.TEXT_PREFIX)) return false
        return inferMessageTransport(
            channelIndex = index.toUByte(),
            isOutgoing = isOutgoing,
            text = text,
            senderTimestamp = senderTimestamp?.toUInt(),
            senderNodeName = senderNodeName,
            deduplicationKey = deduplicationKey,
        ) == MessageTransport.CHANNEL_DATA_MESH_SEQ
    }

val MessageDto.isChannelDatagram: Boolean
    get() = isDatagramMCOImage || isDatagramMeshSeq

val MessageDto.datagramDataField: ByteArray?
    get() {
        val name = senderNodeName ?: return null
        if (isDatagramMCOImage) {
            if (name.isEmpty()) return null
            return runCatching { MCOImageTransport.dataField(text = text, senderName = name) }.getOrNull()
        }
        if (isDatagramMeshSeq) {
            return runCatching {
                MeshSeqTransport.dataField(text = text, senderName = name, sendTime = reactionTimestamp)
            }.getOrNull()
        }
        return null
    }
