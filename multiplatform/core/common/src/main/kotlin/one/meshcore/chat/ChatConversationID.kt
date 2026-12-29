package one.meshcore.chat

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessagePayloadKind
import one.meshcore.chat.pathdetail.PathEncoding
import one.meshcore.contact.utf8BytePrefix
import one.meshcore.crypto.sha256
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.RouteType
import one.meshcore.model.TextType
import one.meshcore.model.Uuid

private const val ATTEMPT_MASK = 0x03
private const val ACK_CODE_BYTE_COUNT = 4
const val DIRECT_MESSAGE_ATTEMPT_LIMIT = 8
private const val BYTE_MASK = 0xFFL
private const val BITS_PER_BYTE = 8

object AckCodeBuilder {
    fun expectedAck(timestamp: Long, attempt: Int, text: String, senderPublicKey: ByteArray): ByteArray {
        require(attempt < DIRECT_MESSAGE_ATTEMPT_LIMIT) {
            "DM attempt bytes run 0...7; attempt $attempt exceeds the index range"
        }
        val textBytes = text.encodeToByteArray()
        val input = ByteArray(ACK_CODE_BYTE_COUNT + 1 + textBytes.size + senderPublicKey.size)
        var offset = 0
        for (i in 0 until ACK_CODE_BYTE_COUNT) {
            input[offset++] = ((timestamp ushr (BITS_PER_BYTE * i)) and BYTE_MASK).toByte()
        }
        input[offset++] = (attempt and ATTEMPT_MASK).toByte()
        textBytes.copyInto(input, offset)
        offset += textBytes.size
        senderPublicKey.copyInto(input, offset)
        return sha256(input).copyOf(ACK_CODE_BYTE_COUNT)
    }
}

fun ByteArray.ackCodeLeUInt32(): Long {
    var result = 0L
    val count = minOf(size, ACK_CODE_BYTE_COUNT)
    for (i in 0 until count) {
        result = result or ((this[i].toLong() and BYTE_MASK) shl (BITS_PER_BYTE * i))
    }
    return result
}

data class ChatConversationID(val radioID: Uuid, val conversation: ConversationKey) {
    sealed interface ConversationKey {
        data class Dm(val contactID: Uuid) : ConversationKey

        data class Channel(val channelID: Uuid) : ConversationKey
    }

    companion object {
        fun dm(radioID: Uuid, contactID: Uuid): ChatConversationID =
            ChatConversationID(radioID, ConversationKey.Dm(contactID))

        fun channel(radioID: Uuid, channelID: Uuid): ChatConversationID =
            ChatConversationID(radioID, ConversationKey.Channel(channelID))
    }
}

data class ComposerState(
    val text: String = "",
    val maxBytes: Int,
    val isCoolingDown: Boolean = false,
    val focusRequest: Int = 0,
    val externalBudgetCanSend: Boolean? = null,
    val suppressCharacterCount: Boolean = false,
) {
    val byteCount: Int get() = text.encodeToByteArray().size

    val isOverLimit: Boolean get() = externalBudgetCanSend?.let { !it } ?: (byteCount > maxBytes)

    val shouldShowCharacterCount: Boolean
        get() = !suppressCharacterCount && byteCount >= maxBytes - COUNTER_VISIBILITY_THRESHOLD_BYTES

    fun canSend(isReady: Boolean): Boolean =
        isReady && !isCoolingDown && text.trim().isNotEmpty() && (externalBudgetCanSend ?: !isOverLimit)

    companion object {
        const val COUNTER_VISIBILITY_THRESHOLD_BYTES = 20
    }
}

object DeduplicationKey {
    const val CHANNEL_PREFIX = "ch-"
    const val CHANNEL_MESH_SEQ_MARKER = "sq1"
}

private const val PATH_SEPARATOR_DISPLAY = " → "
private const val PATH_SEPARATOR_CLIPBOARD = ","

val MessageStatus.isPending: Boolean
    get() = this == MessageStatus.PENDING || this == MessageStatus.SENDING

val MessageStatus.hasFailed: Boolean
    get() = this == MessageStatus.FAILED

val MessageDto.isOutgoing: Boolean
    get() = direction == MessageDirection.OUTGOING

val MessageDto.isPending: Boolean
    get() = status.isPending

val MessageDto.hasFailed: Boolean
    get() = status.hasFailed

val MessageDto.senderDateEpochSeconds: Double
    get() = timestamp.toDouble()

