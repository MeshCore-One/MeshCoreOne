package one.meshcore.android

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import one.meshcore.model.Uuid
import one.meshcore.notification.ConversationKey
import one.meshcore.core.resources.R as CoreR

internal fun AndroidNotificationHost.tapIntent(key: ConversationKey, scrollToMessageID: Uuid? = null): PendingIntent {
    val requestKey = if (scrollToMessageID != null) {
        NotificationRequestKey.ReactionTap(key, scrollToMessageID)
    } else {
        NotificationRequestKey.Tap(key)
    }
    val intent = Intent(context, NotificationTapActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK
        applyRequestIdentity(requestKey)
        putExtra(NotificationActionReceiver.EXTRA_CONVERSATION_KEY, key.value)
        scrollToMessageID?.let { putExtra(NotificationActionReceiver.EXTRA_MESSAGE_ID, it.value) }
    }
    return PendingIntent.getActivity(
        context,
        requestCodeFor(requestKey),
        intent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

internal fun AndroidNotificationHost.contactDetailIntent(contactID: Uuid): PendingIntent {
    val requestKey = NotificationRequestKey.ContactDetail(contactID)
    val intent = Intent(context, NotificationTapActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK
        applyRequestIdentity(requestKey)
        putExtra(NotificationActionReceiver.EXTRA_CONTACT_ID, contactID.value)
    }
    return PendingIntent.getActivity(
        context,
        requestCodeFor(requestKey),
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
    val requestKey = NotificationRequestKey.Reply(key, isRetry)
    val pending = PendingIntent.getBroadcast(
        context,
        requestCodeFor(requestKey),
        actionIntent(NotificationActionReceiver.ACTION_REPLY, requestKey, key, messageID),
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
    val requestKey = NotificationRequestKey.MarkRead(key, isRetry)
    val pending = PendingIntent.getBroadcast(
        context,
        requestCodeFor(requestKey),
        actionIntent(NotificationActionReceiver.ACTION_MARK_READ, requestKey, key, messageID),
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
    requestKey: NotificationRequestKey,
    key: ConversationKey,
    messageID: Uuid?,
): Intent = Intent(context, NotificationActionReceiver::class.java).apply {
    this.action = action
    applyRequestIdentity(requestKey)
    putExtra(NotificationActionReceiver.EXTRA_CONVERSATION_KEY, key.value)
    messageID?.let { putExtra(NotificationActionReceiver.EXTRA_MESSAGE_ID, it.value) }
}

private fun Intent.applyRequestIdentity(requestKey: NotificationRequestKey) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        identifier = requestKey.stableKey
    } else {
        data = Uri.Builder()
            .scheme(NOTIFICATION_INTENT_SCHEME)
            .authority(NOTIFICATION_INTENT_AUTHORITY)
            .appendPath(requestKey.stableKey)
            .build()
    }
}

private const val NOTIFICATION_INTENT_SCHEME = "mc1-notification"
private const val NOTIFICATION_INTENT_AUTHORITY = "request"
