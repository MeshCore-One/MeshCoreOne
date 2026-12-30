package one.meshcore.chat

import one.meshcore.backup.MessageContent
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid

data class ChannelMessageNotice(
    val channel: ResolvedChannel,
    val channelID: Uuid,
    val radioID: Uuid,
    val senderNodeName: String?,
    val text: String,
    val messageID: Uuid,
    val hasSelfMention: Boolean,
    val content: MessageContent = MessageContent.Text(text, hasInlineMedia = true),
)

data class RoomMessageNotice(
    val roomName: String,
    val sessionID: Uuid,
    val senderName: String?,
    val text: String,
    val messageID: Uuid,
    val notificationLevel: NotificationLevel,
    val radioID: Uuid? = null,
    val hasSelfMention: Boolean = false,
    val hasInlineMedia: Boolean = true,
)

data class ActiveChannel(val radioID: Uuid, val channelID: Uuid)

interface ActiveConversation {
    suspend fun activeContactID(): Uuid?

    suspend fun activeChannel(): ActiveChannel?

    suspend fun activeRoomMembershipID(): Uuid? = null

    object None : ActiveConversation {
        override suspend fun activeContactID(): Uuid? = null
        override suspend fun activeChannel(): ActiveChannel? = null
        override suspend fun activeRoomMembershipID(): Uuid? = null
    }
}

interface IngestNotifier {
    suspend fun postDirectMessage(contact: ResolvedContact, text: String, messageID: Uuid, hasSelfMention: Boolean)

    suspend fun postDirectMessage(
        contact: ResolvedContact,
        content: MessageContent,
        messageID: Uuid,
        hasSelfMention: Boolean,
    ) = postDirectMessage(
        contact = contact,
        text = (content as? MessageContent.Text)?.text.orEmpty(),
        messageID = messageID,
        hasSelfMention = hasSelfMention,
    )

    suspend fun postChannelMessage(notice: ChannelMessageNotice)

    suspend fun postRoomMessage(notice: RoomMessageNotice) = Unit

    suspend fun recordUnresolvedChannel(channelIndex: Int, radioID: Uuid, senderTimestamp: Long)

    suspend fun updateBadge()

    suspend fun removeDeliveredForContact(contactID: Uuid) = Unit

    suspend fun removeConversationShortcuts(keys: List<one.meshcore.notification.ConversationKey>) = Unit

    suspend fun notifyConversationsChanged()

    fun setSyncNotificationSuppression(suppress: Boolean) = Unit
}

fun parseChannelMessage(text: String): Pair<String?, String> {
    val colon = text.indexOf(':')
    val after = if (colon > 0) text.substring(colon + 1) else ""
    return if (colon > 0 && after.isNotEmpty()) {
        text.substring(0, colon).trim() to after.trim()
    } else {
        null to text
    }
}