val MessageDto.wireSentDateEpochSeconds: Double
    get() = (senderTimestamp ?: timestamp).toDouble()

// Reaction hashing uses the uncorrected senderTimestamp so sender and receiver agree.
val MessageDto.reactionTimestamp: Long
    get() = senderTimestamp ?: timestamp

val MessageDto.isFloodRouted: Boolean
    get() {
        if (channelID != null) return true
        routeType?.let { return it == RouteType.FLOOD || it == RouteType.TC_FLOOD }
        return pathLength != ChatConstants.FLOOD_PATH_SENTINEL
    }

val MessageDto.isDirectRouted: Boolean
    get() = !isFloodRouted

val MessageDto.hopCount: Int?
    get() = PathEncoding.decodePathLen(pathLength)?.hopCount

val MessageDto.pathHashSize: Int
    get() = PathEncoding.decodePathLen(pathLength)?.hashSize ?: 1

val MessageDto.pathHashSizeIfKnown: Int?
    get() = PathEncoding.decodePathLen(pathLength)?.hashSize

val MessageDto.pathHops: List<one.meshcore.chat.pathdetail.PathHop>
    get() = pathNodes?.let { PathEncoding.pathHops(it, pathHashSize) } ?: emptyList()

val MessageDto.pathNodesHex: List<String>
    get() = pathHops.map { it.hex }

val MessageDto.pathString: String
    get() = pathNodesHex.joinToString(separator = PATH_SEPARATOR_DISPLAY)

val MessageDto.pathStringForClipboard: String
    get() = pathNodesHex.joinToString(separator = PATH_SEPARATOR_CLIPBOARD)

object MessageStatusGuards {
    fun allowsUnlessDelivered(current: MessageStatus): Boolean = current != MessageStatus.DELIVERED

    fun allowsClearRetryingToSent(current: MessageStatus, onlyRetrying: Boolean = false): Boolean =
        if (onlyRetrying) current == MessageStatus.RETRYING else allowsRetryStatus(current)

    fun allowsRetryStatus(current: MessageStatus): Boolean =
        current != MessageStatus.DELIVERED && current != MessageStatus.FAILED

    fun allowsAckWrite(current: MessageStatus, incoming: MessageStatus): Boolean {
        val terminal = current == MessageStatus.DELIVERED || current == MessageStatus.FAILED
        return !(terminal && incoming != current)
    }

    fun allowsInPlaceUpdate(current: MessageStatus, incoming: MessageStatus, userInitiated: Boolean): Boolean {
        if (userInitiated) return true
        if (current == MessageStatus.DELIVERED && incoming != MessageStatus.DELIVERED) return false
        if (current == MessageStatus.FAILED && incoming == MessageStatus.PENDING) return false
        return true
    }

    fun clearsFailureSeen(current: MessageStatus, incoming: MessageStatus): Boolean =
        incoming == MessageStatus.FAILED && current != MessageStatus.FAILED

    fun failureSeenAfterWrite(current: MessageStatus, incoming: MessageStatus, previouslySeen: Boolean): Boolean =
        if (clearsFailureSeen(current, incoming)) false else previouslySeen
}

enum class NodeNameMatchKind {
    EXACT,
    FALLBACK,
    UNRESOLVED,
}

@Immutable
data class NodeNameResolution(
    val displayName: String,
    val matchKind: NodeNameMatchKind,
    val unverifiedNickname: String? = null,
) {
    val isFallback: Boolean get() = matchKind == NodeNameMatchKind.FALLBACK
}

object ChatConstants {
    const val SAME_SENDER_REORDER_WINDOW_SECONDS: Double = 5.0

    const val MESSAGE_GROUPING_GAP_SECONDS: Long = 300

    const val SEND_COOLDOWN_MS: Long = 1_000L

    const val MESSAGE_ACTIONS_DISMISSAL_MS: Long = 300

    const val TIMESTAMP_TOLERANCE_FUTURE_SECONDS: Double = 300.0

    const val TIMESTAMP_TOLERANCE_PAST_SECONDS: Double = 15_552_000.0

    const val MAX_DIRECT_MESSAGE_LENGTH_BYTES: Int = 158

    const val MAX_ROOM_POST_LENGTH_BYTES: Int = 150

    const val MAX_USABLE_NAME_BYTES: Int = 31

    const val CHANNEL_SENDER_PREFIX_SEPARATOR_UTF8_COUNT: Int = 2

