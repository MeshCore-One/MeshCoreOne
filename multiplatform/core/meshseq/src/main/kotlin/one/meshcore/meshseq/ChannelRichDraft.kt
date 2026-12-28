package one.meshcore.meshseq

import androidx.compose.runtime.Immutable
import one.meshcore.mcoimg.MCOImageChannelDraft
import uniffi.mc1_ffi.meshSeqEvaluateChannelDraft
import uniffi.mc1_codecs.MeshSeqChannelDraft as FfiMeshSeqChannelDraft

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
        fun evaluate(
            text: String,
            senderNameByteCount: Int,
            supportsChannelData: Boolean?,
            senderName: String? = null,
        ): MeshSeqChannelDraft? {
            if (!text.contains(MeshSeqCodec.TEXT_PREFIX)) return null
            val evaluated = meshSeqEvaluateChannelDraft(
                text = text,
                senderNameByteCount = maxOf(0, senderNameByteCount).toUInt(),
                supportsChannelData = supportsChannelData,
                senderName = senderName,
            ) ?: return null
            return when (evaluated) {
                is FfiMeshSeqChannelDraft.Datagram -> Datagram(
                    content = MeshSeqContent.Sequence(MeshSeqCodec.makeSummary(evaluated.summary)),
                    byteCount = evaluated.byteCount.toInt(),
                    maxBytes = evaluated.maxBytes.toInt(),
                )

                is FfiMeshSeqChannelDraft.GroupText -> GroupText(
                    content = MeshSeqContent.Sequence(MeshSeqCodec.makeSummary(evaluated.summary)),
                    byteCount = evaluated.byteCount.toInt(),
                    maxBytes = evaluated.maxBytes.toInt(),
                )

                is FfiMeshSeqChannelDraft.Oversized -> Oversized(
                    byteCount = evaluated.byteCount.toInt(),
                    maxBytes = evaluated.maxBytes.toInt(),
                )

                is FfiMeshSeqChannelDraft.RequiresChannelDataFirmware -> RequiresChannelDataFirmware(
                    content = evaluated.summary?.let { MeshSeqContent.Sequence(MeshSeqCodec.makeSummary(it)) },
                )
            }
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
