package one.meshcore.notification

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import one.meshcore.backup.MessageContent
import one.meshcore.chat.ActiveChannel
import one.meshcore.chat.ChannelMessageNotice
import one.meshcore.chat.ResolvedContact
import one.meshcore.chat.RoomMessageNotice
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.mecp.MECPCatalog
import one.meshcore.mecp.deviceMecpLanguage
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.model.ContactType
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid

private const val BADGE_DEBOUNCE_MS = 100L
private const val UNRESOLVED_SUMMARY_INTERVAL_SECONDS = 60.0
private const val MILLIS_PER_SECOND = 1_000.0

internal fun NotificationCoordinator.applySyncNotificationSuppression(suppress: Boolean) {
    suppressingNotifications = suppress
    if (suppress) {
        startSuppressionWatchdog()
    } else {
        cancelSuppressionWatchdog()
    }
}

private fun NotificationCoordinator.startSuppressionWatchdog() {
    lateinit var job: Job
    job = scope.launch(start = CoroutineStart.LAZY) {
        try {
            SyncNotificationSuppressionWatchdog.awaitThenForceClear(
                stillSuppressing = { suppressingNotifications },
                clear = { suppressingNotifications = false },
                log = { line ->
                    diagnostic(line)
                    logger.warning(line)
                },
                timeout = suppressionWatchdogTimeout,
            )
        } finally {
            suppressionWatchdogJob.compareAndSet(job, null)
        }
    }
    suppressionWatchdogJob.getAndUpdate { job }?.cancel()
    job.start()
}

private fun NotificationCoordinator.cancelSuppressionWatchdog() {
    suppressionWatchdogJob.getAndUpdate { null }?.cancel()
}

internal suspend fun NotificationCoordinator.postDirectNotification(
    contact: ResolvedContact,
    content: MessageContent,
    messageID: Uuid,
) {
    if (!isAuthorized() || suppressingNotifications) return
    val prefs = preferences.snapshot()
    if (!prefs.contactMessagesEnabled) return
    val active = isForeground && activeConversation.activeContactID() == contact.id
    if (!NotificationGate.shouldPostDirect(contact.isMuted, active)) return
    poster?.postDirect(
        DirectMessageNotification(
            contactID = contact.id,
            messageID = messageID,
            title = contact.displayName,
            body = displayNotificationBody(content),
            playSound = prefs.soundEnabled,
            channelKey = NotificationChannelKey.MESSAGES,
            timestampEpochMs = (now() * MILLIS_PER_SECOND).toLong(),
            radioID = contact.radioID,
        ),
    )
}

internal suspend fun NotificationCoordinator.postChannelNotification(notice: ChannelMessageNotice) {
    if (!isAuthorized() || suppressingNotifications) return
    val prefs = preferences.snapshot()
    if (!prefs.channelMessagesEnabled) return
    val channel = notice.channel
    val onScreen = ActiveChannel(channel.radioID, channel.id)
    val active = isForeground && activeConversation.activeChannel() == onScreen
    if (!NotificationGate.shouldPostChannel(
            channel.notificationLevel,
            notice.hasSelfMention,
            active,
            channelResolved = true,
        )
    ) {
        return
    }
    val senderNodeName = notice.senderNodeName
    val messageText = displayNotificationBody(notice.content)
    poster?.postChannel(
        ChannelMessageNotification(
            radioID = notice.radioID,
            channelID = notice.channelID,
            messageID = notice.messageID,
            title = channel.name,
            body = formatChannelNotificationBody(senderNodeName, messageText),
            playSound = prefs.soundEnabled,
            channelKey = channelKey(channel.notificationLevel),
            senderName = senderNodeName,
            messageText = messageText,
            timestampEpochMs = (now() * MILLIS_PER_SECOND).toLong(),
        ),
    )
}

internal suspend fun NotificationCoordinator.postRoomNotification(notice: RoomMessageNotice) {
    if (notice.notificationLevel == NotificationLevel.MUTED) return
    if (notice.notificationLevel == NotificationLevel.MENTIONS_ONLY && !notice.hasSelfMention) return
    if (!isAuthorized() || suppressingNotifications) return
    if (isForeground && activeConversation.activeRoomSessionID() == notice.sessionID) return
    val prefs = preferences.snapshot()
    if (!prefs.roomMessagesEnabled) return
    poster?.postRoom(
        RoomMessageNotification(
            roomName = notice.roomName,
            sessionID = notice.sessionID,
            senderName = notice.senderName,
            messageText = displayNotificationBody(notice.text, hasInlineMedia = notice.hasInlineMedia),
            messageID = notice.messageID,
            playSound = prefs.soundEnabled,
            timestampEpochMs = (now() * MILLIS_PER_SECOND).toLong(),
            radioID = notice.radioID,
        ),
    )
}

private fun NotificationCoordinator.displayNotificationBody(content: MessageContent): String = when (content) {
    is MessageContent.McoImageBytes -> mcoImageLabel()
    is MessageContent.MeshSeqBytes ->
        MeshSeqCodec.fastDisplaySummaryBytes(content.bytes, fallbackTitle = meshSeqLabel())
            ?: meshSeqLabel()
    is MessageContent.Text -> displayNotificationBody(content.text, hasInlineMedia = content.hasInlineMedia)
}

