package one.meshcore.android

import android.app.Notification
import android.app.PendingIntent
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.notification.ChannelMessageNotification
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.ConversationTarget
import one.meshcore.notification.DirectMessageNotification
import one.meshcore.notification.LowBatteryNotification
import one.meshcore.notification.NewContactNotification
import one.meshcore.notification.NotificationChannelKey
import one.meshcore.notification.PlatformNotificationPosts
import one.meshcore.notification.QuickReplyFailedNotification
import one.meshcore.notification.ReactionNotification
import one.meshcore.notification.RoomMessageNotification
import one.meshcore.notification.conversationKey
import one.meshcore.core.resources.R as CoreR
private data class ConversationMessageContent(
    val key: ConversationKey,
    val messageID: Uuid,
    val radioID: Uuid?,
    val channelKey: NotificationChannelKey,
    val conversationTitle: String,
    val senderKey: String,
    val senderName: String,
    val text: String,
    val summaryBody: String,
    val timestampEpochMs: Long,
    val isGroup: Boolean,
    val hasReply: Boolean,
    val playSound: Boolean,
)

private data class SummarySpec(
    val key: String,
    val title: String,
    val body: String,
    val channelId: String,
    val tap: PendingIntent,
    val smallIcon: Int = R.drawable.ic_stat_message,
    val category: String = NotificationCompat.CATEGORY_MESSAGE,
    val publicTextRes: Int = CoreR.string.settings_backup_import_preview_messages,
)

internal class AndroidNotificationPosts(private val host: AndroidNotificationHost) : PlatformNotificationPosts {
    override suspend fun postDirect(notification: DirectMessageNotification) {
        val key = ConversationKey.direct(notification.contactID)
        postConversation(
            ConversationMessageContent(
                key = key,
                messageID = notification.messageID,
                radioID = notification.radioID,
                channelKey = notification.channelKey,
                conversationTitle = notification.title,
                senderKey = "contact:${notification.contactID.value}",
                senderName = notification.title,
                text = notification.body,
                summaryBody = notification.body,
                timestampEpochMs = notification.timestampEpochMs,
                isGroup = false,
                hasReply = true,
                playSound = notification.playSound,
            ),
        )
    }

    override suspend fun postChannel(notification: ChannelMessageNotification) {
        val key = ConversationKey.channel(notification.radioID, notification.channelIndex)
        val sender = notification.senderName?.takeIf { it.isNotBlank() } ?: notification.title
        postConversation(
            ConversationMessageContent(
                key = key,
                messageID = notification.messageID,
                radioID = notification.radioID,
                channelKey = notification.channelKey,
                conversationTitle = notification.title,
                senderKey = "channel:${key.value}:$sender",
                senderName = sender,
                text = notification.messageText,
                summaryBody = notification.body,
                timestampEpochMs = notification.timestampEpochMs,
                isGroup = true,
                hasReply = true,
                playSound = notification.playSound,
            ),
        )
    }

    override suspend fun postRoom(notification: RoomMessageNotification) {
        val key = ConversationKey.room(notification.sessionID)
        val sender = notification.senderName?.takeIf { it.isNotBlank() } ?: notification.roomName
        val body = notification.senderName
            ?.let { "$it: ${notification.messageText}" }
            ?: notification.messageText
        postConversation(
            ConversationMessageContent(
                key = key,
                messageID = notification.messageID,
                radioID = notification.radioID,
                channelKey = NotificationChannelKey.MESSAGES,
                conversationTitle = notification.roomName,
                senderKey = "room:${key.value}:$sender",
                senderName = sender,
                text = notification.messageText,
                summaryBody = body,
                timestampEpochMs = notification.timestampEpochMs,
                isGroup = true,
                hasReply = false,
                playSound = notification.playSound,
            ),
        )
    }