    const val MAX_CHANNEL_MESSAGE_TOTAL_LENGTH_BYTES: Int = 139

    const val MAXIMUM_CHANNEL_DATA_BYTES: Int = 165

    const val RX_LOG_HEARD_REPEAT_FRAME_BUDGET: Int = 172
    const val RX_LOG_PUSH_OVERHEAD_BYTES: Int = 3
    const val PACKET_HEADER_BYTES: Int = 2
    const val TRANSPORT_CODE_BYTES: Int = 4
    const val MIN_HEARD_REPEAT_PATH_BYTES: Int = 1
    const val GROUP_CHANNEL_HASH_BYTES: Int = 1
    const val GROUP_PLAINTEXT_HEADER_BYTES: Int = 5
    const val CIPHER_MAC_SIZE: Int = 2
    const val CIPHER_BLOCK_SIZE: Int = 16
    const val MAX_FRAME_SIZE: Int = 176

    const val MIN_TIMEOUT_SECONDS: Double = 0.0

    const val ACK_GIVE_UP_WINDOW_SECONDS: Double = 30.0

    const val ACK_CHECK_INTERVAL_SECONDS: Double = 5.0

    const val ACK_TIMEOUT_MULTIPLIER: Double = 1.2

    const val PUBLIC_KEY_SIZE_BYTES: Int = 32

    const val PUBLIC_KEY_PREFIX_BYTES: Int = 6

    const val FLOOD_PATH_SENTINEL: Int = 0xFF

    const val POOL_BACKOFF_ATTEMPT_CAP: Int = 3

    const val POOL_BACKOFF_BASE_DELAY_SECONDS: Double = 0.5

    const val POOL_BACKOFF_EXPONENT_BASE: Double = 2.0

    const val POOL_BACKOFF_JITTER_MIN: Double = 0.8

    const val POOL_BACKOFF_JITTER_MAX: Double = 1.2

    fun maxChannelMessageLength(nodeNameByteCount: Int): Int =
        (MAX_CHANNEL_MESSAGE_TOTAL_LENGTH_BYTES - nodeNameByteCount - CHANNEL_SENDER_PREFIX_SEPARATOR_UTF8_COUNT)
            .coerceAtLeast(0)

    fun maxChannelMessageLength(nodeName: String?): Int {
        val nameBytes = nodeName?.utf8BytePrefix(MAX_USABLE_NAME_BYTES)?.encodeToByteArray()?.size
            ?: MAX_USABLE_NAME_BYTES
        return maxChannelMessageLength(nameBytes)
    }

    fun groupTextRxLogFrameByteCount(
        composedUTF8Count: Int,
        includesTransportCodes: Boolean,
        pathByteCount: Int,
    ): Int {
        val plaintext = GROUP_PLAINTEXT_HEADER_BYTES + composedUTF8Count
        val padded = ((plaintext + CIPHER_BLOCK_SIZE - 1) / CIPHER_BLOCK_SIZE) * CIPHER_BLOCK_SIZE
        val payload = GROUP_CHANNEL_HASH_BYTES + CIPHER_MAC_SIZE + padded
        val raw = PACKET_HEADER_BYTES +
            (if (includesTransportCodes) TRANSPORT_CODE_BYTES else 0) +
            pathByteCount +
            payload
        return RX_LOG_PUSH_OVERHEAD_BYTES + raw
    }
}

fun CoroutineScope.launchAfterMessageActionsDismiss(block: suspend () -> Unit): Job = launch {
    delay(ChatConstants.MESSAGE_ACTIONS_DISMISSAL_MS)
    block()
}

enum class PendingSendKind(val raw: Int) {
    DM(0),
    CHANNEL(1),
    ;

    companion object {
        fun fromRaw(raw: Int): PendingSendKind? = entries.firstOrNull { it.raw == raw }
    }
}

sealed interface SendEnvelope {
    val messageID: Uuid
    val isResend: Boolean
}

data class DirectMessageEnvelope(
    override val messageID: Uuid,
    val contactID: Uuid,
    override val isResend: Boolean = false,
    val isSingleAttempt: Boolean = false,
    val messageText: String? = null,
    val textType: TextType = TextType.PLAIN,
    val replyToID: Uuid? = null,
) : SendEnvelope

