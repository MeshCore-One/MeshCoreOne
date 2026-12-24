package one.meshcore.settings.ui

import android.content.Context
import android.icu.text.ListFormatter
import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import one.meshcore.core.resources.R
import one.meshcore.settings.TelemetryAudience
import one.meshcore.settings.TelemetryCategory
import one.meshcore.settings.TelemetryModes
import one.meshcore.settings.TelemetrySettingsSummary
import one.meshcore.settings.TelemetrySharingFooter
import one.meshcore.settings.TelemetrySharingSummary
import java.util.Locale

private const val TELEMETRY_SUMMARY_SEPARATOR = " \u00B7 "

@StringRes
fun TelemetryAudience.titleResource(): Int = when (this) {
    TelemetryAudience.OFF -> R.string.settings_telemetry_audience_off
    TelemetryAudience.CONTACTS -> R.string.settings_telemetry_audience_contacts
    TelemetryAudience.EVERYONE -> R.string.settings_telemetry_audience_everyone
}

fun TelemetryAudience.localizedTitle(context: Context): String = context.getString(titleResource())

@Composable
fun TelemetryAudience.localizedTitle(): String = stringResource(titleResource())

@StringRes
fun TelemetryCategory.headerResource(): Int = when (this) {
    TelemetryCategory.BASE -> R.string.settings_telemetry_requests_header
    TelemetryCategory.LOCATION -> R.string.settings_telemetry_location_header
    TelemetryCategory.ENVIRONMENT -> R.string.settings_telemetry_sensors_header
}

fun TelemetryCategory.localizedHeader(context: Context): String = context.getString(headerResource())

@Composable
fun TelemetryCategory.localizedHeader(): String = stringResource(headerResource())

@StringRes
fun TelemetryCategory.categoryNounResource(): Int = when (this) {
    TelemetryCategory.BASE -> R.string.settings_telemetry_category_battery
    TelemetryCategory.LOCATION -> R.string.settings_telemetry_category_location
    TelemetryCategory.ENVIRONMENT -> R.string.settings_telemetry_category_sensors
}

fun TelemetryCategory.localizedCategoryNoun(context: Context): String = context.getString(categoryNounResource())

fun TelemetryCategory.settingsFooter(modes: TelemetryModes, context: Context): String? {
    val baseAudience = modes.audience(TelemetryCategory.BASE)
    val audience = modes.audience(this)
    val resource = when (this) {
        TelemetryCategory.BASE -> when (audience) {
            TelemetryAudience.OFF -> R.string.settings_telemetry_requests_off
            TelemetryAudience.CONTACTS -> R.string.settings_telemetry_requests_contacts
            TelemetryAudience.EVERYONE -> R.string.settings_telemetry_requests_everyone
        }
        TelemetryCategory.LOCATION -> when (audience) {
            TelemetryAudience.OFF -> R.string.settings_telemetry_location_off
            TelemetryAudience.CONTACTS -> if (baseAudience == TelemetryAudience.CONTACTS) {
                R.string.settings_telemetry_location_contacts_limited
            } else {
                R.string.settings_telemetry_location_contacts
            }
            TelemetryAudience.EVERYONE -> if (baseAudience == TelemetryAudience.CONTACTS) {
                R.string.settings_telemetry_location_everyone_limited
            } else {
                R.string.settings_telemetry_location_everyone
            }
        }
        TelemetryCategory.ENVIRONMENT -> when (audience) {
            TelemetryAudience.OFF -> null
            TelemetryAudience.CONTACTS -> if (baseAudience == TelemetryAudience.CONTACTS) {
                R.string.settings_telemetry_sensors_contacts_limited
            } else {
                R.string.settings_telemetry_sensors_contacts
            }
            TelemetryAudience.EVERYONE -> if (baseAudience == TelemetryAudience.CONTACTS) {
                R.string.settings_telemetry_sensors_everyone_limited
            } else {
                R.string.settings_telemetry_sensors_everyone
            }
        }
    }
    return resource?.let(context::getString)
}