    override suspend fun postLowBattery(notification: LowBatteryNotification): Boolean {
        val title = host.context.getString(CoreR.string.localizable_notifications_low_battery_title)
        val body = host.formattedString(
            CoreR.string.localizable_notifications_low_battery_body,
            notification.deviceName,
            notification.batteryPercentage,
        )
        val builder = NotificationCompat.Builder(host.context, MessageNotificationChannels.LOW_BATTERY_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(body)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                host.privatePublicVersion(
                    channelId = MessageNotificationChannels.LOW_BATTERY_CHANNEL_ID,
                    smallIcon = R.drawable.ic_stat_error,
                    category = NotificationCompat.CATEGORY_STATUS,
                    publicTextRes = CoreR.string.localizable_notifications_low_battery_title,
                ),
            )
            .setSmallIcon(R.drawable.ic_stat_error)
            .setColor(NOTIFICATION_ACCENT_COLOR)
            .setAutoCancel(true)
            .setSilent(!notification.playSound)
            .setContentIntent(host.openAppIntent())
        val tag = notification.radioID?.let { "$LOW_BATTERY_TAG_PREFIX${it.value}" } ?: notification.deviceName
        return withContext(host.ioDispatcher + NonCancellable) {
            host.notifySafely(tag, LOW_BATTERY_NOTIFICATION_ID, builder.build())
        }
    }

    override suspend fun postReaction(notification: ReactionNotification) {
        val body = host.formattedString(
            CoreR.string.localizable_notifications_reaction_body,
            notification.emoji,
            notification.messagePreview,
        )
        val conversation = notification.conversationKey()
        val group = conversation?.let(::reactionGroupKey) ?: REACTION_FALLBACK_GROUP
        val builder = NotificationCompat.Builder(host.context, MessageNotificationChannels.REACTIONS_CHANNEL_ID)
            .setContentTitle(notification.reactorName)
            .setContentText(body)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(host.privatePublicVersion(MessageNotificationChannels.REACTIONS_CHANNEL_ID))
            .setSmallIcon(R.drawable.ic_stat_message)
            .setColor(NOTIFICATION_ACCENT_COLOR)
            .setAutoCancel(true)
            .setSilent(!notification.playSound)
            .setGroup(group)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
        conversation?.let { builder.setContentIntent(host.tapIntent(it, notification.messageID)) }
        val tag = "reaction-${notification.messageID.value}-${notification.reactorName}-${notification.emoji}"
        host.publish {
            host.withConversationLock(group) {
                host.notifySafely(tag, REACTION_NOTIFICATION_ID, builder.build())
                if (conversation != null) {
                    host.notifySafely(
                        GROUP_SUMMARY_TAG_PREFIX + group,
                        GROUP_SUMMARY_NOTIFICATION_ID,
                        host.groupSummary(
                            SummarySpec(
                                key = group,
                                title = notification.reactorName,
                                body = body,
                                channelId = MessageNotificationChannels.REACTIONS_CHANNEL_ID,
                                tap = host.tapIntent(conversation, notification.messageID),
                            ),
                        ),
                    )
                }
            }
        }
    }

    override suspend fun postNewContact(notification: NewContactNotification) {
        val title = host.context.getString(
            when (notification.contactType) {
                ContactType.CHAT -> CoreR.string.localizable_notifications_discovery_contact
                ContactType.REPEATER -> CoreR.string.localizable_notifications_discovery_repeater
                ContactType.ROOM -> CoreR.string.localizable_notifications_discovery_room
                ContactType.SENSOR -> CoreR.string.localizable_notifications_discovery_sensor
            },
        )
        val body = notification.contactName?.takeIf { it.isNotEmpty() }
            ?: host.context.getString(CoreR.string.localizable_notifications_discovery_unknown_contact)
        val tap = host.contactDetailIntent(notification.contactID)
        val builder = NotificationCompat.Builder(host.context, MessageNotificationChannels.DISCOVERY_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(body)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                host.privatePublicVersion(
                    channelId = MessageNotificationChannels.DISCOVERY_CHANNEL_ID,
                    smallIcon = R.drawable.ic_stat_meshcore,
                    category = NotificationCompat.CATEGORY_STATUS,
                    publicTextRes = CoreR.string.android_notification_channel_discovery,
                ),
            )
            .setSmallIcon(R.drawable.ic_stat_meshcore)
            .setColor(NOTIFICATION_ACCENT_COLOR)
            .setAutoCancel(true)
            .setSilent(!notification.playSound)
            .setGroup(DISCOVERY_GROUP)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setContentIntent(tap)
        host.publish {
            host.withConversationLock(DISCOVERY_GROUP) {
                host.notifySafely(notification.contactID.value, NEW_CONTACT_NOTIFICATION_ID, builder.build())
                host.notifySafely(
                    GROUP_SUMMARY_TAG_PREFIX + DISCOVERY_GROUP,
                    GROUP_SUMMARY_NOTIFICATION_ID,
                    host.groupSummary(
                        SummarySpec(
                            key = DISCOVERY_GROUP,
                            title = title,
                            body = body,
                            channelId = MessageNotificationChannels.DISCOVERY_CHANNEL_ID,
                            tap = tap,
                            smallIcon = R.drawable.ic_stat_meshcore,
                            category = NotificationCompat.CATEGORY_STATUS,
                            publicTextRes = CoreR.string.android_notification_channel_discovery,
                        ),
                    ),
                )
            }
        }
    }

