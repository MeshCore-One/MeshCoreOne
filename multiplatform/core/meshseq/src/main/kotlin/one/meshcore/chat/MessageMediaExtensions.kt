package one.meshcore.chat

import one.meshcore.backup.MessageDto
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.mcoimg.MCOImageContent
import one.meshcore.mcoimg.MCOImageTransport
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.meshseq.MeshSeqContent
import one.meshcore.meshseq.MeshSeqTransport
import uniffi.mc1_ffi.contentBasedDedupKey

val MessageDto.mcoImage: MCOImageContent?
    get() = MCOImageCodec.content(text)

val MessageDto.isChannelMCOImage: Boolean
    get() = channelIndex != null && MCOImageCodec.isMCOImageText(text)

// Outgoing group-data MCOimg stores "im4:"; incoming stores sender time 0 with a
// non-group-text key.
val MessageDto.isDatagramMCOImage: Boolean
    get() {
        val index = channelIndex
        if (!isChannelMCOImage || index == null) return false
        if (isOutgoing) return MCOImageCodec.isChannelDataText(text)
        if (senderTimestamp != 0L) return false
        val groupTextKey = contentBasedDedupKey(
            contactId = null,
            channelIndex = index.toUByte(),
            senderNodeName = senderNodeName,
            timestamp = 0u,
            content = text,
        )
        return deduplicationKey != groupTextKey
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
        if (isOutgoing) {
            return senderNodeName != null && runCatching { MeshSeqCodec.rawPayload(fromText = text) }.isSuccess
        }
        val prefix = "${DeduplicationKey.CHANNEL_PREFIX}$index-${DeduplicationKey.CHANNEL_MESH_SEQ_MARKER}-"
        if (deduplicationKey?.startsWith(prefix) != true) return false
        return runCatching { MeshSeqCodec.rawPayload(fromText = text) }.isSuccess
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