private fun NotificationCoordinator.displayNotificationBody(rawText: String, hasInlineMedia: Boolean = true): String {
    if (hasInlineMedia) {
        if (MCOImageCodec.isMCOImageText(rawText)) return mcoImageLabel()
        if (rawText.contains(MeshSeqCodec.TEXT_PREFIX)) {
            MeshSeqCodec.fastDisplaySummaryText(rawText, fallbackTitle = meshSeqLabel())?.let { return it }
        }
    }
    return MECPCatalog.displayText(rawText, deviceMecpLanguage())
}

internal suspend fun NotificationCoordinator.recordUnresolvedSlot(
    channelIndex: Int,
    radioID: Uuid,
    senderTimestamp: Long,
) {
    logger.warning(suppressingUnresolvedChannelLine(channelIndex, radioID, senderTimestamp))
    val summary = unresolvedMutex.withLock {
        unresolvedChannelIndices += channelIndex
        val last = unresolvedLastEmit[channelIndex]
        val current = now()
        if (last == null || current - last >= UNRESOLVED_SUMMARY_INTERVAL_SECONDS) {
            unresolvedLastEmit[channelIndex] = current
            unresolvedChannelSummaryLine(unresolvedChannelIndices)
        } else {
            null
        }
    }
    if (summary != null) {
        diagnostic("Channel message on unconfigured slot $channelIndex (radio ${radioID.value}) suppressed")
        logger.warning(summary)
    }
}

internal fun NotificationCoordinator.scheduleBadgeUpdate() {
    lateinit var job: Job
    job = scope.launch(start = CoroutineStart.LAZY) {
        try {
            delay(BADGE_DEBOUNCE_MS)
            performBadgeUpdate()
        } finally {
            badgeJob.compareAndSet(job, null)
        }
    }
    badgeJob.getAndUpdate { job }?.cancel()
    job.start()
}

private fun formatChannelNotificationBody(senderNodeName: String?, messageText: String): String =
    if (senderNodeName != null) "$senderNodeName: $messageText" else messageText

private fun channelKey(level: NotificationLevel): NotificationChannelKey = when (level) {
    NotificationLevel.MENTIONS_ONLY -> NotificationChannelKey.MENTIONS
    else -> NotificationChannelKey.MESSAGES
}

private suspend fun NotificationCoordinator.performBadgeUpdate() {
    val prefs = preferences.snapshot()
    val counts = if (prefs.badgeEnabled) unreadCounts() else UnreadCounts.Zero
    val total = BadgeCalculator.compute(counts, prefs)
    badgeCountFlow.value = total
    poster?.setBadge(total)
}

enum class NotificationChannelKey { MESSAGES, MENTIONS }

data class DirectMessageNotification(
    val contactID: Uuid,
    val messageID: Uuid,
    val title: String,
    val body: String,
    val playSound: Boolean,
    val channelKey: NotificationChannelKey,
    val timestampEpochMs: Long = 0L,
    val radioID: Uuid? = null,
)

data class ChannelMessageNotification(
    val radioID: Uuid,
    val channelID: Uuid,
    val messageID: Uuid,
    val title: String,
    val body: String,
    val playSound: Boolean,
    val channelKey: NotificationChannelKey,
    val senderName: String? = null,
    val messageText: String = body,
    val timestampEpochMs: Long = 0L,
)

data class LowBatteryNotification(
    val deviceName: String,
    val batteryPercentage: Int,
    val playSound: Boolean,
    val radioID: Uuid? = null,
)

data class ReactionNotification(
    val reactorName: String,
    val emoji: String,
    val messagePreview: String,
    val messageID: Uuid,
    val contactID: Uuid?,
    val channelID: Uuid?,
    val radioID: Uuid,
    val playSound: Boolean,
)

fun ReactionNotification.conversationKey(): ConversationKey? = when {
    contactID != null -> ConversationKey.direct(contactID)
    channelID != null -> ConversationKey.channel(radioID, channelID)
    else -> null
}

data class RoomMessageNotification(
    val roomName: String,
    val sessionID: Uuid,
    val senderName: String?,
    val messageText: String,
    val messageID: Uuid,
    val playSound: Boolean,
    val timestampEpochMs: Long = 0L,
    val radioID: Uuid? = null,
)

data class NewContactNotification(
    val contactID: Uuid,
    val contactName: String?,
    val contactType: ContactType,
    val playSound: Boolean,
)

data class QuickReplyFailedNotification(val conversationKey: ConversationKey, val conversationName: String)

interface PlatformNotificationPosts {
    suspend fun postDirect(notification: DirectMessageNotification)

    suspend fun postChannel(notification: ChannelMessageNotification)

    suspend fun postLowBattery(notification: LowBatteryNotification): Boolean

    suspend fun postReaction(notification: ReactionNotification)

    suspend fun postRoom(notification: RoomMessageNotification)

    suspend fun postNewContact(notification: NewContactNotification)

    suspend fun postQuickReplyFailed(notification: QuickReplyFailedNotification)
}

interface PlatformNotificationTray {
    suspend fun setBadge(count: Int)

    suspend fun removeDeliveredForContact(contactID: Uuid)

    suspend fun removeDeliveredForChannel(radioID: Uuid, channelID: Uuid)

    suspend fun removeDeliveredForRoom(sessionID: Uuid)

    suspend fun removeConversationShortcuts(keys: List<ConversationKey>) = Unit
}

interface PlatformNotificationPoster :
    PlatformNotificationPosts,
    PlatformNotificationTray
