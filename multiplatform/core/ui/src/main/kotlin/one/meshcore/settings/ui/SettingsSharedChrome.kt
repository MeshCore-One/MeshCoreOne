package one.meshcore.settings.ui

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import one.meshcore.channel.DefaultFloodScopeVerificationFailed
import one.meshcore.core.resources.R
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.settings.DeviceGpsVerificationFailed
import one.meshcore.settings.DeviceWriteVerificationFailed
import one.meshcore.settings.SettingsServiceError
import one.meshcore.transport.BluetoothUnauthorizedException
import one.meshcore.ui.MeshBridgeErrorMessage
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.rememberFallbackErrorText

@StringRes fun Throwable.settingsMessageResource(): Int? = when (this) {
    is SettingsServiceError.SessionError -> sessionError.settingsMessageResource()
    is SettingsServiceError.InvalidResponse -> R.string.localizable_error_settings_invalid_response
    is SettingsServiceError.RadioCliRejected -> R.string.localizable_error_settings_radio_cli_rejected
    is SettingsServiceError.PowerOffUnsupported -> R.string.localizable_error_settings_power_off_unsupported
    is BluetoothUnauthorizedException -> R.string.localizable_error_ble_bluetooth_unauthorized
    is MeshBridgeException -> MeshBridgeErrorMessage.resource(this)
    is IllegalStateException -> R.string.localizable_error_settings_not_connected
    is DefaultFloodScopeVerificationFailed,
    is DeviceWriteVerificationFailed,
    -> R.string.localizable_error_settings_verification_failed
    is DeviceGpsVerificationFailed ->
        if (expectedEnabled) {
            R.string.localizable_error_settings_gps_not_saved_expected_on
        } else {
            R.string.localizable_error_settings_gps_not_saved_expected_off
        }
    else -> null
}

fun Throwable.settingsMessageFormatArgs(): List<Any> = when (this) {
    is SettingsServiceError.SessionError -> sessionError.settingsMessageFormatArgs()
    is SettingsServiceError.RadioCliRejected -> listOf(reply)
    is MeshBridgeException -> MeshBridgeErrorMessage.formatArgs(this)
    is DefaultFloodScopeVerificationFailed -> listOf(expected.orEmpty(), actual.orEmpty())
    is DeviceWriteVerificationFailed -> listOf(expected, actual)
    else -> emptyList()
}

private val settingsErrorResources: Set<Int> = MeshBridgeErrorMessage.allResources +
    setOf(
        R.string.localizable_error_ble_bluetooth_unauthorized,
        R.string.localizable_error_settings_invalid_response,
        R.string.localizable_error_settings_radio_cli_rejected,
        R.string.localizable_error_settings_not_connected,
        R.string.localizable_error_settings_verification_failed,
        R.string.localizable_error_settings_gps_not_saved_expected_on,
        R.string.localizable_error_settings_gps_not_saved_expected_off,
    )

@Composable
fun rememberSettingsErrorText(): (Throwable) -> String {
    val fallback = stringResource(R.string.settings_alert_retry_unable_to_save)
    return rememberFallbackErrorText(
        settingsErrorResources,
        { it },
        Throwable::settingsMessageResource,
        Throwable::settingsMessageFormatArgs,
        fallback,
    )
}

suspend fun resolveSettingsErrorText(context: Context, error: Throwable): String {
    val resource = error.settingsMessageResource() ?: R.string.settings_alert_retry_unable_to_save
    return formatTemplate(context.getString(resource), error.settingsMessageFormatArgs())
}

const val DISABLED_CONTENT_ALPHA = 0.38f

@Composable
fun gatedContentColor(enabled: Boolean, color: Color): Color =
    if (enabled) color else color.copy(alpha = DISABLED_CONTENT_ALPHA)

@Composable
fun enabledContentHeadline(text: String, enabled: Boolean) {
    if (enabled) {
        Text(text)
    } else {
        Text(
            text = text,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA),
        )
    }
}

internal fun toggleAccessibilityModifier(label: String, hint: String?, onOff: String): Modifier = Modifier.semantics {
    if (hint != null) {
        contentDescription = "$label. $hint"
    }
    stateDescription = onOff
}

internal fun toggleOnOffLabel(checked: Boolean, onLabel: String, offLabel: String): String =
    if (checked) onLabel else offLabel

@Composable
fun SettingsToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    enabled: Boolean = true,
    labelEnabled: Boolean = enabled,
    switchEnabled: Boolean = enabled,
    isRadioReady: Boolean = true,
    accessibilityHint: String? = null,
    @DrawableRes leadingIcon: Int? = null,
    valueDescription: String? = null,
) {
    val canAct = enabled && isRadioReady
    val labelCanAct = labelEnabled && isRadioReady
    val hint = if (!isRadioReady) {
        stringResource(R.string.localizable_accessibility_requires_radio_connection)
    } else {
        accessibilityHint
    }
    val onOff = valueDescription ?: toggleOnOffLabel(
        checked = checked,
        onLabel = stringResource(R.string.localizable_accessibility_on),
        offLabel = stringResource(R.string.localizable_accessibility_off),
    )
    val headlineColor = if (labelCanAct) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
    }
    val supportingColor = if (canAct) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DISABLED_CONTENT_ALPHA)
    }
    ListItem(
        modifier = modifier
            .toggleable(
                value = checked,
                enabled = canAct,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .then(toggleAccessibilityModifier(label = label, hint = hint, onOff = onOff)),
        supportingContent = supporting?.let { text ->
            {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    color = supportingColor,
                )
            }
        },
        leadingContent = leadingIcon?.let { icon ->
            {
                Icon(
                    painter = painterResource(icon),
                    contentDescription = null,
                    tint = if (canAct) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DISABLED_CONTENT_ALPHA)
                    },
                )
            }
        },
        trailingContent = {
            Switch(
                checked = checked,
                onCheckedChange = null,
                enabled = switchEnabled && isRadioReady,
                modifier = Modifier.clearAndSetSemantics {},
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = headlineColor,
            modifier = if (hint != null) Modifier.semantics { hideFromAccessibility() } else Modifier,
        )
    }
}
