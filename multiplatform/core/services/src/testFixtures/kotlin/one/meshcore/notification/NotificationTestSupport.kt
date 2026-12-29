package one.meshcore.notification

import one.meshcore.chat.ResolvedChannel
import one.meshcore.chat.ResolvedContact
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid

object NotificationFixtures {
    val RADIO: Uuid = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
    val CONTACT: Uuid = Uuid.normalized("BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB")
    val CHANNEL: Uuid = Uuid.normalized("CCCCCCCC-CCCC-CCCC-CCCC-CCCCCCCCCCCC")
    const val NOW_SECONDS: Double = 1_700_000_000.0

    fun contact(
        id: Uuid = CONTACT,
        displayName: String = "Alice",
        isBlocked: Boolean = false,
        isMuted: Boolean = false,
    ): ResolvedContact = ResolvedContact(id = id, displayName = displayName, isBlocked = isBlocked, isMuted = isMuted)

    fun channel(
        id: Uuid = CHANNEL,
        name: String = "General",
        level: NotificationLevel = NotificationLevel.ALL,
        slotIndex: Int? = 0,
    ): ResolvedChannel = ResolvedChannel(
        id = id,
        radioID = RADIO,
        name = name,
        notificationLevel = level,
        slotIndex = slotIndex,
    )
}

class RecordingPoster : PlatformNotificationPoster {
    val directPosts = mutableListOf<DirectMessageNotification>()
    val channelPosts = mutableListOf<ChannelMessageNotification>()
    val lowBatteryPosts = mutableListOf<LowBatteryNotification>()
    val reactionPosts = mutableListOf<ReactionNotification>()
    val roomPosts = mutableListOf<RoomMessageNotification>()
    val newContactPosts = mutableListOf<NewContactNotification>()
    val quickReplyFailedPosts = mutableListOf<QuickReplyFailedNotification>()
    var lowBatteryPostResult: Boolean = true
    val badges = mutableListOf<Int>()
    val clearedContacts = mutableListOf<Uuid>()
    val clearedChannels = mutableListOf<Pair<Uuid, Uuid>>()
    val clearedRooms = mutableListOf<Uuid>()
    val removedShortcuts = mutableListOf<List<ConversationKey>>()

    override suspend fun postDirect(notification: DirectMessageNotification) {
        directPosts += notification
    }

    override suspend fun postChannel(notification: ChannelMessageNotification) {
        channelPosts += notification
    }

    override suspend fun postLowBattery(notification: LowBatteryNotification): Boolean {
        if (!lowBatteryPostResult) return false
        lowBatteryPosts += notification
        return true
    }

    override suspend fun postReaction(notification: ReactionNotification) {
        reactionPosts += notification
    }

    override suspend fun postRoom(notification: RoomMessageNotification) {
        roomPosts += notification
    }

    override suspend fun postNewContact(notification: NewContactNotification) {
        newContactPosts += notification
    }

    override suspend fun postQuickReplyFailed(notification: QuickReplyFailedNotification) {
        quickReplyFailedPosts += notification
    }

    override suspend fun setBadge(count: Int) {
        badges += count
    }

    override suspend fun removeDeliveredForContact(contactID: Uuid) {
        clearedContacts += contactID
    }

    override suspend fun removeDeliveredForChannel(radioID: Uuid, channelID: Uuid) {
        clearedChannels += radioID to channelID
    }

    override suspend fun removeDeliveredForRoom(sessionID: Uuid) {
        clearedRooms += sessionID
    }

    override suspend fun removeConversationShortcuts(keys: List<ConversationKey>) {
        removedShortcuts += keys
    }
}

class FixedPreferences(private val snapshot: NotificationPreferencesSnapshot) : NotificationPreferencesProvider {
    override suspend fun snapshot(): NotificationPreferencesSnapshot = snapshot
}
