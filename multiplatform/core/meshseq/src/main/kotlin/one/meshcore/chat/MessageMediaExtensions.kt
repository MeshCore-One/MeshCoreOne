package one.meshcore.chat

import one.meshcore.backup.MessageContent
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessagePayloadKind
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.mcoimg.MCOImageContent
import one.meshcore.mcoimg.MCOImageTransport
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.meshseq.MeshSeqContent
import one.meshcore.meshseq.MeshSeqTransport

val MessageDto.mcoImage: MCOImageContent?
    get() = when (val c = resolvedContent) {
        is MessageContent.McoImageBytes -> MCOImageCodec.decodeBytes(c.bytes)
        is MessageContent.MeshSeqBytes -> null
        is MessageContent.Text -> if (c.hasInlineMedia) MCOImageCodec.content(c.text) else null
    }

val MessageDto.isChannelMCOImage: Boolean
    get() {
        if (channelID == null) return false
        return payloadKind == MessagePayloadKind.MCO_IMAGE ||
            resolvedContent is MessageContent.McoImageBytes ||
            (hasInlineMedia && MCOImageCodec.isMCOImageText(text))
    }

val MessageDto.isDatagramMCOImage: Boolean
    get() = channelID != null && payloadKind == MessagePayloadKind.MCO_IMAGE

val MessageDto.meshSeq: MeshSeqContent?
    get() = when (val c = resolvedContent) {
        is MessageContent.MeshSeqBytes -> MeshSeqCodec.content(c.bytes)
        is MessageContent.McoImageBytes -> null
        is MessageContent.Text -> if (c.hasInlineMedia) MeshSeqCodec.content(c.text) else null
    }

val MessageDto.isMeshSeqText: Boolean
    get() = when (val c = resolvedContent) {
        is MessageContent.MeshSeqBytes -> true
        is MessageContent.McoImageBytes -> false
        is MessageContent.Text -> c.hasInlineMedia && MeshSeqCodec.isMeshSeqText(c.text)
    }

val MessageDto.isChannelMeshSeq: Boolean
    get() {
        if (channelID == null) return false
        return payloadKind == MessagePayloadKind.MESH_SEQ ||
            resolvedContent is MessageContent.MeshSeqBytes ||
            (hasInlineMedia && MeshSeqCodec.isMeshSeqText(text))
    }

val MessageDto.isDatagramMeshSeq: Boolean
    get() = channelID != null && payloadKind == MessagePayloadKind.MESH_SEQ

val MessageDto.isChannelDatagram: Boolean
    get() = isDatagramMCOImage || isDatagramMeshSeq

val MessageDto.datagramDataField: ByteArray?
    get() {
        mediaBlob?.takeIf { it.isNotEmpty() }?.let { return it.copyOf() }
        val name = senderNodeName ?: return null
        if (isDatagramMCOImage) {
            if (name.isEmpty()) return null
            return runCatching { MCOImageTransport.dataField(text = text, senderName = name) }.getOrNull()
        }
        if (isDatagramMeshSeq) {
            return runCatching {
                MeshSeqTransport.dataField(text = text, senderName = name, sendTime = senderTimestamp ?: timestamp)
            }.getOrNull()
        }
        return null
    }
