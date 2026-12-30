package one.meshcore.android

import android.app.Notification
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.service.notification.StatusBarNotification
import androidx.activity.ComponentActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.meshcore.connection.RadioConnectionState
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.IoDispatcher
import one.meshcore.model.Uuid
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.PlatformNotificationPoster
import one.meshcore.notification.PlatformNotificationPosts
import one.meshcore.notification.PlatformNotificationTray
import one.meshcore.settings.PersistentLogger
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

@SingleIn(AppScope::class)
class AndroidNotificationPoster private constructor(
    private val host: AndroidNotificationHost,
    private val posts: AndroidNotificationPosts,
) : PlatformNotificationPoster,
    PlatformNotificationPosts by posts,
    PlatformNotificationTray by AndroidNotificationTray(host) {

    @Inject
    constructor(
        context: Context,
        @AppCoroutineScope scope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        shortcutCoordinator: DynamicShortcutCoordinator = DynamicShortcutCoordinator(context, ioDispatcher),
    ) : this(AndroidNotificationHost(context, scope, ioDispatcher, shortcutCoordinator))

    private constructor(host: AndroidNotificationHost) : this(host, AndroidNotificationPosts(host))

    internal suspend fun clearConversation(key: ConversationKey) = host.clearConversation(key)

    internal suspend fun clearReplySpinner(key: ConversationKey) = posts.clearReplySpinner(key)

    internal suspend fun appendOutgoingReply(key: ConversationKey, replyText: String) =
        posts.appendOutgoingReply(key, replyText)
}

internal class AndroidNotificationTray(private val host: AndroidNotificationHost) : PlatformNotificationTray {
    override suspend fun setBadge(count: Int) {
        // Android has no portable numeric app-icon badge; the OS badges from active notifications.
    }

    override suspend fun removeDeliveredForContact(contactID: Uuid) =
        host.clearConversation(ConversationKey.direct(contactID))

    override suspend fun removeDeliveredForChannel(radioID: Uuid, channelID: Uuid) =
        host.clearConversation(ConversationKey.channel(radioID, channelID))

    override suspend fun removeDeliveredForRoom(sessionID: Uuid) =
        host.clearConversation(ConversationKey.room(sessionID))

    override suspend fun removeConversationShortcuts(keys: List<ConversationKey>) {
        host.shortcutCoordinator.removeLongLivedShortcuts(keys.map { it.value })
    }
}

@Suppress("TooGenericExceptionCaught")
internal suspend fun notificationQuickReplySent(send: suspend () -> Boolean): Boolean = try {
    send()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}

internal fun <T : Any> quickReplyReadiness(
    owner: T,
    currentOwner: () -> T?,
    state: () -> RadioConnectionState,
    radioId: () -> Uuid?,
): (Uuid) -> Boolean = { requestedRadio ->
    currentOwner() === owner && state().isReady && radioId() == requestedRadio
}

internal sealed interface NotificationRequestKey {
    val stableKey: String

    data class Tap(val key: ConversationKey) : NotificationRequestKey {
        override val stableKey: String get() = "tap:${key.value}"
    }

    data class ReactionTap(val key: ConversationKey, val messageID: Uuid) : NotificationRequestKey {
        override val stableKey: String get() = "tap-reaction:${key.value}:${messageID.value}"
    }

    data class ContactDetail(val contactID: Uuid) : NotificationRequestKey {
        override val stableKey: String get() = "contact:${contactID.value}"
    }

    data object OpenApp : NotificationRequestKey {
        override val stableKey: String get() = "open-app"
    }

    data class Reply(val key: ConversationKey, val isRetry: Boolean) : NotificationRequestKey {
        override val stableKey: String get() = if (isRetry) "reply:failed:${key.value}" else "reply:${key.value}"
    }

    data class MarkRead(val key: ConversationKey, val isRetry: Boolean) : NotificationRequestKey {
        override val stableKey: String
            get() = if (isRetry) "mark-read:failed:${key.value}" else "mark-read:${key.value}"
    }
}

internal fun deterministicNotificationRequestCode(key: NotificationRequestKey): Int {
    val digest = MessageDigest.getInstance("SHA-256").digest(key.stableKey.encodeToByteArray())
    return ByteBuffer.wrap(digest).int and Int.MAX_VALUE
}

internal class AndroidNotificationHost(
    internal val context: Context,
    scope: CoroutineScope,
    internal val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    internal val shortcutCoordinator: DynamicShortcutCoordinator = DynamicShortcutCoordinator(context, ioDispatcher),
) {
    internal val manager = NotificationManagerCompat.from(context)
    private val conversationLocks = ConcurrentHashMap<String, Mutex>()
    private val logger = PersistentLogger(scope, category = "Notifications")
    private val publication = NotificationPublication(
        scope = scope,
        reportFailure = { failure -> logger.error("Notification publication failed: ${failure.message}") },
        dispatchContext = ioDispatcher,
    )

    init {
        MessageNotificationChannels.ensureChannels(context)
    }

    internal fun requestCodeFor(key: NotificationRequestKey): Int = deterministicNotificationRequestCode(key)

    internal suspend fun publish(operation: suspend () -> Unit) {
        publication.submit(operation)
    }

    internal suspend fun <T> withConversationLock(key: String, block: suspend () -> T): T = withContext(ioDispatcher) {
        conversationLocks.getOrPut(key) { Mutex() }.withLock { block() }
    }

    internal suspend fun clearConversation(key: ConversationKey) {
        val reactionGroup = reactionGroupKey(key)
        publish {
            withConversationLock(key.value) {
                cancel(key.value, NotificationActionReceiver.MESSAGE_NOTIFICATION_ID)
                activeNotifications()
                    .filter { it.notification.group == key.value }
                    .forEach { cancel(it.tag, it.id) }
            }
            withConversationLock(reactionGroup) {
                activeNotifications()
                    .filter { it.notification.group == reactionGroup }
                    .forEach { cancel(it.tag, it.id) }
            }
        }
    }

    internal fun activeNotifications(): List<StatusBarNotification> = manager.activeNotifications.toList()

    internal fun activeNotification(tag: String, id: Int): StatusBarNotification? =
        activeNotifications().firstOrNull { it.tag == tag && it.id == id }

    internal fun cancel(tag: String?, id: Int) = manager.cancel(tag, id)

    internal fun notifySafely(tag: String?, id: Int, notification: Notification): Boolean = try {
        manager.notify(tag, id, notification)
        true
    } catch (_: SecurityException) {
        false
    }
}

internal fun ComponentActivity.shareCacheFile(file: File, mimeType: String): Boolean {
    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
    val share = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        clipData = ClipData.newUri(contentResolver, file.name, uri)
    }
    return runCatching { startActivity(Intent.createChooser(share, null)) }.isSuccess
}

internal fun localExportTimestamp(now: Date = Date()): String =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(now.time), ZoneId.systemDefault())
        .format(EXPORT_TIMESTAMP_FORMATTER)

private const val EXPORT_TIMESTAMP_PATTERN = "yyyy-MM-dd-HHmmss"
private val EXPORT_TIMESTAMP_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern(EXPORT_TIMESTAMP_PATTERN, Locale.US)
