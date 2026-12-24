package one.meshcore.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import one.meshcore.notification.NotificationChannelKey
import one.meshcore.core.resources.R as CoreR

internal object MessageNotificationChannels {
    const val MESSAGES_CHANNEL_ID = "messages"
    const val MENTIONS_CHANNEL_ID = "mentions"
    const val LOW_BATTERY_CHANNEL_ID = "low_battery"
    const val REACTIONS_CHANNEL_ID = "reactions"
    const val DISCOVERY_CHANNEL_ID = "discovery"
    const val CONNECTION_ALERTS_CHANNEL_ID = "connection_alerts"

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        ensureConnectionAlertsChannel(context)
        ensure(
            manager,
            MESSAGES_CHANNEL_ID,
            context.getString(CoreR.string.settings_backup_import_preview_messages),
            NotificationManager.IMPORTANCE_HIGH,
        )
        ensure(
            manager,
            MENTIONS_CHANNEL_ID,
            context.getString(CoreR.string.chats_notification_level_mentions),
            NotificationManager.IMPORTANCE_HIGH,
        )
        ensure(
            manager,
            LOW_BATTERY_CHANNEL_ID,
            context.getString(CoreR.string.localizable_notifications_low_battery_title),
            NotificationManager.IMPORTANCE_HIGH,
            showBadge = false,
        )
        ensure(
            manager,
            REACTIONS_CHANNEL_ID,
            context.getString(CoreR.string.settings_notifications_reactions),
            NotificationManager.IMPORTANCE_LOW,
        )
        ensure(
            manager,
            DISCOVERY_CHANNEL_ID,
            context.getString(CoreR.string.android_notification_channel_discovery),
            NotificationManager.IMPORTANCE_LOW,
            showBadge = false,
        )
    }

    fun ensureConnectionAlertsChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val name = context.getString(CoreR.string.android_notification_channel_connection_alerts)
        val existing = manager.getNotificationChannel(CONNECTION_ALERTS_CHANNEL_ID)
        if (existing != null && existing.name == name) return
        val channel = NotificationChannel(
            CONNECTION_ALERTS_CHANNEL_ID,
            name,
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun channelId(key: NotificationChannelKey): String = when (key) {
        NotificationChannelKey.MESSAGES -> MESSAGES_CHANNEL_ID
        NotificationChannelKey.MENTIONS -> MENTIONS_CHANNEL_ID
    }

    private fun ensure(
        manager: NotificationManager,
        id: String,
        name: String,
        importance: Int,
        showBadge: Boolean = true,
    ) {
        val existing = manager.getNotificationChannel(id)
        if (existing != null && existing.name == name) return
        manager.createNotificationChannel(
            NotificationChannel(id, name, importance).apply {
                setShowBadge(showBadge)
            },
        )
    }
}
