package one.meshcore.chat

import androidx.compose.runtime.Immutable
import one.meshcore.backup.MessageDto
import one.meshcore.mcoimg.MCOImageContent
import one.meshcore.meshseq.MeshSeqContent
import one.meshcore.model.Uuid

@Immutable
data class MessageItem(
    val id: Uuid,
    val envelope: MessageEnvelope,
    val content: List<MessageFragment>,
    val footer: MessageFooter,
    val grouping: GroupingFlags,
    val shouldRequestPreviewFetch: Boolean,
    val actionAvailability: MessageActionAvailability,
) {
    val previewFetchTaskID: Uuid? get() = if (shouldRequestPreviewFetch) id else null
}

internal fun List<MessageItem>.indexByID(): Map<Uuid, Int> = buildMap {
    this@indexByID.forEachIndexed { index, item -> put(item.id, index) }
}

private const val MAX_INLINE_HOP_NODES = 4

private const val TRUNCATED_EDGE_HOP_COUNT = 2

private const val TRUNCATION_ELLIPSIS = "…"

object MessagePathFormatter {
    fun format(message: MessageDto, directLabel: String, floodLabel: String): String {
        // Destination marker: a single 0xFF byte indicates a direct message with no intermediate hops.
        val rawNodes = message.pathNodes
        val isDestinationMarkerOnly = rawNodes != null && rawNodes.size == 1 && rawNodes[0] == DESTINATION_MARKER
        val nodes = message.pathNodesHex
        return when {
            message.isDirectRouted || isDestinationMarkerOnly -> directLabel
            nodes.isEmpty() -> floodLabel
            nodes.size > MAX_INLINE_HOP_NODES -> {
                val first = nodes.take(TRUNCATED_EDGE_HOP_COUNT).joinToString(separator = ",")
                val last = nodes.takeLast(TRUNCATED_EDGE_HOP_COUNT).joinToString(separator = ",")
                "$first$TRUNCATION_ELLIPSIS$last"
            }
            else -> nodes.joinToString(separator = ",")
        }
    }

    private const val DESTINATION_MARKER: Byte = 0xFF.toByte()
}

data class MessagePathLabels(val direct: String, val flood: String)

sealed class MessageServiceException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class NotConnected : MessageServiceException("Not connected to device.")

    class SendFailed(val reason: String, cause: Throwable? = null) :
        MessageServiceException(
            "Send failed: $reason",
            cause,
        )

    class InvalidRecipient : MessageServiceException("Cannot send messages to this recipient.")

    class MessageTooLong : MessageServiceException("Message exceeds the maximum allowed length.")

    class ChannelDataUnsupported : MessageServiceException("Channel rich data requires newer radio firmware.")

    class ChannelNotSlotted : MessageServiceException("Channel is not assigned to a radio slot.")

    class SessionError(cause: Throwable) : MessageServiceException(cause.message ?: "Session error.", cause)

    // Radio already accepted the send; callers must not mark failed or hide the queued packet.
    class PersistenceError(cause: Throwable) : MessageServiceException(cause.message ?: "Persistence error.", cause)
}

data class EnvInputs(
    val currentUserName: String,
    val showIncomingSendTime: Boolean,
    val autoPlayGIFs: Boolean = true,
    val previewsEnabled: Boolean = false,
    val showMapPreviews: Boolean = false,
    val isDark: Boolean = false,
    val mapBasemapIsDark: Boolean = isDark,
    val isOffline: Boolean = false,
    val showIncomingHopCount: Boolean = false,
    val showIncomingRegion: Boolean = false,
    val showIncomingHeardCount: Boolean = false,
    val incomingPathLabels: MessagePathLabels? = null,
) {
    companion object {
        val DEFAULT = EnvInputs(currentUserName = "", showIncomingSendTime = false)
    }
}

data class FailedSendConversationKeys(
    val contactIDs: Set<Uuid> = emptySet(),
    val channelIDs: Set<Uuid> = emptySet(),
    val roomMembershipIDs: Set<Uuid> = emptySet(),
    val unseenFailedDMCount: Int = 0,
    val newestFailedDMRepeatsHeard: Int = 0,
    val newestFailedDMContactID: Uuid? = null,
) {
    val allIDs: Set<Uuid> get() = contactIDs + channelIDs + roomMembershipIDs
}

data class FragmentLayout(
    val textPayload: MessageTextPayload?,
    val inlineImage: InlineImage?,
    val siblings: List<MessageFragment>,
    val mcoImage: MCOImageContent? = null,
    val meshSeqs: List<MeshSeqContent> = emptyList(),
)

