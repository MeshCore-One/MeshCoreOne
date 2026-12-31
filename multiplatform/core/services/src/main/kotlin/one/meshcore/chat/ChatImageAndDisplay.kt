package one.meshcore.chat

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageContent
import one.meshcore.backup.MessageDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.chat.text.MessageTextLinkifier
import one.meshcore.chat.text.channelSenderNamesMatch
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.mecp.MECPCatalog
import one.meshcore.mecp.deviceMecpLanguage
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.model.ChannelFloodScope
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.notification.UnreadCounts
import java.io.File
import kotlin.math.abs

fun sortedByLastMessage(items: List<Conversation>): List<Conversation> =
    items.sortedByDescending { it.lastMessageDate ?: Double.NEGATIVE_INFINITY }

val ChannelDto.hasSecret: Boolean get() = secret.any { it.toInt() != 0 }

private const val DEFAULT_MESH_SEQ_PREVIEW_LABEL = "Music sequence"

fun renderConversationPreviewText(
    rawText: String,
    meshSeqPreviewLabel: () -> String = { DEFAULT_MESH_SEQ_PREVIEW_LABEL },
    mcoImagePreviewLabel: () -> String,
): String {
    if (MCOImageCodec.isMCOImageText(rawText)) return mcoImagePreviewLabel()
    if (rawText.contains(MeshSeqCodec.TEXT_PREFIX)) {
        MeshSeqCodec.fastDisplaySummaryText(rawText, fallbackTitle = meshSeqPreviewLabel())?.let { return it }
    }
    val shown = MECPCatalog.displayText(rawText, deviceMecpLanguage())
    return MessageTextLinkifier.linkify(shown, currentUserName = null).formatted.displayString
}

fun renderConversationPreviewText(
    content: MessageContent,
    meshSeqPreviewLabel: () -> String = { DEFAULT_MESH_SEQ_PREVIEW_LABEL },
    mcoImagePreviewLabel: () -> String,
): String = when (content) {
    is MessageContent.McoImageBytes -> mcoImagePreviewLabel()
    is MessageContent.MeshSeqBytes ->
        MeshSeqCodec.fastDisplaySummaryBytes(content.bytes, fallbackTitle = meshSeqPreviewLabel())
            ?: meshSeqPreviewLabel()
    is MessageContent.Text -> if (content.hasInlineMedia) {
        renderConversationPreviewText(
            rawText = content.text,
            meshSeqPreviewLabel = meshSeqPreviewLabel,
            mcoImagePreviewLabel = mcoImagePreviewLabel,
        )
    } else {
        val shown = MECPCatalog.displayText(content.text, deviceMecpLanguage())
        MessageTextLinkifier.linkify(shown, currentUserName = null).formatted.displayString
    }
}

fun renderConversationPreviewText(
    message: MessageDto,
    meshSeqPreviewLabel: () -> String = { DEFAULT_MESH_SEQ_PREVIEW_LABEL },
    mcoImagePreviewLabel: () -> String,
): String = renderConversationPreviewText(
    content = message.resolvedContent,
    meshSeqPreviewLabel = meshSeqPreviewLabel,
    mcoImagePreviewLabel = mcoImagePreviewLabel,
)

data class DisplayFlags(
    val showTimestamp: Boolean,
    val showDirectionGap: Boolean,
    val showSenderName: Boolean,
    val showDayDivider: Boolean,
    val isClusterEnd: Boolean = false,
)

fun incomingClusterContinues(earlier: MessageDto, later: MessageDto): Boolean {
    val incomingChannelPair = earlier.isChannelMessage &&
        later.isChannelMessage &&
        !earlier.isOutgoing &&
        !later.isOutgoing
    val withinGroupGap = abs(later.timestamp - earlier.timestamp) <= ChatConstants.MESSAGE_GROUPING_GAP_SECONDS
    val currentName = later.senderNodeName
    val earlierName = earlier.senderNodeName
    val sameNamedSender = currentName != null &&
        earlierName != null &&
        ((currentName.isEmpty() && earlierName.isEmpty()) || channelSenderNamesMatch(currentName, earlierName))
    return incomingChannelPair && withinGroupGap && sameNamedSender
}

