package one.meshcore.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.model.Uuid
import one.meshcore.notification.ConversationKey
import one.meshcore.transport.withOptionalWakeLock
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val appGraph = (context.applicationContext as? MeshCoreApplication)?.appGraph ?: return
        val wakeLockGuard = appGraph.hostTransportCapabilities.wakeLockGuard
        if (intent.action == ACTION_SPEAK_STATUS) {
            val spoken = intent.getStringExtra(EXTRA_SPOKEN_STATUS)?.takeIf { it.isNotBlank() } ?: return
            val pending = goAsync()
            appGraph.appScope.launch(appGraph.ioDispatcher) {
                wakeLockGuard.withOptionalWakeLock(ACTION_WAKE_LOCK_TAG, ACTION_WAKE_LOCK_TIMEOUT) {
                    try {
                        withTimeoutOrNull(SPEAK_WAIT_BUDGET) {
                            suspendCancellableCoroutine<Unit> { cont ->
                                StatusQuerySpeaker.speak(context, spoken) {
                                    if (cont.isActive) cont.resume(Unit)
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                        appGraph.appLoggers.connectionLogger.warning(
                            "Notification speak action failed: ${error::class.simpleName}",
                        )
                    }
                }
            }.invokeOnCompletion { finishSafely(pending) }
            return
        }
        val action = intent.action
        if (action != ACTION_REPLY && action != ACTION_MARK_READ) return
        val key = intent.getStringExtra(EXTRA_CONVERSATION_KEY)?.let { ConversationKey(it) } ?: return
        val messageID = intent.getStringExtra(EXTRA_MESSAGE_ID)?.let { Uuid.normalized(it) }
        val notificationActions = appGraph.notificationActionsController

        val isReply = action == ACTION_REPLY
        val replyText = if (isReply) {
            RemoteInput.getResultsFromIntent(intent)
                ?.getCharSequence(KEY_REPLY_TEXT)
                ?.toString()
                ?.trim()
                .orEmpty()
        } else {
            ""
        }

        val pending = goAsync()
        if (isReply && replyText.isEmpty()) {
            // Re-posting clears the OS RemoteInput spinner when the user submits whitespace.
            appGraph.appScope.launch(appGraph.ioDispatcher) {
                wakeLockGuard.withOptionalWakeLock(ACTION_WAKE_LOCK_TAG, ACTION_WAKE_LOCK_TIMEOUT) {
                    appGraph.notificationPoster.clearReplySpinner(key)
                }
            }.invokeOnCompletion { finishSafely(pending) }
            return
        }

        val notifications = NotificationManagerCompat.from(context)
        appGraph.appScope.launch(appGraph.ioDispatcher) {
            wakeLockGuard.withOptionalWakeLock(ACTION_WAKE_LOCK_TAG, ACTION_WAKE_LOCK_TIMEOUT) {
                try {
                    when (action) {
                        ACTION_REPLY -> {
                            notifications.cancel(quickReplyFailedTag(key), QUICK_REPLY_FAILED_NOTIFICATION_ID)
                            val job = notificationActions.handleNotificationQuickReply(
                                key,
                                replyText,
                                messageID = messageID,
                            )
                            // Keep the send running on appScope; the receiver stops waiting before ANR limit.
                            withTimeoutOrNull(RECEIVER_WAIT_BUDGET) { job.join() }
                        }
                        ACTION_MARK_READ -> {
                            val job = notificationActions.handleNotificationMarkAsRead(key, messageID)
                            appGraph.notificationPoster.clearConversation(key)
                            notifications.cancel(quickReplyFailedTag(key), QUICK_REPLY_FAILED_NOTIFICATION_ID)
                            withTimeoutOrNull(RECEIVER_WAIT_BUDGET) { job.join() }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                    appGraph.appLoggers.connectionLogger.warning(
                        "Notification action $action failed: ${error::class.simpleName}",
                    )
                }
            }
        }.invokeOnCompletion { finishSafely(pending) }
    }

    private fun finishSafely(pending: PendingResult) {
        try {
            pending.finish()
        } catch (_: IllegalStateException) {
        }
    }

    companion object {
        const val ACTION_REPLY = "one.meshcore.android.action.NOTIFICATION_REPLY"
        const val ACTION_MARK_READ = "one.meshcore.android.action.NOTIFICATION_MARK_READ"
        const val ACTION_SPEAK_STATUS = "one.meshcore.android.action.SPEAK_STATUS"
        const val EXTRA_CONVERSATION_KEY = "conversation_key"
        const val EXTRA_SPOKEN_STATUS = "spoken_status"

        const val EXTRA_CONTACT_ID = "contact_id"
        const val EXTRA_MESSAGE_ID = "message_id"
        const val KEY_REPLY_TEXT = "reply_text"

        const val MESSAGE_NOTIFICATION_ID = 2001

        const val QUICK_REPLY_FAILED_NOTIFICATION_ID = 5

        const val QUICK_REPLY_FAILED_TAG_PREFIX = "quick-reply-failed-"

        fun quickReplyFailedTag(key: ConversationKey): String = QUICK_REPLY_FAILED_TAG_PREFIX + key.value

        private val RECEIVER_WAIT_BUDGET = 8.seconds
        private val SPEAK_WAIT_BUDGET = 5.seconds
        private val ACTION_WAKE_LOCK_TIMEOUT = 10.seconds
        private const val ACTION_WAKE_LOCK_TAG = "meshcore:notification-action"
    }
}