    override suspend fun postQuickReplyFailed(notification: QuickReplyFailedNotification) {
        val title = host.context.getString(CoreR.string.localizable_notifications_quick_reply_failed_title)
        val body = host.formattedString(
            CoreR.string.localizable_notifications_quick_reply_failed_body,
            notification.conversationName,
        )
        val channelId = MessageNotificationChannels.channelId(NotificationChannelKey.MESSAGES)
        val key = notification.conversationKey
        val builder = NotificationCompat.Builder(host.context, channelId)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(host.privatePublicVersion(channelId))
            .setSmallIcon(R.drawable.ic_stat_error)
            .setColor(NOTIFICATION_ACCENT_COLOR)
            .setAutoCancel(true)
            .setContentIntent(host.tapIntent(key))
        when (key.target()) {
            is ConversationTarget.Direct, is ConversationTarget.Channel -> {
                builder.addAction(host.replyAction(key, isRetry = true))
                builder.addAction(host.markReadAction(key, isRetry = true))
            }
            is ConversationTarget.Room, null -> Unit
        }
        host.publish {
            host.notifySafely(
                NotificationActionReceiver.quickReplyFailedTag(key),
                NotificationActionReceiver.QUICK_REPLY_FAILED_NOTIFICATION_ID,
                builder.build(),
            )
        }
    }

    internal suspend fun clearReplySpinner(key: ConversationKey) {
        host.publish {
            host.withConversationLock(key.value) {
                val existing = host.activeNotification(
                    key.value,
                    NotificationActionReceiver.MESSAGE_NOTIFICATION_ID,
                ) ?: return@withConversationLock
                val rebuilt = NotificationCompat.Builder(host.context, existing.notification)
                    .setOnlyAlertOnce(true)
                    .setRemoteInputHistory(null)
                    .build()
                host.notifySafely(key.value, NotificationActionReceiver.MESSAGE_NOTIFICATION_ID, rebuilt)
            }
        }
    }

    internal suspend fun appendOutgoingReply(key: ConversationKey, replyText: String) {
        host.publish {
            host.withConversationLock(key.value) {
                val existing = host.activeNotification(
                    key.value,
                    NotificationActionReceiver.MESSAGE_NOTIFICATION_ID,
                ) ?: return@withConversationLock
                val extracted = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(
                    existing.notification,
                )
                val builder = NotificationCompat.Builder(host.context, existing.notification)
                    .setOnlyAlertOnce(true)
                    .setRemoteInputHistory(null)
                if (extracted != null) {
                    val localUser = localUserPerson()
                    val updated = NotificationCompat.MessagingStyle(localUser)
                        .setGroupConversation(extracted.isGroupConversation)
                    extracted.conversationTitle?.let { updated.setConversationTitle(it) }
                    extracted.messages.takeLast(MAX_MESSAGING_STYLE_MESSAGES - 1).forEach { msg ->
                        updated.addMessage(msg)
                    }
                    updated.addMessage(replyText, System.currentTimeMillis(), localUser)
                    builder.setStyle(updated)
                }
                host.notifySafely(key.value, NotificationActionReceiver.MESSAGE_NOTIFICATION_ID, builder.build())
            }
        }
    }