fun telemetrySettingsFooterLines(modes: TelemetryModes, context: Context): List<String> {
    if (modes.audience(TelemetryCategory.BASE) == TelemetryAudience.OFF) {
        return listOf(
            context.getString(R.string.settings_telemetry_requests_off),
            context.getString(R.string.settings_telemetry_settings_requests_required),
        )
    }
    return TelemetryCategory.entries.mapNotNull { it.settingsFooter(modes, context) }
}

@Composable
fun telemetrySettingsFooterLines(modes: TelemetryModes): List<String> =
    telemetrySettingsFooterLines(modes, LocalContext.current)

fun TelemetrySettingsSummary.localizedText(context: Context): String = when (this) {
    TelemetrySettingsSummary.Unavailable -> context.getString(R.string.settings_telemetry_sharing_unavailable)
    TelemetrySettingsSummary.Off -> context.getString(R.string.settings_telemetry_summary_off)
    is TelemetrySettingsSummary.Audiences -> buildList {
        if (everyone.isNotEmpty()) {
            val list = formatAndList(everyone.map { it.localizedCategoryNoun(context) })
            add(context.getString(R.string.settings_telemetry_summary_for_everyone, list))
        }
        if (contacts.isNotEmpty()) {
            val list = formatAndList(contacts.map { it.localizedCategoryNoun(context) })
            add(context.getString(R.string.settings_telemetry_summary_for_selected_contacts, list))
        }
    }.joinToString(separator = TELEMETRY_SUMMARY_SEPARATOR)
}

@Composable
fun TelemetrySettingsSummary.localizedText(): String = localizedText(LocalContext.current)

fun TelemetrySharingSummary.localizedText(context: Context): String = when (this) {
    TelemetrySharingSummary.Unavailable -> context.getString(R.string.settings_telemetry_sharing_unavailable)
    TelemetrySharingSummary.RepliesOff -> context.getString(R.string.settings_telemetry_sharing_replies_off)
    TelemetrySharingSummary.NoAccess -> context.getString(R.string.settings_telemetry_sharing_no_access)
    is TelemetrySharingSummary.Allowed -> formatAndList(categories.map { it.localizedCategoryNoun(context) })
}

@Composable
fun TelemetrySharingSummary.localizedText(): String = localizedText(LocalContext.current)

fun TelemetrySharingFooter.localizedText(context: Context): String = when (this) {
    TelemetrySharingFooter.Unavailable -> context.getString(R.string.settings_telemetry_sharing_unavailable_footer)
    TelemetrySharingFooter.RepliesOff -> context.getString(R.string.settings_telemetry_sharing_replies_off_footer)
    is TelemetrySharingFooter.NeedsRequests -> if (dependentCategories.isEmpty()) {
        context.getString(R.string.settings_telemetry_sharing_needs_requests)
    } else {
        val list = formatOrList(dependentCategories.map { it.localizedHeader(context) })
        context.getString(R.string.settings_telemetry_sharing_needs_requests_with_dependent, list)
    }
    is TelemetrySharingFooter.RequestsStopsSharing -> {
        val list = formatAndList(categories.map { it.localizedHeader(context) })
        context.getString(R.string.settings_telemetry_sharing_requests_stops_sharing, list)
    }
    TelemetrySharingFooter.ManagedInTelemetrySettings ->
        context.getString(R.string.settings_telemetry_sharing_managed_in_settings)
}

@Composable
fun TelemetrySharingFooter.localizedText(): String = localizedText(LocalContext.current)

private fun formatAndList(items: List<String>): String {
    if (items.isEmpty()) return ""
    if (items.size == 1) return items.first()
    return ListFormatter.getInstance(Locale.getDefault()).format(items)
}

private fun formatOrList(items: List<String>): String {
    if (items.isEmpty()) return ""
    if (items.size == 1) return items.first()
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ListFormatter.getInstance(
            Locale.getDefault(),
            ListFormatter.Type.OR,
            ListFormatter.Width.WIDE,
        ).format(items)
    } else {
        items.joinToString(separator = ", ")
    }
}
