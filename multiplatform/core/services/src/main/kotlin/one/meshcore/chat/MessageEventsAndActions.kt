package one.meshcore.chat

import androidx.compose.runtime.Immutable
import one.meshcore.backup.MessageDto
import one.meshcore.backup.ReactionStatus
import one.meshcore.backup.ReactionSummary
import one.meshcore.chat.reactions.ReactionParser
import one.meshcore.chat.reactions.channelReactionTarget
import one.meshcore.chat.text.FormattedText
import one.meshcore.model.MessageStatus
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid

data class ResolvedContact(
    val id: Uuid,
    val displayName: String,
    val isBlocked: Boolean,
    val isMuted: Boolean,
    val textRulesId: Uuid? = null,
    val radioID: Uuid? = null,
)

data class ResolvedChannel(
    val id: Uuid,
    val radioID: Uuid,
    val name: String,
    val notificationLevel: NotificationLevel,
    val slotIndex: Int? = null,
    val textRulesId: Uuid? = null,
)

enum class MessageAction {
    REPLY,
    SEND_DM,
    COPY,
    TRANSLATE,
    SEND_AGAIN,
    BLOCK_SENDER,
    DELETE,
}

@Immutable
data class MessageActionAvailability(
    val canReply: Boolean,
    val canCopy: Boolean,
    val canSendAgain: Boolean,
    val canBlockSender: Boolean,
    val canSendDM: Boolean,
    val canShowRepeatDetails: Boolean,
    val canViewPath: Boolean,
    val canDelete: Boolean,
    val canShowIncomingPaths: Boolean = false,
    val canReact: Boolean = true,
) {
    val primaryActions: List<MessageAction>
        get() = buildList {
            if (canReply) add(MessageAction.REPLY)
            if (canSendDM) add(MessageAction.SEND_DM)
            add(MessageAction.COPY)
            add(MessageAction.TRANSLATE)
            if (canSendAgain) add(MessageAction.SEND_AGAIN)
        }

    val destructiveActions: List<MessageAction>
        get() = buildList {
            if (canBlockSender) add(MessageAction.BLOCK_SENDER)
            if (canDelete) add(MessageAction.DELETE)
        }

    companion object {
        fun of(message: MessageDto): MessageActionAvailability {
            val outgoing = message.isOutgoing
            val hasChannelSender =
                message.isChannelMessage && !outgoing && message.senderNodeName != null
            return MessageActionAvailability(
                canReply = !outgoing,
                canCopy = true,
                canSendAgain = outgoing,
                canBlockSender = hasChannelSender,
                canSendDM = hasChannelSender,
                canShowRepeatDetails = outgoing && message.heardRepeats > 0,
                canViewPath = !outgoing &&
                    message.isFloodRouted &&
                    message.pathNodes?.isNotEmpty() == true,
                canDelete = true,
                canShowIncomingPaths = !outgoing && message.heardRepeats > 0,
                canReact = !message.isChannelMessage ||
                    outgoing ||
                    message.channelReactionTarget(localNodeName = null) != null,
            )
        }
    }

    val showsPathArrivals: Boolean
        get() = canViewPath || canShowIncomingPaths || canShowRepeatDetails
}

fun messageActionsAvailability(baked: MessageActionAvailability, fetched: MessageDto?): MessageActionAvailability {
    val live = fetched?.let { MessageActionAvailability.of(it) } ?: return baked
    return live.copy(
        canViewPath = live.canViewPath || baked.canViewPath,
        canShowIncomingPaths = live.canShowIncomingPaths || baked.canShowIncomingPaths,
        canShowRepeatDetails = live.canShowRepeatDetails || baked.canShowRepeatDetails,
    )
}

sealed interface MessageStatusEvent {
    data class StatusResolved(
        val messageID: Uuid,
        val status: MessageStatus,
        val roundTripTime: Long? = null,
        val timestampUpdated: Boolean = false,
    ) : MessageStatusEvent

    data class Resent(val messageID: Uuid) : MessageStatusEvent

    data class Retrying(val messageID: Uuid, val attempt: Int, val maxAttempts: Int) : MessageStatusEvent

    data class RoutingChanged(val contactID: Uuid, val isFlood: Boolean) : MessageStatusEvent

    data class Failed(val messageID: Uuid) : MessageStatusEvent

    data class HeardRepeatRecorded(val messageID: Uuid, val count: Int) : MessageStatusEvent

    data class ReactionCommitted(
        val messageID: Uuid,
        val summary: String,
        val entries: List<ReactionSummary> = ReactionParser.parseSummaryEntries(summary),
    ) : MessageStatusEvent

    data class ReactionStatusResolved(
        val reactionID: Uuid,
        val messageID: Uuid,
        val status: ReactionStatus,
        val summary: String?,
        val entries: List<ReactionSummary> = ReactionParser.parseSummaryEntries(summary),
        val contactID: Uuid? = null,
        val channelID: Uuid? = null,
    ) : MessageStatusEvent

    data class ReactionDeleted(
        val reactionID: Uuid,
        val messageID: Uuid,
        val summary: String?,
        val entries: List<ReactionSummary> = ReactionParser.parseSummaryEntries(summary),
        val contactID: Uuid? = null,
        val channelID: Uuid? = null,
    ) : MessageStatusEvent

    data class MessagesRegionUpdated(val messageIDs: List<Uuid>) : MessageStatusEvent
}

fun MessageStatusEvent.shouldRefreshFailedSendIndicators(hasFailedSendBadges: Boolean = false): Boolean =
    this is MessageStatusEvent.Failed ||
        this is MessageStatusEvent.Resent ||
        (this is MessageStatusEvent.StatusResolved && hasFailedSendBadges) ||
        (this is MessageStatusEvent.ReactionStatusResolved && (status.isFailed || hasFailedSendBadges)) ||
        this is MessageStatusEvent.ReactionDeleted

@Immutable
data class MessageTextPayload(
    val raw: String,
    val formattedText: FormattedText?,
    val baseColor: BaseColorSlot,
    val isOutgoing: Boolean,
    val currentUserName: String,
)

data class MessageWindow(val messages: List<MessageDto>, val hasMore: Boolean)

sealed interface IncomingMessageEvent {
    data class DirectMessageReceived(val message: MessageDto, val contactID: Uuid) : IncomingMessageEvent

    data class ChannelMessageReceived(val message: MessageDto, val channelID: Uuid) : IncomingMessageEvent
}