fun fragmentLayout(content: List<MessageFragment>): FragmentLayout {
    var textPayload: MessageTextPayload? = null
    var inlineImage: InlineImage? = null
    var mcoImage: MCOImageContent? = null
    val meshSeqs = ArrayList<MeshSeqContent>()
    val siblings = ArrayList<MessageFragment>()
    for (fragment in content) {
        when (fragment) {
            is MessageFragment.Text -> if (textPayload == null) textPayload = fragment.payload
            is MessageFragment.InlineImage -> if (inlineImage == null) inlineImage = fragment.image
            is MessageFragment.McoImage -> if (mcoImage == null) mcoImage = fragment.content
            is MessageFragment.MeshSeq -> meshSeqs += fragment.content
            is MessageFragment.LinkPreview,
            is MessageFragment.MapPreview,
            is MessageFragment.MalwareWarning,
            is MessageFragment.ReactionSummary,
            -> siblings += fragment
        }
    }
    return FragmentLayout(textPayload, inlineImage, siblings, mcoImage, meshSeqs)
}

@Immutable
data class GroupingFlags(
    val showTimestamp: Boolean,
    val showDirectionGap: Boolean,
    val showSenderName: Boolean,
    val showNewMessagesDivider: Boolean,
    val showDayDivider: Boolean = false,
    val isClusterEnd: Boolean = false,
)

private const val THIRD_BYTE_OFFSET = 2
private const val FOURTH_BYTE_OFFSET = 3

private const val PNG_SIG_0: Byte = 0x89.toByte()
private const val PNG_IHDR_TYPE_OFFSET = 12
private const val PNG_WIDTH_OFFSET = 16
private const val PNG_HEIGHT_OFFSET = 20
private const val PNG_IHDR_END = 24

private const val GIF_WIDTH_OFFSET = 6
private const val GIF_HEIGHT_OFFSET = 8
private const val GIF_HEADER_END = 10
private const val GIF_LSD_END = 13
private const val GIF_PACKED_OFFSET = 10
private const val GIF_COLOR_TABLE_FLAG = 0x80
private const val GIF_COLOR_TABLE_SIZE_MASK = 0x07
private const val GIF_RGB_TRIPLE_BYTES = 3
private const val GIF_IMAGE_DESCRIPTOR_TAG = 0x2C
private const val GIF_EXTENSION_TAG = 0x21
private const val GIF_TRAILER_TAG = 0x3B
private const val GIF_DESCRIPTOR_WIDTH_OFFSET = 4
private const val GIF_DESCRIPTOR_HEIGHT_OFFSET = 6
private const val GIF_DESCRIPTOR_PACKED_OFFSET = 8
private const val GIF_DESCRIPTOR_BODY_BYTES = 9
private const val GIF_RGBA_BYTES_PER_PIXEL = 4L
private const val GIF_BYTE_MASK = 0xFF

internal fun isPng(bytes: ByteArray): Boolean = bytes.size >= PNG_IHDR_END &&
    bytes[0] == PNG_SIG_0 &&
    bytes[1] == 'P'.code.toByte() &&
    bytes[THIRD_BYTE_OFFSET] == 'N'.code.toByte() &&
    bytes[FOURTH_BYTE_OFFSET] == 'G'.code.toByte()

internal fun readPng(bytes: ByteArray): ImagePixelSize? {
    if (!imageAsciiEquals(bytes, PNG_IHDR_TYPE_OFFSET, "IHDR")) return null
    return ImagePixelSize(
        width = imageU32be(bytes, PNG_WIDTH_OFFSET),
        height = imageU32be(bytes, PNG_HEIGHT_OFFSET),
    )
}

internal fun isGif(bytes: ByteArray): Boolean = bytes.size >= GIF_HEADER_END &&
    bytes[0] == 'G'.code.toByte() &&
    bytes[1] == 'I'.code.toByte() &&
    bytes[THIRD_BYTE_OFFSET] == 'F'.code.toByte()

internal fun readGif(bytes: ByteArray): ImagePixelSize? {
    if (bytes.size < GIF_HEADER_END) return null
    val logicalWidth = imageU16le(bytes, GIF_WIDTH_OFFSET)
    val logicalHeight = imageU16le(bytes, GIF_HEIGHT_OFFSET)
    if (!ImageDimensionReader.isWithinSourcePixelLimits(logicalWidth, logicalHeight)) return null
    if (bytes.size < GIF_LSD_END) return ImagePixelSize(logicalWidth, logicalHeight)

    val state = GifScanState(logicalWidth = logicalWidth, logicalHeight = logicalHeight)
    var offset = GIF_LSD_END + gifColorTableBytes(bytes[GIF_PACKED_OFFSET].toInt() and GIF_BYTE_MASK)
    while (offset in 0 until bytes.size) {
        val next = stepGifBlock(bytes, offset, state) ?: return null
        offset = next
    }
    return ImagePixelSize(logicalWidth, logicalHeight)
}