fun computeDisplayFlags(message: MessageDto, previous: MessageDto?, next: MessageDto? = null): DisplayFlags {
    val continuesToNext = next?.let { incomingClusterContinues(message, it) } == true
    val isClusterEnd = message.isChannelMessage && !message.isOutgoing && !continuesToNext

    if (previous == null) {
        return DisplayFlags(
            showTimestamp = true,
            showDirectionGap = false,
            showSenderName = true,
            showDayDivider = true,
            isClusterEnd = isClusterEnd,
        )
    }

    val timeGap = abs(message.timestamp - previous.timestamp)
    val dayChanged = !isSameCalendarDay(message.senderDateEpochSeconds, previous.senderDateEpochSeconds)

    val showTimestamp = timeGap > ChatConstants.MESSAGE_GROUPING_GAP_SECONDS
    val showDirectionGap = message.direction != previous.direction

    val showSenderName = when {
        message.contactID != null -> true
        message.isOutgoing -> false
        previous.isOutgoing || timeGap > ChatConstants.MESSAGE_GROUPING_GAP_SECONDS -> true
        message.senderNodeName != null && previous.senderNodeName != null ->
            !channelSenderNamesMatch(message.senderNodeName!!, previous.senderNodeName!!)
        else -> true
    }

    return DisplayFlags(
        showTimestamp = showTimestamp,
        showDirectionGap = showDirectionGap,
        showSenderName = showSenderName,
        showDayDivider = dayChanged,
        isClusterEnd = isClusterEnd,
    )
}

class FileInlineImageDimensionsPersister(private val file: File) : InlineImageDimensionsPersister {
    override fun load(): Map<String, Double> {
        if (!file.exists()) return emptyMap()
        val text = runCatching { file.readText() }.getOrNull() ?: return emptyMap()
        val decoded = runCatching { json.decodeFromString(EntryMapSerializer, text) }.getOrNull()
            ?: return emptyMap()
        return decoded.mapValues { it.value.aspect }.filterValues { it > 0.0 }
    }

    override fun save(aspects: Map<String, Double>) {
        val now = System.currentTimeMillis() / MILLIS_PER_SECOND
        val entries = aspects.mapValues { Entry(aspect = it.value, fetchedAt = now) }
        val text = runCatching { json.encodeToString(EntryMapSerializer, entries) }.getOrNull() ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    @Serializable
    private data class Entry(val aspect: Double, val fetchedAt: Double)

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
        val EntryMapSerializer = kotlinx.serialization.serializer<Map<String, Entry>>()
        const val MILLIS_PER_SECOND = 1000.0
    }
}

private const val BYTE_MASK = 0xFF
private const val BITS_PER_BYTE = 8
private const val TWO_BYTE_SHIFT = 16
private const val THREE_BYTE_SHIFT = 24
private const val THIRD_BYTE_OFFSET = 2
private const val FOURTH_BYTE_OFFSET = 3

internal fun imageAsciiEquals(bytes: ByteArray, offset: Int, expected: String): Boolean {
    if (offset + expected.length > bytes.size) return false
    return expected.indices.all { bytes[offset + it] == expected[it].code.toByte() }
}

internal fun imageU16be(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and BYTE_MASK) shl BITS_PER_BYTE) or (bytes[offset + 1].toInt() and BYTE_MASK)

internal fun imageU16le(bytes: ByteArray, offset: Int): Int = (bytes[offset].toInt() and BYTE_MASK) or
    ((bytes[offset + 1].toInt() and BYTE_MASK) shl BITS_PER_BYTE)

internal fun imageU24le(bytes: ByteArray, offset: Int): Int = (bytes[offset].toInt() and BYTE_MASK) or
    ((bytes[offset + 1].toInt() and BYTE_MASK) shl BITS_PER_BYTE) or
    ((bytes[offset + THIRD_BYTE_OFFSET].toInt() and BYTE_MASK) shl TWO_BYTE_SHIFT)

internal fun imageU32be(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and BYTE_MASK) shl THREE_BYTE_SHIFT) or
        ((bytes[offset + 1].toInt() and BYTE_MASK) shl TWO_BYTE_SHIFT) or
        ((bytes[offset + THIRD_BYTE_OFFSET].toInt() and BYTE_MASK) shl BITS_PER_BYTE) or
        (bytes[offset + FOURTH_BYTE_OFFSET].toInt() and BYTE_MASK)

