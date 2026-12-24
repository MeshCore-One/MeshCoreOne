package one.meshcore.notification

import one.meshcore.battery.LowBatteryAlertPolicy

data class NotificationPreferencesSnapshot(
    val contactMessagesEnabled: Boolean,
    val channelMessagesEnabled: Boolean,
    val roomMessagesEnabled: Boolean,
    val reactionsEnabled: Boolean,
    val lowBatteryEnabled: Boolean,
    val newContactDiscoveredEnabled: Boolean,
    val discoveryContactEnabled: Boolean,
    val discoveryRepeaterEnabled: Boolean,
    val discoveryRoomEnabled: Boolean,
    val soundEnabled: Boolean,
    val badgeEnabled: Boolean,
    val lowBatteryThreshold: Int = LowBatteryAlertPolicy.DEFAULT_THRESHOLD,
) {
    companion object {
        val AllEnabled = NotificationPreferencesSnapshot(
            contactMessagesEnabled = true,
            channelMessagesEnabled = true,
            roomMessagesEnabled = true,
            reactionsEnabled = true,
            lowBatteryEnabled = true,
            newContactDiscoveredEnabled = true,
            discoveryContactEnabled = true,
            discoveryRepeaterEnabled = true,
            discoveryRoomEnabled = true,
            soundEnabled = true,
            badgeEnabled = true,
        )
    }
}

object NotificationPreferenceKeys {
    const val CONTACT_MESSAGES = "notify_contact_messages"
    const val CHANNEL_MESSAGES = "notify_channel_messages"
    const val ROOM_MESSAGES = "notify_room_messages"
    const val REACTIONS = "notify_reactions"
    const val LOW_BATTERY = "notify_low_battery"
    const val NEW_CONTACT_DISCOVERED = "notify_new_contact_discovered"
    const val DISCOVERY_CONTACT = "notify_discovery_contact"
    const val DISCOVERY_REPEATER = "notify_discovery_repeater"
    const val DISCOVERY_ROOM = "notify_discovery_room"
    const val SOUND = "notification_sound_enabled"
    const val BADGE = "notification_badge_enabled"
    const val LOW_BATTERY_THRESHOLD = "lowBatteryThreshold"
}

interface NotificationPreferencesProvider {
    suspend fun snapshot(): NotificationPreferencesSnapshot

    object AllEnabled : NotificationPreferencesProvider {
        override suspend fun snapshot() = NotificationPreferencesSnapshot.AllEnabled
    }
}
