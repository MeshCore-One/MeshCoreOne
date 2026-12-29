package one.meshcore.android

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import one.meshcore.model.Uuid
import one.meshcore.notification.ConversationKey
import one.meshcore.core.resources.R as CoreR

internal fun AndroidNotificationHost.tapIntent(key: ConversationKey, scrollToMessageID: Uuid? = null): PendingIntent {
    val intent = Intent(context, NotificationTapActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            identifier = if (scrollToMessageID != null) {
                "tap-reaction:${key.value}:${scrollToMessageID.value}"
            } else {
                "tap:${key.value}"
            }
        }
        putExtra(NotificationActionReceiver.EXTRA_CONVERSATION_KEY, key.value)
        scrollToMessageID?.let { putExtra(NotificationActionReceiver.EXTRA_MESSAGE_ID, it.value) }
    }
    val requestKey = if (scrollToMessageID != null) {
        NotificationRequestKey.ReactionTap(key, scrollToMessageID)
    } else {
        NotificationRequestKey.Tap(key)
    }
    return PendingIntent.getActivity(
        context,
        requestCodeFor(requestKey),
        intent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

internal fun AndroidNotificationHost.contactDetailIntent(contactID: Uuid): PendingIntent {
    val intent = Intent(context, NotificationTapActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            identifier = "contact:${contactID.value}"
        }
        putExtra(NotificationActionReceiver.EXTRA_CONTACT_ID, contactID.value)
    }
    return PendingIntent.getActivity(
        context,
        requestCodeFor(NotificationRequestKey.ContactDetail(contactID)),
        intent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

internal fun AndroidNotificationHost.openAppIntent(): PendingIntent {
    val intent = Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
    }
    return PendingIntent.getActivity(
        context,
        requestCodeFor(NotificationRequestKey.OpenApp),
        intent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

internal suspend fun AndroidNotificationHost.replyAction(
    key: ConversationKey,
    messageID: Uuid? = null,
    isRetry: Boolean = false,
): NotificationCompat.Action {
    val replyTitle = context.getString(CoreR.string.localizable_notifications_action_reply)
    val placeholder = context.getString(CoreR.string.localizable_notifications_action_message_placeholder)
    val remoteInput = RemoteInput.Builder(NotificationActionReceiver.KEY_REPLY_TEXT)
        .setLabel(placeholder)
        .build()
    // Reply must be mutable so the system can inject the typed RemoteInput text into the intent.
    val pending = PendingIntent.getBroadcast(
        context,
        requestCodeFor(NotificationRequestKey.Reply(key, isRetry)),
        actionIntent(NotificationActionReceiver.ACTION_REPLY, key, messageID, isRetry),
        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    return NotificationCompat.Action.Builder(0, replyTitle, pending)
        .addRemoteInput(remoteInput)
        .setAllowGeneratedReplies(false)
        .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
        .setShowsUserInterface(false)
        .build()
}

internal suspend fun AndroidNotificationHost.markReadAction(
    key: ConversationKey,
    messageID: Uuid? = null,
    isRetry: Boolean = false,
): NotificationCompat.Action {
    val pending = PendingIntent.getBroadcast(
        context,
        requestCodeFor(NotificationRequestKey.MarkRead(key, isRetry)),
        actionIntent(NotificationActionReceiver.ACTION_MARK_READ, key, messageID, isRetry),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    val title = context.getString(CoreR.string.localizable_notifications_action_mark_as_read)
    return NotificationCompat.Action.Builder(0, title, pending)
        .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
        .setShowsUserInterface(false)
        .build()
}

private fun AndroidNotificationHost.actionIntent(
    action: String,
    key: ConversationKey,
    messageID: Uuid?,
    isRetry: Boolean = false,
): Intent = Intent(context, NotificationActionReceiver::class.java).apply {
    this.action = action
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        identifier = if (isRetry) "$action:failed:${key.value}" else "$action:${key.value}"
    }
    putExtra(NotificationActionReceiver.EXTRA_CONVERSATION_KEY, key.value)
    messageID?.let { putExtra(NotificationActionReceiver.EXTRA_MESSAGE_ID, it.value) }
}