internal fun imageU32le(bytes: ByteArray, offset: Int): Int = (bytes[offset].toInt() and BYTE_MASK) or
    ((bytes[offset + 1].toInt() and BYTE_MASK) shl BITS_PER_BYTE) or
    ((bytes[offset + THIRD_BYTE_OFFSET].toInt() and BYTE_MASK) shl TWO_BYTE_SHIFT) or
    ((bytes[offset + FOURTH_BYTE_OFFSET].toInt() and BYTE_MASK) shl THREE_BYTE_SHIFT)

data class ImagePixelSize(val width: Int, val height: Int)

object ImageDimensionReader {
    const val MAX_SOURCE_PIXEL_DIMENSION: Int = 16_384
    const val MAX_SOURCE_PIXEL_COUNT: Long = 64_000_000L
    const val MAX_GIF_FRAME_COUNT: Int = 120
    const val MAX_GIF_DECODED_BYTES: Long = 32L * 1024L * 1024L

    fun isWithinSourcePixelLimits(width: Int, height: Int): Boolean = width > 0 &&
        height > 0 &&
        maxOf(width, height) <= MAX_SOURCE_PIXEL_DIMENSION &&
        width.toLong() * height.toLong() <= MAX_SOURCE_PIXEL_COUNT

    fun isGifData(bytes: ByteArray): Boolean = bytes.size >= GIF_MAGIC_END &&
        bytes[0] == 'G'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[THIRD_BYTE_OFFSET] == 'F'.code.toByte() &&
        bytes[FOURTH_BYTE_OFFSET] == '8'.code.toByte()

    fun read(bytes: ByteArray): ImagePixelSize? {
        val size = when {
            isPng(bytes) -> readPng(bytes)
            isGif(bytes) -> readGif(bytes)
            isJpeg(bytes) -> readJpeg(bytes)
            isWebp(bytes) -> readWebp(bytes)
            else -> null
        }
        return size?.takeIf { isWithinSourcePixelLimits(it.width, it.height) }
    }

    private const val GIF_MAGIC_END = 4
    private const val THIRD_BYTE_OFFSET = 2
    private const val FOURTH_BYTE_OFFSET = 3
}

data class ImageReference(val cacheKey: Uuid, val role: Role) {
    enum class Role {
        INLINE,
        LINK_PREVIEW_IMAGE,
        LINK_PREVIEW_ICON,
    }
}

fun ConversationListState.recomputed(): ConversationListState {
    val directs = contacts
        .filter {
            it.typeRawValue != ContactType.REPEATER.raw &&
                it.typeRawValue != ContactType.SENSOR.raw &&
                !it.isBlocked &&
                it.id !in pendingRemovalIds
        }
        .map { Conversation.Direct(it) }
    val channelConvos = channels
        .filter { (it.name.isNotEmpty() || it.hasSecret) && it.id !in pendingRemovalIds }
        .map { Conversation.Channel(it) }
    val roomConvos = rooms
        .filter { it.id !in pendingRemovalIds }
        .map { Conversation.Room(it) }
    val all = directs + channelConvos + roomConvos

    val next = ConversationSnapshot(
        pinned = sortedByLastMessage(all.filter { it.isPinned }),
        others = sortedByLastMessage(all.filter { !it.isPinned }),
    )
    return if (next == snapshot) this else copy(snapshot = next, snapshotGeneration = snapshotGeneration + 1)
}

fun ConversationListState.reconciledPendingRemovals(): ConversationListState {
    if (pendingRemovalIds.isEmpty()) return this
    val present = (contacts.map { it.id } + channels.map { it.id } + rooms.map { it.id }).toSet()
    return copy(pendingRemovalIds = pendingRemovalIds intersect present)
}