data class ChannelMessageEnvelope(
    override val messageID: Uuid,
    val channelID: Uuid,
    override val isResend: Boolean = false,
    val messageText: String = "",
    val messageTimestamp: Long = 0,
    val localNodeName: String? = null,
    val textType: TextType = TextType.PLAIN,
    val forceGroupText: Boolean = false,
    val payloadKind: MessagePayloadKind = MessagePayloadKind.TEXT,
    val mediaBlob: ByteArray? = null,
) : SendEnvelope {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChannelMessageEnvelope) return false
        return messageID == other.messageID &&
            channelID == other.channelID &&
            isResend == other.isResend &&
            messageText == other.messageText &&
            messageTimestamp == other.messageTimestamp &&
            localNodeName == other.localNodeName &&
            textType == other.textType &&
            forceGroupText == other.forceGroupText &&
            payloadKind == other.payloadKind &&
            mediaBlob.contentEquals(other.mediaBlob)
    }

    override fun hashCode(): Int {
        var r = messageID.hashCode()
        r = 31 * r + channelID.hashCode()
        r = 31 * r + isResend.hashCode()
        r = 31 * r + messageText.hashCode()
        r = 31 * r + messageTimestamp.hashCode()
        r = 31 * r + (localNodeName?.hashCode() ?: 0)
        r = 31 * r + textType.hashCode()
        r = 31 * r + forceGroupText.hashCode()
        r = 31 * r + payloadKind.hashCode()
        return 31 * r + mediaBlob.contentHashCode()
    }
}

// Single-table discriminated send-queue row; keep both send kinds in one table.
data class PendingSendDto(
    val id: Uuid,
    val radioID: Uuid,
    val messageID: Uuid,
    val kind: PendingSendKind,
    val sequence: Int,
    val enqueuedAtEpochSeconds: Double,
    val contactID: Uuid? = null,
    val channelID: Uuid? = null,
    val isResend: Boolean = false,
    val messageText: String = "",
    val messageTimestamp: Long = 0,
    val localNodeName: String? = null,
    val attemptCount: Int = 0,
    val nextWireAttempt: Int = 0,
    val ackCodes: List<Long>? = null,
    val ackSentAt: Double? = null,
    val ackDeadline: Double? = null,
    val isSingleAttempt: Boolean = false,
)

fun DirectMessageEnvelope.toPendingSendDto(
    id: Uuid,
    radioID: Uuid,
    sequence: Int,
    enqueuedAtEpochSeconds: Double,
    attemptCount: Int = 0,
): PendingSendDto = PendingSendDto(
    id = id,
    radioID = radioID,
    messageID = messageID,
    kind = PendingSendKind.DM,
    sequence = sequence,
    enqueuedAtEpochSeconds = enqueuedAtEpochSeconds,
    contactID = contactID,
    isResend = isResend,
    attemptCount = attemptCount,
    isSingleAttempt = isSingleAttempt,
)

fun ChannelMessageEnvelope.toPendingSendDto(
    id: Uuid,
    radioID: Uuid,
    sequence: Int,
    enqueuedAtEpochSeconds: Double,
    attemptCount: Int = 0,
): PendingSendDto = PendingSendDto(
    id = id,
    radioID = radioID,
    messageID = messageID,
    kind = PendingSendKind.CHANNEL,
    sequence = sequence,
    enqueuedAtEpochSeconds = enqueuedAtEpochSeconds,
    channelID = channelID,
    isResend = isResend,
    messageText = messageText,
    messageTimestamp = messageTimestamp,
    localNodeName = localNodeName,
    attemptCount = attemptCount,
)

fun PendingSendDto.toDirectMessageEnvelope(): DirectMessageEnvelope? {
    if (kind != PendingSendKind.DM || ackDeadline != null) return null
    val contactID = contactID ?: return null
    return DirectMessageEnvelope(
        messageID = messageID,
        contactID = contactID,
        isResend = isResend,
        isSingleAttempt = isSingleAttempt,
    )
}

fun PendingSendDto.toChannelMessageEnvelope(): ChannelMessageEnvelope? {
    if (kind != PendingSendKind.CHANNEL || ackDeadline != null) return null
    val channelID = channelID ?: return null
    return ChannelMessageEnvelope(
        messageID = messageID,
        channelID = channelID,
        isResend = isResend,
        messageText = messageText,
        messageTimestamp = messageTimestamp,
        localNodeName = localNodeName,
    )
}

fun PendingSendDto.toEnvelope(): SendEnvelope? = when (kind) {
    PendingSendKind.DM -> toDirectMessageEnvelope()
    PendingSendKind.CHANNEL -> toChannelMessageEnvelope()
}