private class GifScanState(
    val logicalWidth: Int,
    val logicalHeight: Int,
    var frameCount: Int = 0,
    var cumulativeBytes: Long = 0L,
)

private fun stepGifBlock(bytes: ByteArray, offset: Int, state: GifScanState): Int? =
    when (bytes[offset].toInt() and GIF_BYTE_MASK) {
        GIF_TRAILER_TAG -> bytes.size
        GIF_EXTENSION_TAG -> {
            if (offset + 2 > bytes.size) bytes.size else skipGifSubBlocks(bytes, offset + 2) ?: bytes.size
        }
        GIF_IMAGE_DESCRIPTOR_TAG -> stepGifImageDescriptor(bytes, offset + 1, state)
        else -> null
    }

private fun stepGifImageDescriptor(bytes: ByteArray, descriptorStart: Int, state: GifScanState): Int? {
    if (descriptorStart + GIF_DESCRIPTOR_BODY_BYTES > bytes.size) return bytes.size
    val frameWidth = imageU16le(bytes, descriptorStart + GIF_DESCRIPTOR_WIDTH_OFFSET)
    val frameHeight = imageU16le(bytes, descriptorStart + GIF_DESCRIPTOR_HEIGHT_OFFSET)
    if (!ImageDimensionReader.isWithinSourcePixelLimits(frameWidth, frameHeight)) return null

    state.frameCount += 1
    if (state.frameCount > ImageDimensionReader.MAX_GIF_FRAME_COUNT) return null
    val effectiveW = maxOf(state.logicalWidth, frameWidth).toLong()
    val effectiveH = maxOf(state.logicalHeight, frameHeight).toLong()
    state.cumulativeBytes += effectiveW * effectiveH * GIF_RGBA_BYTES_PER_PIXEL
    if (state.frameCount > 1 && state.cumulativeBytes > ImageDimensionReader.MAX_GIF_DECODED_BYTES) return null

    val localPacked = bytes[descriptorStart + GIF_DESCRIPTOR_PACKED_OFFSET].toInt() and GIF_BYTE_MASK
    val lzwMinCodeOffset = descriptorStart + GIF_DESCRIPTOR_BODY_BYTES + gifColorTableBytes(localPacked)
    if (lzwMinCodeOffset >= bytes.size) return bytes.size
    return skipGifSubBlocks(bytes, lzwMinCodeOffset + 1) ?: bytes.size
}

private fun gifColorTableBytes(packed: Int): Int {
    if ((packed and GIF_COLOR_TABLE_FLAG) == 0) return 0
    val entryCount = 1 shl ((packed and GIF_COLOR_TABLE_SIZE_MASK) + 1)
    return entryCount * GIF_RGB_TRIPLE_BYTES
}

private fun skipGifSubBlocks(bytes: ByteArray, startOffset: Int): Int? {
    var offset = startOffset
    while (offset < bytes.size) {
        val blockSize = bytes[offset].toInt() and GIF_BYTE_MASK
        offset += 1
        if (blockSize == 0) return offset
        offset += blockSize
    }
    return null
}

enum class PreviewLoadState {
    IDLE,
    LOADING,
    LOADED,
    NO_PREVIEW,
    DISABLED,
    MALWARE_WARNING,
}

internal class ProcessIsolation<T>(private val empty: () -> T) {
    private val processStorage = empty()

    internal var isolatedStorage: T? = null

    val storage: T
        get() = isolatedStorage ?: processStorage

    fun withIsolatedStorage(block: () -> Unit) {
        val previous = isolatedStorage
        isolatedStorage = empty()
        try {
            block()
        } finally {
            isolatedStorage = previous
        }
    }

    suspend fun <R> withIsolatedStorageSuspending(block: suspend () -> R): R {
        val previous = isolatedStorage
        isolatedStorage = empty()
        try {
            return block()
        } finally {
            isolatedStorage = previous
        }
    }
}

data class ReadStateCounts(val unreadCount: Int, val unreadMentionCount: Int) {
    fun after(isRead: Boolean): ReadStateCounts = if (isRead) {
        ReadStateCounts(unreadCount = 0, unreadMentionCount = 0)
    } else {
        ReadStateCounts(
            unreadCount = maxOf(unreadCount, REMINDER_UNREAD_COUNT),
            unreadMentionCount = unreadMentionCount,
        )
    }

    companion object {
        const val REMINDER_UNREAD_COUNT = 1
    }
}