    private suspend fun postConversation(content: ConversationMessageContent) {
        val channelId = MessageNotificationChannels.channelId(content.channelKey)
        val localUser = localUserPerson()
        val timestamp = content.timestampEpochMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        val reply = if (content.hasReply) host.replyAction(content.key, content.messageID) else null
        val markRead = host.markReadAction(content.key, content.messageID)

        host.publish {
            val senderAvatar = createConversationAvatarIcon(
                displayName = content.senderName,
                colorKey = if (content.isGroup) content.senderKey else content.key.value,
            )
            val senderPerson = Person.Builder()
                .setKey(content.senderKey)
                .setName(content.senderName)
                .setIcon(senderAvatar)
                .build()
            host.withConversationLock(content.key.value) {
                host.shortcutCoordinator.pushConversationShortcut(
                    conversationKey = content.key.value,
                    displayName = content.conversationTitle,
                    isGroup = content.isGroup,
                    radioID = content.radioID,
                )
                val existing = host.activeNotification(
                    content.key.value,
                    NotificationActionReceiver.MESSAGE_NOTIFICATION_ID,
                )?.notification
                val priorMessages = existing
                    ?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it) }
                    ?.messages
                    .orEmpty()
                    .takeLast(MAX_MESSAGING_STYLE_MESSAGES - 1)

                val style = NotificationCompat.MessagingStyle(localUser)
                    .setGroupConversation(content.isGroup)
                if (content.isGroup) {
                    style.setConversationTitle(content.conversationTitle)
                }
                priorMessages.forEach { msg -> style.addMessage(msg) }
                style.addMessage(content.text, timestamp, senderPerson)

                val builder = NotificationCompat.Builder(host.context, channelId)
                    .setContentTitle(content.conversationTitle)
                    .setContentText(content.summaryBody)
                    .setStyle(style)
                    .setWhen(timestamp)
                    .setShowWhen(true)
                    .setShortcutId(content.key.value)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setPublicVersion(host.privatePublicVersion(channelId))
                    .setSmallIcon(R.drawable.ic_stat_message)
                    .setColor(NOTIFICATION_ACCENT_COLOR)
                    .setAutoCancel(true)
                    .setSilent(!content.playSound)
                    .setGroup(content.key.value)
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_ALL)
                    .setContentIntent(host.tapIntent(content.key))
                reply?.let { builder.addAction(it) }
                builder.addAction(markRead)
                host.notifySafely(
                    content.key.value,
                    NotificationActionReceiver.MESSAGE_NOTIFICATION_ID,
                    builder.build(),
                )
            }
        }
    }

    private fun localUserPerson(): Person = Person.Builder()
        .setKey(LOCAL_USER_KEY)
        .setName(host.context.getString(CoreR.string.chats_path_receiver_you))
        .build()
}

private fun AndroidNotificationHost.privatePublicVersion(
    channelId: String,
    smallIcon: Int = R.drawable.ic_stat_message,
    category: String = NotificationCompat.CATEGORY_MESSAGE,
    publicTextRes: Int = CoreR.string.settings_backup_import_preview_messages,
): Notification = NotificationCompat.Builder(context, channelId)
    .setContentTitle(context.getString(R.string.app_name))
    .setContentText(context.getString(publicTextRes))
    .setSmallIcon(smallIcon)
    .setColor(NOTIFICATION_ACCENT_COLOR)
    .setCategory(category)
    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
    .build()

private fun AndroidNotificationHost.groupSummary(summary: SummarySpec): Notification =
    NotificationCompat.Builder(context, summary.channelId)
        .setContentTitle(summary.title)
        .setContentText(summary.body)
        .setCategory(summary.category)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setPublicVersion(
            privatePublicVersion(
                channelId = summary.channelId,
                smallIcon = summary.smallIcon,
                category = summary.category,
                publicTextRes = summary.publicTextRes,
            ),
        )
        .setSmallIcon(summary.smallIcon)
        .setColor(NOTIFICATION_ACCENT_COLOR)
        .setGroup(summary.key)
        .setGroupSummary(true)
        .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
        .setAutoCancel(true)
        .setSilent(true)
        .setContentIntent(summary.tap)
        .build()

private fun AndroidNotificationHost.formattedString(resource: Int, vararg args: Any): String =
    if (args.isEmpty()) context.getString(resource) else context.getString(resource, *args)

private const val MAX_MESSAGING_STYLE_MESSAGES = 20
private const val LOCAL_USER_KEY = "local-user"
private const val LOW_BATTERY_NOTIFICATION_ID = 2
private const val LOW_BATTERY_TAG_PREFIX = "low-battery-"
private const val REACTION_NOTIFICATION_ID = 3
private const val NEW_CONTACT_NOTIFICATION_ID = 4
private const val GROUP_SUMMARY_NOTIFICATION_ID = 6
private const val GROUP_SUMMARY_TAG_PREFIX = "group-summary-"
private const val REACTION_GROUP_PREFIX = "reaction-"
private const val REACTION_FALLBACK_GROUP = "reaction"
private const val DISCOVERY_GROUP = "discovery"

internal fun reactionGroupKey(key: ConversationKey): String = "$REACTION_GROUP_PREFIX${key.value}"
