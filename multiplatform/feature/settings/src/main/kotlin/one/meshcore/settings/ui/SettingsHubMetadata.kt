package one.meshcore.settings.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import one.meshcore.connection.ConnectionSettingsSnapshot
import one.meshcore.connection.TransportType
import one.meshcore.core.resources.R
import one.meshcore.navigation.SettingsDestination
import one.meshcore.navigation.SettingsDestination.App
import one.meshcore.navigation.SettingsDestination.Device
import one.meshcore.navigation.SettingsDestination.Filtering
import one.meshcore.navigation.SettingsDestination.Preferences
import one.meshcore.ui.icons.AppIcons

@DrawableRes
internal fun settingsHubDestinationIcon(
    dest: SettingsDestination,
    connectionSettingsSnapshot: ConnectionSettingsSnapshot? = null,
): Int = when (dest) {
    is Device -> deviceDestinationIcon(dest, connectionSettingsSnapshot)
    is Preferences -> preferencesDestinationIcon(dest)
    is Filtering -> filteringDestinationIcon(dest)
    is App -> appDestinationIcon(dest)
}

@DrawableRes
private fun deviceDestinationIcon(dest: Device, connectionSettingsSnapshot: ConnectionSettingsSnapshot?): Int =
    when (dest) {
        Device.DeviceInfo -> AppIcons.Memory
        Device.PublicKey -> AppIcons.Key
        Device.Radio, Device.PresetLocation -> AppIcons.CellTower
        Device.Location -> AppIcons.LocationOn
        Device.Connection -> connectionHubIcon(connectionSettingsSnapshot?.transportType)
        Device.BluetoothLink -> AppIcons.Bluetooth
        Device.WifiLink -> AppIcons.Wifi
        Device.Advanced -> AppIcons.SettingsSelected
        Device.ConfigExport -> AppIcons.Share
        Device.ConfigImport -> AppIcons.CloudDownload
        Device.RegionManagement -> AppIcons.ListAlt
        Device.Telemetry, is Device.TelemetrySharing -> AppIcons.Sensors
        Device.RemoteCliContacts -> AppIcons.Terminal
        Device.DangerZone -> AppIcons.Warning
    }

@DrawableRes
private fun preferencesDestinationIcon(dest: Preferences): Int = when (dest) {
    Preferences.Notifications -> AppIcons.Notifications
    Preferences.Chats -> AppIcons.ChatsSelected
    Preferences.QuickReplies -> AppIcons.Chat
    Preferences.Appearance -> AppIcons.Palette
    Preferences.Language -> AppIcons.Public
    Preferences.Maps -> AppIcons.MapSelected
    Preferences.OfflineMaps -> AppIcons.CloudDownload
}

@DrawableRes
private fun filteringDestinationIcon(dest: Filtering): Int = when (dest) {
    Filtering.BlockedChannelSenders -> AppIcons.NoAccounts
    Filtering.BlocksAndFilters,
    Filtering.RecentlyBlocked,
    is Filtering.TextRules,
    Filtering.BlockedContacts,
    -> AppIcons.DoNotTouch
}

@DrawableRes
private fun appDestinationIcon(dest: App): Int = when (dest) {
    App.Backup -> AppIcons.Archive
    App.Support -> AppIcons.FavoriteBorder
    App.Feedback -> AppIcons.Feedback
    App.Diagnostics -> AppIcons.BugReport
}

@StringRes
internal fun settingsHubTitleResource(dest: SettingsDestination, transportType: TransportType? = null): Int =
    when (dest) {
        is Device -> deviceTitleResource(dest, transportType)
        is Preferences -> preferencesTitleResource(dest)
        is Filtering -> filteringTitleResource(dest)
        is App -> appTitleResource(dest)
    }

@StringRes
private fun deviceTitleResource(dest: Device, transportType: TransportType?): Int = when (dest) {
    Device.DeviceInfo -> R.string.settings_device_info_title
    Device.PublicKey -> R.string.settings_public_key_title
    Device.Radio -> R.string.settings_radio_header
    Device.PresetLocation -> R.string.settings_radio_preset_location
    Device.Location -> R.string.settings_location_header
    Device.Connection -> when (transportType) {
        TransportType.WIFI -> R.string.settings_connection_link_wifi
        TransportType.BLUETOOTH -> R.string.settings_bluetooth_header
        null -> R.string.android_settings_device_info_connection_header
    }
    Device.BluetoothLink -> R.string.settings_bluetooth_header
    Device.WifiLink -> R.string.settings_connection_link_wifi
    Device.Advanced -> R.string.settings_advanced_settings_title
    Device.ConfigExport -> R.string.settings_config_export_title
    Device.ConfigImport -> R.string.settings_config_import_title
    Device.RegionManagement -> R.string.chats_channel_info_region_manage
    Device.Telemetry -> R.string.settings_telemetry_open
    is Device.TelemetrySharing -> R.string.settings_telemetry_sharing_title
    Device.RemoteCliContacts -> R.string.settings_remote_cli_contacts_title
    Device.DangerZone -> R.string.settings_danger_zone_header
}

@StringRes
private fun preferencesTitleResource(dest: Preferences): Int = when (dest) {
    Preferences.Notifications -> R.string.settings_notifications_header
    Preferences.Chats -> R.string.settings_chat_settings_title
    Preferences.QuickReplies -> R.string.settings_quick_replies_title
    Preferences.Appearance -> R.string.settings_appearance_title
    Preferences.Language -> R.string.settings_language_title
    Preferences.Maps -> R.string.settings_maps_title
    Preferences.OfflineMaps -> R.string.settings_offline_maps_title
}

@StringRes
private fun filteringTitleResource(dest: Filtering): Int = when (dest) {
    Filtering.BlocksAndFilters -> R.string.settings_blocks_and_filters_title
    Filtering.RecentlyBlocked -> R.string.settings_text_rules_archive_title
    is Filtering.TextRules -> textRuleKindTitleResource(dest.kind)
    Filtering.BlockedContacts -> R.string.contacts_blocked_title
    Filtering.BlockedChannelSenders -> R.string.settings_blocking_channel_senders_title
}

@StringRes
private fun appTitleResource(dest: App): Int = when (dest) {
    App.Backup -> R.string.settings_backup_title
    App.Support -> R.string.settings_support_title
    App.Feedback -> R.string.settings_feedback_title
    App.Diagnostics -> R.string.settings_diagnostics_header
}
