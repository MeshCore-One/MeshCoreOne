package one.meshcore.meshseq

import androidx.compose.runtime.Immutable
import one.meshcore.chat.ChatConstants
import one.meshcore.mcoimg.MCOImageChannelDraft
import uniffi.mc1_ffi.channelAppDataEnvelopeFramedLen
import uniffi.mc1_ffi.cleanMeshSeqName

@Immutable
sealed interface MeshSeqChannelDraft {
    @Immutable
    data class Datagram(val content: MeshSeqContent, val byteCount: Int, val maxBytes: Int) : MeshSeqChannelDraft

    @Immutable
    data class GroupText(val content: MeshSeqContent, val byteCount: Int, val maxBytes: Int) : MeshSeqChannelDraft

    @Immutable
    data class Oversized(val byteCount: Int, val maxBytes: Int) : MeshSeqChannelDraft

    @Immutable
    data class RequiresChannelDataFirmware(val content: MeshSeqContent?) : MeshSeqChannelDraft

    val previewContent: MeshSeqContent?
        get() = when (this) {
            is Datagram -> content
            is GroupText -> content
            is RequiresChannelDataFirmware -> content
            is Oversized -> null
        }

    val isSendable: Boolean
        get() = when (this) {
            is Datagram -> byteCount <= maxBytes
            is GroupText -> byteCount <= maxBytes
            is Oversized, is RequiresChannelDataFirmware -> false
        }

    val isOverLimit: Boolean
        get() = when (this) {
            is Datagram -> byteCount > maxBytes
            is GroupText -> byteCount > maxBytes
            is Oversized -> true
            is RequiresChannelDataFirmware -> false
        }

    companion object {
        private const val BASE91_PAIR_CHARS = 2
        private const val BASE91_MINIMUM_PAIR_BITS = 13
        private const val BITS_PER_BYTE = 8
        private const val FORMAT_HEADER_BYTES = 1 + MeshSeqTransport.SEND_TIME_BYTE_COUNT

        fun evaluate(
            text: String,
            senderNameByteCount: Int,
            supportsChannelData: Boolean?,
            senderName: String? = null,
        ): MeshSeqChannelDraft? {
            val parsed = MeshSeqCodec.parsePasted(text) ?: return null
            val safeNameBytes = maxOf(0, senderNameByteCount)
            val datagramNameBytes = if (senderName != null) {
                cleanMeshSeqName(senderName).encodeToByteArray().size
            } else {
                safeNameBytes
            }

            if (parsed is MeshSeqCodec.PastedParse.Oversized) {
                return evaluateOversized(
                    bodyCharCount = parsed.cleanedBodyCount,
                    senderNameByteCount = datagramNameBytes,
                    supportsChannelData = supportsChannelData,
                )
            }
            val decoded = parsed as MeshSeqCodec.PastedParse.Decoded
            val summary = MeshSeqV4Decoder.makeSummary(
                song = decoded.song,
                payloadByteCount = decoded.rawPayload.size,
                canonicalText = decoded.canonicalText,
            )
            val content = MeshSeqContent.Sequence(summary)
            if (supportsChannelData == false) {
                val maxTextBytes = ChatConstants.maxChannelMessageLength(safeNameBytes)
                val canonicalBytes = decoded.canonicalText.encodeToByteArray().size
                return if (canonicalBytes <= maxTextBytes) {
                    GroupText(content = content, byteCount = canonicalBytes, maxBytes = maxTextBytes)
                } else {
                    RequiresChannelDataFirmware(content = content)
                }
            }

            val wireBytes = channelAppDataEnvelopeFramedLen(
                appPayloadLen = (FORMAT_HEADER_BYTES + decoded.rawPayload.size).toUInt(),
                senderNameLen = datagramNameBytes.toUInt(),
            ).toInt()
            return Datagram(
                content = content,
                byteCount = wireBytes,
                maxBytes = ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES,
            )
        }

        private fun evaluateOversized(
            bodyCharCount: Int,
            senderNameByteCount: Int,
            supportsChannelData: Boolean?,
        ): MeshSeqChannelDraft {
            val pairs = bodyCharCount / BASE91_PAIR_CHARS
            val bitsLong = pairs.toLong() * BASE91_MINIMUM_PAIR_BITS.toLong()
            val lowerBoundBytes = if (bitsLong > Int.MAX_VALUE.toLong()) {
                Int.MAX_VALUE
            } else {
                (bitsLong / BITS_PER_BYTE.toLong()).toInt()
            }
            val payloadLowerBound = if (lowerBoundBytes == Int.MAX_VALUE) {
                Int.MAX_VALUE
            } else {
                lowerBoundBytes + FORMAT_HEADER_BYTES
            }
            val wireLowerBound = channelAppDataEnvelopeFramedLen(
                appPayloadLen = payloadLowerBound.toUInt(),
                senderNameLen = senderNameByteCount.toUInt(),
            ).toInt()
            if (supportsChannelData == false && wireLowerBound <= ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES) {
                return RequiresChannelDataFirmware(content = null)
            }
            return Oversized(
                byteCount = wireLowerBound,
                maxBytes = ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES,
            )
        }
    }
}

@Immutable
sealed interface ChannelRichDraft {
    @Immutable
    data class McoImage(val draft: MCOImageChannelDraft) : ChannelRichDraft

    @Immutable
    data class MeshSeq(val draft: MeshSeqChannelDraft) : ChannelRichDraft

    val isSendable: Boolean
        get() = when (this) {
            is McoImage -> draft.isSendable
            is MeshSeq -> draft.isSendable
        }

    val isOverLimit: Boolean
        get() = when (this) {
            is McoImage -> draft.isOverLimit
            is MeshSeq -> draft.isOverLimit
        }

    companion object {
        fun evaluate(
            text: String,
            senderNameByteCount: Int,
            supportsChannelData: Boolean?,
            senderName: String? = null,
        ): ChannelRichDraft? {
            MCOImageChannelDraft.evaluate(
                text = text,
                senderNameByteCount = senderNameByteCount,
                supportsChannelData = supportsChannelData,
            )?.let { return McoImage(it) }
            MeshSeqChannelDraft.evaluate(
                text = text,
                senderNameByteCount = senderNameByteCount,
                supportsChannelData = supportsChannelData,
                senderName = senderName,
            )?.let { return MeshSeq(it) }
            return null
        }
    }
}
