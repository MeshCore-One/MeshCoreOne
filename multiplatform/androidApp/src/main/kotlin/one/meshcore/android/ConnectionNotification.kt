package one.meshcore.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import one.meshcore.battery.BatteryDisplay
import one.meshcore.battery.OCVPreset
import one.meshcore.connection.RadioConnectionState
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.core.resources.R as CoreR

internal object ConnectionNotification {
    const val CHANNEL_ID = "connection"
    const val NOTIFICATION_ID = 1001
    private const val SPEAK_REQUEST_CODE = 1002

    data class Content(
        val state: RadioConnectionState,
        val nodeName: String? = null,
        val battery: BatteryInfo? = null,
        val batteryOcvArray: List<Int> = OCVPreset.LI_ION.ocvArray,
        val unreadCount: Int = 0,
        val packetsPerMinute: Int = 0,
        val spokenStatus: String? = null,
    )

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val name = context.getString(CoreR.string.android_notification_channel_connection_status)
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null && existing.name == name) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            name,
            NotificationManager.IMPORTANCE_LOW,
        ).apply { setShowBadge(false) }
        manager.createNotificationChannel(channel)
    }

    fun build(context: Context, content: Content): Notification {
        val openApp = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val contentIntent = android.app.PendingIntent.getActivity(
            context,
            0,
            openApp,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = content.nodeName?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.app_name)
        val status = context.getString(content.state.statusTextRes())
        val contentText = buildContentText(context, status, content)
        val spoken = content.spokenStatus
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_stat_meshcore)
            .setColor(NOTIFICATION_ACCENT_COLOR)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setNumber(content.unreadCount.coerceAtLeast(0))
        if (spoken != null) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(spoken))
            builder.addAction(speakStatusAction(context, spoken))
        }
        return builder.build()
    }

    private fun speakStatusAction(context: Context, spoken: String): NotificationCompat.Action {
        val speak = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_SPEAK_STATUS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                identifier = NotificationActionReceiver.ACTION_SPEAK_STATUS
            }
            putExtra(NotificationActionReceiver.EXTRA_SPOKEN_STATUS, spoken)
        }
        val pending = android.app.PendingIntent.getBroadcast(
            context,
            SPEAK_REQUEST_CODE,
            speak,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Action.Builder(
            R.drawable.ic_stat_speak,
            context.getString(CoreR.string.android_notification_action_speak_status),
            pending,
        ).build()
    }

    private fun buildContentText(context: Context, status: String, content: Content): String {
        val parts = mutableListOf(status)
        if (content.state.isConnected) {
            parts.add(context.getString(CoreR.string.android_notification_packet_rate, content.packetsPerMinute))
        }
        if (content.battery != null) {
            parts.add(BatteryDisplay.percentText(content.battery, content.batteryOcvArray))
        }
        if (content.unreadCount > 0) {
            parts.add(
                context.getString(
                    CoreR.string.localizable_tabs_chats_unread_accessibility_value,
                    content.unreadCount,
                ),
            )
        }
        return parts.joinToString(separator = ", ")
    }

    @StringRes
    private fun RadioConnectionState.statusTextRes(): Int = when (this) {
        is RadioConnectionState.Disconnected,
        is RadioConnectionState.BondLost,
        -> CoreR.string.localizable_common_status_disconnected
        is RadioConnectionState.Connecting -> CoreR.string.localizable_common_status_connecting
        is RadioConnectionState.Syncing -> CoreR.string.localizable_common_status_syncing
        is RadioConnectionState.Ready -> CoreR.string.android_settings_device_connected
    }
}
