package one.meshcore.mcoimg

import androidx.compose.runtime.Immutable
import one.meshcore.chat.ChatConstants
import uniffi.mc1_codecs.McoImageChannelDraft
import uniffi.mc1_ffi.mcoImageEvaluateChannelDraft

@Immutable
sealed interface MCOImageChannelDraft {
    @Immutable
    data class Datagram(val content: MCOImageContent, val byteCount: Int, val maxBytes: Int) : MCOImageChannelDraft

    @Immutable
    data class GroupText(val content: MCOImageContent, val byteCount: Int, val maxBytes: Int) : MCOImageChannelDraft

    @Immutable
    data class Oversized(val byteCount: Int, val maxBytes: Int) : MCOImageChannelDraft

    @Immutable
    data class RequiresChannelDataFirmware(val content: MCOImageContent?) : MCOImageChannelDraft

    data object Damaged : MCOImageChannelDraft

    data object Unsupported : MCOImageChannelDraft

    val previewContent: MCOImageContent?
        get() = when (this) {
            is Datagram -> content
            is GroupText -> content
            is RequiresChannelDataFirmware -> content
            is Oversized, Damaged, Unsupported -> null
        }

    val isSendable: Boolean
        get() = when (this) {
            is Datagram -> byteCount <= maxBytes
            is GroupText -> byteCount <= maxBytes
            is Oversized, is RequiresChannelDataFirmware, Damaged, Unsupported -> false
        }

    val isOverLimit: Boolean
        get() = when (this) {
            is Datagram -> byteCount > maxBytes
            is GroupText -> byteCount > maxBytes
            is Oversized -> true
            is RequiresChannelDataFirmware, Damaged, Unsupported -> false
        }

    companion object {
        fun evaluate(text: String, senderNameByteCount: Int, supportsChannelData: Boolean?): MCOImageChannelDraft? {
            if (!MCOImageCodec.hasMcoImagePrefix(text)) return null
            val safeNameBytes = maxOf(0, senderNameByteCount)
            val maxTextBytes = maxOf(0, ChatConstants.maxChannelMessageLength(safeNameBytes))
            return mcoImageEvaluateChannelDraft(
                text = text,
                senderNameByteCount = safeNameBytes.toUInt(),
                supportsChannelData = supportsChannelData,
                maxChannelDataBytes = ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES.toUInt(),
                maxChannelTextBytes = maxTextBytes.toUInt(),
            )?.toDomain()
        }
    }
}

private fun McoImageChannelDraft.toDomain(): MCOImageChannelDraft = when (this) {
    is McoImageChannelDraft.Datagram -> MCOImageChannelDraft.Datagram(
        content = content.toDomain(),
        byteCount = byteCount.toInt(),
        maxBytes = maxBytes.toInt(),
    )
    is McoImageChannelDraft.GroupText -> MCOImageChannelDraft.GroupText(
        content = content.toDomain(),
        byteCount = byteCount.toInt(),
        maxBytes = maxBytes.toInt(),
    )
    is McoImageChannelDraft.Oversized -> MCOImageChannelDraft.Oversized(
        byteCount = byteCount.toInt(),
        maxBytes = maxBytes.toInt(),
    )
    is McoImageChannelDraft.RequiresChannelDataFirmware -> MCOImageChannelDraft.RequiresChannelDataFirmware(
        content = content?.toDomain(),
    )
    McoImageChannelDraft.Damaged -> MCOImageChannelDraft.Damaged
    McoImageChannelDraft.Unsupported -> MCOImageChannelDraft.Unsupported
}