data class ConversationListState(
    val contacts: List<ContactDto> = emptyList(),
    val channels: List<ChannelDto> = emptyList(),
    val rooms: List<RoomMembershipDto> = emptyList(),
    val retainingDirectContactIDs: Set<Uuid>? = null,
    val snapshot: ConversationSnapshot = ConversationSnapshot.EMPTY,
    val snapshotGeneration: Long = 0,
    val previews: Map<Uuid, String> = emptyMap(),
    val searchText: String = "",
    val filter: ChatFilter = ChatFilter.ALL,
    val isLoading: Boolean = false,
    val hasLoadedOnce: Boolean = false,
    val deletingIds: Set<Uuid> = emptySet(),
    val pendingRemovalIds: Set<Uuid> = emptySet(),
    val errorMessage: String? = null,
    val error: ConversationListError? = null,
    val channelDeleteFailure: ChannelDeleteFailure? = null,
    val failedSendConversationIDs: Set<Uuid> = emptySet(),
) {
    val isSearching: Boolean get() = searchText.isNotEmpty()

    fun isDeletePending(id: Uuid): Boolean = id in pendingRemovalIds || id in deletingIds
}

sealed interface ConversationListError {
    data object ReadStateSaveFailed : ConversationListError

    data object PinSaveFailed : ConversationListError

    data object NotConnectedToDelete : ConversationListError

    data object ServicesUnavailable : ConversationListError

    data object DeleteTimedOut : ConversationListError

    data class DeleteFailed(val cause: Throwable) : ConversationListError

    data class LoadFailed(val cause: Throwable) : ConversationListError

    fun resolve(messages: ChatErrorMessages): String = when (this) {
        ReadStateSaveFailed -> messages.readStateSaveFailed
        PinSaveFailed -> messages.pinSaveFailed
        NotConnectedToDelete -> messages.notConnectedToDelete
        ServicesUnavailable -> messages.servicesUnavailable
        DeleteTimedOut -> messages.deleteTimedOut
        is DeleteFailed -> messages.userFacing(cause, messages.deleteConversationFailed)
        is LoadFailed -> messages.userFacing(cause, messages.loadConversationsFailed)
    }
}

data class ChannelDeleteFailure(
    val channel: ChannelDto,
    val message: String = "",
    val error: ConversationListError? = null,
)

data class ConversationListSnapshot(
    val contacts: List<ContactDto>,
    val channels: List<ChannelDto>,
    val rooms: List<RoomMembershipDto>,
    val lastMessages: Map<Uuid, MessageDto>,
    val lastRoomMessages: Map<Uuid, RoomMessageDto>,
    val failedSendKeys: FailedSendConversationKeys,
    val totalUnreadCounts: UnreadCounts,
)

interface ConversationListStore : ConversationListWrites {
    fun observeConversationListSnapshot(radioID: Uuid): Flow<ConversationListSnapshot>? = null

    suspend fun fetchConversationListSnapshot(radioID: Uuid): ConversationListSnapshot? = null

    fun observeConversationContacts(radioID: Uuid): Flow<List<ContactDto>> = emptyFlow()

    fun observeChannels(radioID: Uuid): Flow<List<ChannelDto>> = emptyFlow()

    fun observeRoomMemberships(radioID: Uuid): Flow<List<RoomMembershipDto>> = emptyFlow()

    suspend fun fetchConversationContacts(radioID: Uuid): List<ContactDto>

    suspend fun fetchContactIDs(radioID: Uuid): Set<Uuid>

    suspend fun fetchChannels(radioID: Uuid): List<ChannelDto>

    suspend fun fetchRoomMemberships(radioID: Uuid): List<RoomMembershipDto>

    suspend fun fetchFailedSendConversationKeys(radioID: Uuid): FailedSendConversationKeys

    suspend fun fetchFailedSendConversationKeys(
        radioID: Uuid,
        channels: List<ChannelDto>?,
    ): FailedSendConversationKeys = fetchFailedSendConversationKeys(radioID)

    suspend fun fetchLastContactMessages(
        radioID: Uuid,
        contactIDs: List<Uuid>,
        limit: Int,
    ): Map<Uuid, List<MessageDto>>

    suspend fun fetchLastChannelMessages(channels: List<ChannelPreviewKey>, limit: Int): Map<Uuid, List<MessageDto>>

    suspend fun fetchChannelById(id: Uuid): ChannelDto? = null

    suspend fun searchGlobalMessages(
        radioID: Uuid,
        query: ChatSearchQuery,
        filter: ChatFilter,
        limit: Int = 50,
    ): List<GlobalMessageSearchHit> = emptyList()

    suspend fun setChannelFloodScope(channelID: Uuid, scope: ChannelFloodScope) {}
}

data class ChannelPreviewKey(val id: Uuid, val radioID: Uuid)
