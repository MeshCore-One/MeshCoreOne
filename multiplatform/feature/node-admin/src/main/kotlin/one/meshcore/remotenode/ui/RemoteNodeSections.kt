package one.meshcore.remotenode.ui

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import one.meshcore.backup.ContactDto
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.chat.NodeNameResolution
import one.meshcore.chat.pathdetail.PathHop
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.MAX_USABLE_NAME_BYTES
import one.meshcore.contact.UserLocation
import one.meshcore.contact.isFloodRouted
import one.meshcore.contact.pathHops
import one.meshcore.contact.pathString
import one.meshcore.core.resources.R
import one.meshcore.map.LocationService
import one.meshcore.map.ui.LocationPickerCover
import one.meshcore.model.ContactType
import one.meshcore.remotenode.MAX_REMOTE_PASSWORD_BYTES
import one.meshcore.remotenode.MeshError
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.ownerInfoCharacterCount
import one.meshcore.settings.ui.DISABLED_CONTENT_ALPHA
import one.meshcore.settings.ui.LoRaModulationCopy
import one.meshcore.settings.ui.LoRaModulationPickers
import one.meshcore.settings.ui.gatedContentColor
import one.meshcore.ui.AppOutlinedPasswordField
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.MeshBridgeErrorMessage
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.radioConnectionHint
import one.meshcore.ui.rememberMappedErrorText
import one.meshcore.ui.rememberMeshBridgeErrorText
import one.meshcore.ui.resolveMappedErrorText
import one.meshcore.ui.resolveMeshBridgeErrorText
import kotlin.math.abs

@Composable
fun RemoteDeviceInfoSection(
    isRadioReady: Boolean,
    fields: RemoteDeviceInfoState,
    onExpandedChange: (Boolean) -> Unit,
    @StringRes footer: Int,
    onReload: () -> Unit,
) {
    val isLoading = fields.load.isLoading
    val loaded = fields.load.loaded
    val sectionError = fields.load.hasError
    val firmwareVersion = fields.firmwareVersion
    val deviceTimeEpochSeconds = fields.deviceTimeEpochSeconds
    val deviceTimeUtc = fields.deviceTimeUtc
    val clockDriftSeconds = fields.clockDriftSeconds
    SettingsDisclosure(
        expanded = fields.load.expanded,
        onExpandedChange = onExpandedChange,
        isRadioReady = isRadioReady,
        title = stringResource(R.string.remotenodes_remote_nodes_settings_device_info),
        isLoading = isLoading,
        onReload = onReload,
        footer = stringResource(footer),
    ) {
        SettingsDisclosureBody(
            isRadioReady = isRadioReady,
            isLoading = isLoading,
            loaded = loaded,
            sectionError = sectionError,
            onReload = onReload,
            error = fields.load.error,
        ) {
            val firmwareFigure = firmwareVersion.orEmpty().ifEmpty {
                stringResource(R.string.android_value_not_set)
            }
            ListItem(
                trailingContent = {
                    Text(
                        text = firmwareFigure,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.remotenodes_remote_nodes_settings_firmware))
            }
            val deviceTimeFigure = (
                deviceTimeEpochSeconds?.let { localDeviceTime(it, formatter = LocalTimestampFormatter.current) }
                    ?: deviceTimeUtc.orEmpty()
                ).ifEmpty { stringResource(R.string.android_value_not_set) }
            ListItem(
                trailingContent = {
                    Text(
                        text = deviceTimeFigure,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.remotenodes_remote_nodes_settings_device_time))
            }
            if (clockDriftSeconds != null && abs(clockDriftSeconds) >= CLOCK_DRIFT_WARNING_THRESHOLD_SECONDS) {
                ClockDriftWarning(clockDriftSeconds)
            }
        }
    }
}

@Composable
fun RemoteRadioSection(
    isRadioReady: Boolean,
    fields: RemoteRadioState,
    isApplying: Boolean,
    syncBlocked: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    @StringRes footer: Int,
    @StringRes restartWarning: Int,
    doneActions: KeyboardActions,
    onReload: () -> Unit,
    onFrequencyChange: (String) -> Unit,
    onBandwidth: (Double) -> Unit,
    onSpreadingFactor: (Int) -> Unit,
    onCodingRate: (Int) -> Unit,
    onApply: () -> Unit,
) {
    val isLoading = fields.load.isLoading
    val loaded = fields.load.loaded
    val sectionError = fields.load.hasError
    val radioModified = fields.modified
    val frequencyText = fields.frequencyText
    val bandwidthText = fields.bandwidthText
    val spreadingFactorText = fields.spreadingFactorText
    val codingRateText = fields.codingRateText
    SettingsDisclosure(
        expanded = fields.load.expanded,
        onExpandedChange = onExpandedChange,
        isRadioReady = isRadioReady,
        title = stringResource(R.string.remotenodes_remote_nodes_settings_radio_parameters),
        isLoading = isLoading,
        onReload = onReload,
        footer = stringResource(footer),
    ) {
        SettingsDisclosureBody(
            isRadioReady = isRadioReady,
            isLoading = isLoading,
            loaded = loaded,
            sectionError = sectionError,
            onReload = onReload,
            error = fields.load.error,
        ) {
            SettingsDisclosureFields {
                if (radioModified) {
                    RadioRestartWarning(stringResource(restartWarning))
                }
                AppOutlinedTextField(
                    value = frequencyText,
                    onValueChange = onFrequencyChange,
                    label = { Text(stringResource(R.string.remotenodes_remote_nodes_settings_frequency_m_hz)) },
                    singleLine = true,
                    keyboardOptions = NODE_SETTINGS_DECIMAL_KEYBOARD,
                    keyboardActions = doneActions,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            LoRaModulationPickers(
                copy = LoRaModulationCopy.REMOTE_NODE,
                bandwidthSelectedLabel = bandwidthText,
                spreadingFactorText = spreadingFactorText,
                codingRateText = codingRateText,
                enabled = !isApplying,
                onBandwidth = onBandwidth,
                onSpreadingFactor = onSpreadingFactor,
                onCodingRate = onCodingRate,
            )
            SettingsDisclosureFields {
                ApplyButton(
                    isRadioReady = isRadioReady,
                    label = stringResource(R.string.remotenodes_remote_nodes_settings_apply_radio_settings),
                    enabled = radioModified && !isApplying && !syncBlocked,
                    isApplying = isApplying,
                    onClick = onApply,
                )
            }
        }
    }
}

@Composable
fun RemoteBehaviorSection(
    isRadioReady: Boolean,
    fields: RemoteBehaviorState,
    isApplying: Boolean,
    applySuccess: Boolean,
    syncBlocked: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    footer: String,
    doneActions: KeyboardActions,
    onReload: () -> Unit,
    onAdvertIntervalChange: (String) -> Unit,
    onFloodAdvertIntervalChange: (String) -> Unit,
    onFloodMaxHopsChange: (String) -> Unit,
    onApply: () -> Unit,
    beforeFields: @Composable () -> Unit = {},
) {
    val isLoading = fields.load.isLoading
    val loaded = fields.load.loaded
    val sectionError = fields.load.hasError
    val advertIntervalText = fields.advertIntervalText
    val floodAdvertIntervalText = fields.floodAdvertIntervalText
    val floodMaxHopsText = fields.floodMaxHopsText
    val advertIntervalInvalid = fields.validation?.advertIntervalInvalid == true
    val floodIntervalInvalid = fields.validation?.floodIntervalInvalid == true
    val floodMaxHopsInvalid = fields.validation?.floodMaxHopsInvalid == true
    val modified = fields.modified
    SettingsDisclosure(
        expanded = fields.load.expanded,
        onExpandedChange = onExpandedChange,
        isRadioReady = isRadioReady,
        title = stringResource(R.string.remotenodes_remote_nodes_settings_behavior),
        isLoading = isLoading,
        onReload = onReload,
        footer = footer,
    ) {
        SettingsDisclosureBody(
            isRadioReady = isRadioReady,
            isLoading = isLoading,
            loaded = loaded,
            sectionError = sectionError,
            onReload = onReload,
            error = fields.load.error,
        ) {
            beforeFields()
            SettingsDisclosureFields {
                AppOutlinedTextField(
                    value = advertIntervalText,
                    onValueChange = onAdvertIntervalChange,
                    label = {
                        Text(stringResource(R.string.remotenodes_remote_nodes_settings_advert_interval0_hop))
                    },
                    suffix = { Text(stringResource(R.string.remotenodes_remote_nodes_settings_min)) },
                    singleLine = true,
                    isError = advertIntervalInvalid,
                    supportingText = settingsFieldValidationText(
                        advertIntervalInvalid,
                        R.string.remotenodes_remote_nodes_settings_advert_interval_validation,
                    ),
                    keyboardOptions = NODE_SETTINGS_NUMBER_KEYBOARD,
                    keyboardActions = doneActions,
                    modifier = Modifier.fillMaxWidth(),
                )
                AppOutlinedTextField(
                    value = floodAdvertIntervalText,
                    onValueChange = onFloodAdvertIntervalChange,
                    label = {
                        Text(stringResource(R.string.remotenodes_remote_nodes_settings_advert_interval_flood))
                    },
                    suffix = { Text(stringResource(R.string.remotenodes_remote_nodes_settings_hrs)) },
                    singleLine = true,
                    isError = floodIntervalInvalid,
                    supportingText = settingsFieldValidationText(
                        floodIntervalInvalid,
                        R.string.remotenodes_remote_nodes_settings_flood_interval_validation,
                    ),
                    keyboardOptions = NODE_SETTINGS_NUMBER_KEYBOARD,
                    keyboardActions = doneActions,
                    modifier = Modifier.fillMaxWidth(),
                )
                AppOutlinedTextField(
                    value = floodMaxHopsText,
                    onValueChange = onFloodMaxHopsChange,
                    label = { Text(stringResource(R.string.remotenodes_remote_nodes_settings_max_flood_hops)) },
                    suffix = { Text(stringResource(R.string.remotenodes_remote_nodes_settings_hops)) },
                    singleLine = true,
                    isError = floodMaxHopsInvalid,
                    supportingText = settingsFieldValidationText(
                        floodMaxHopsInvalid,
                        R.string.remotenodes_remote_nodes_settings_flood_max_validation,
                    ),
                    keyboardOptions = NODE_SETTINGS_NUMBER_KEYBOARD,
                    keyboardActions = doneActions,
                    modifier = Modifier.fillMaxWidth(),
                )
                ApplyButton(
                    isRadioReady = isRadioReady,
                    label = stringResource(R.string.remotenodes_remote_nodes_settings_apply_behavior_settings),
                    enabled = modified && !isApplying && !syncBlocked,
                    isApplying = isApplying,
                    showSuccess = applySuccess,
                    onClick = onApply,
                )
            }
        }
    }
}

@Composable
fun RemoteRebootConfirmDialog(
    isRadioReady: Boolean,
    @StringRes title: Int,
    @StringRes message: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConfirmAlertDialog(
        title = stringResource(title),
        message = stringResource(message),
        confirmLabel = stringResource(R.string.remotenodes_remote_nodes_settings_reboot),
        dismissLabel = stringResource(R.string.remotenodes_remote_nodes_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        confirmColor = if (isRadioReady) MaterialTheme.colorScheme.error else Color.Unspecified,
        confirmEnabled = isRadioReady,
        confirmModifier = Modifier.radioConnectionHint(isRadioReady),
    )
}

@Composable
internal fun settingsFieldValidationText(
    show: Boolean,
    @StringRes resource: Int,
    vararg args: Any,
): (@Composable () -> Unit)? {
    if (!show) return null
    val message = if (args.isEmpty()) stringResource(resource) else stringResource(resource, *args)
    return { Text(message, color = MaterialTheme.colorScheme.error) }
}

@Composable
fun RemoteIdentitySection(
    isRadioReady: Boolean,
    fields: RemoteIdentityState,
    isApplying: Boolean,
    applySuccess: Boolean,
    syncBlocked: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    doneActions: KeyboardActions,
    @StringRes nameLabel: Int,
    onReload: () -> Unit,
    onNameChange: (String) -> Unit,
    onLatitudeChange: (String) -> Unit,
    onLongitudeChange: (String) -> Unit,
    onPickOnMap: () -> Unit,
    onApply: () -> Unit,
) {
    val isLoading = fields.load.isLoading
    val loaded = fields.load.loaded
    val sectionError = fields.load.hasError
    val name = fields.name
    val nameTooLong = fields.validation?.nameTooLong == true
    val latitudeText = fields.latitudeText
    val latitudeOutOfRange = fields.validation?.latitudeOutOfRange == true
    val longitudeText = fields.longitudeText
    val longitudeOutOfRange = fields.validation?.longitudeOutOfRange == true
    val modified = fields.modified
    SettingsDisclosure(
        expanded = fields.load.expanded,
        onExpandedChange = onExpandedChange,
        isRadioReady = isRadioReady,
        title = stringResource(R.string.remotenodes_remote_nodes_settings_identity_location),
        isLoading = isLoading,
        onReload = onReload,
        footer = stringResource(R.string.remotenodes_remote_nodes_settings_identity_footer),
    ) {
        SettingsDisclosureBody(
            isRadioReady = isRadioReady,
            isLoading = isLoading,
            loaded = loaded,
            sectionError = sectionError,
            onReload = onReload,
            error = fields.load.error,
        ) {
            SettingsDisclosureFields {
                AppOutlinedTextField(
                    value = name,
                    onValueChange = onNameChange,
                    label = { Text(stringResource(nameLabel)) },
                    singleLine = true,
                    isError = nameTooLong,
                    supportingText = settingsFieldValidationText(
                        nameTooLong,
                        R.string.remotenodes_remote_nodes_settings_name_validation,
                        MAX_USABLE_NAME_BYTES,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                AppOutlinedTextField(
                    value = latitudeText,
                    onValueChange = onLatitudeChange,
                    label = { Text(stringResource(R.string.remotenodes_remote_nodes_settings_latitude)) },
                    singleLine = true,
                    isError = latitudeOutOfRange,
                    supportingText = settingsFieldValidationText(
                        latitudeOutOfRange,
                        R.string.remotenodes_remote_nodes_settings_latitude_validation,
                    ),
                    keyboardOptions = identityCoordinateKeyboard(),
                    keyboardActions = doneActions,
                    modifier = Modifier.fillMaxWidth(),
                )
                AppOutlinedTextField(
                    value = longitudeText,
                    onValueChange = onLongitudeChange,
                    label = { Text(stringResource(R.string.remotenodes_remote_nodes_settings_longitude)) },
                    singleLine = true,
                    isError = longitudeOutOfRange,
                    supportingText = settingsFieldValidationText(
                        longitudeOutOfRange,
                        R.string.remotenodes_remote_nodes_settings_longitude_validation,
                    ),
                    keyboardOptions = identityCoordinateKeyboard(),
                    keyboardActions = doneActions,
                    modifier = Modifier.fillMaxWidth(),
                )
                PickOnMapButton(onClick = onPickOnMap)
                ApplyButton(
                    isRadioReady = isRadioReady,
                    label = stringResource(R.string.remotenodes_remote_nodes_settings_apply_identity_settings),
                    enabled = modified && !isApplying && !syncBlocked,
                    isApplying = isApplying,
                    showSuccess = applySuccess,
                    onClick = onApply,
                )
            }
        }
    }
}

@Composable
fun RemoteContactInfoSection(
    isRadioReady: Boolean,
    fields: RemoteContactInfoState,
    applyBanner: ApplyBanner?,
    isApplying: Boolean,
    applySuccess: Boolean,
    syncBlocked: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onReload: () -> Unit,
    onOwnerInfoChange: (String) -> Unit,
    onApply: () -> Unit,
) {
    val isLoading = fields.load.isLoading
    val loaded = fields.load.loaded
    val sectionError = fields.load.hasError
    val ownerInfo = fields.ownerInfo
    val ownerInfoTooLong = fields.ownerInfoTooLong
    val modified = fields.modified
    SettingsDisclosure(
        expanded = fields.load.expanded,
        onExpandedChange = onExpandedChange,
        isRadioReady = isRadioReady,
        title = stringResource(R.string.remotenodes_remote_nodes_settings_contact_info),
        isLoading = isLoading,
        onReload = onReload,
        footer = stringResource(R.string.remotenodes_remote_nodes_settings_contact_info_footer),
    ) {
        SettingsDisclosureBody(
            isRadioReady = isRadioReady,
            isLoading = isLoading,
            loaded = loaded,
            sectionError = sectionError,
            onReload = onReload,
            error = fields.load.error,
        ) {
            SettingsDisclosureFields {
                AppOutlinedTextField(
                    value = ownerInfo,
                    onValueChange = onOwnerInfoChange,
                    label = {
                        Text(stringResource(R.string.remotenodes_remote_nodes_settings_contact_info))
                    },
                    supportingText = {
                        Text(stringResource(R.string.remotenodes_remote_nodes_settings_contact_info_placeholder))
                    },
                    minLines = 3,
                    isError = ownerInfoTooLong,
                    modifier = Modifier.fillMaxWidth(),
                )
                OwnerInfoCharCount(length = ownerInfoCharacterCount(ownerInfo), tooLong = ownerInfoTooLong)
                ContactInfoApplyError(applyBanner)
                ApplyButton(
                    isRadioReady = isRadioReady,
                    label = stringResource(R.string.remotenodes_remote_nodes_settings_apply_contact_info),
                    enabled = modified && !isApplying && !ownerInfoTooLong && !syncBlocked,
                    isApplying = isApplying,
                    showSuccess = applySuccess,
                    onClick = onApply,
                )
            }
        }
    }
}

@Composable
fun RemoteSecuritySection(
    isRadioReady: Boolean,
    fields: RemoteSecurityState,
    isChangingPassword: Boolean,
    changePasswordSuccess: Boolean,
    syncBlocked: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onNewPassword: (String) -> Unit,
    onConfirmPassword: (String) -> Unit,
    onChangePassword: () -> Unit,
) {
    val newPassword = fields.newPassword
    val confirmPassword = fields.confirmPassword
    val focusManager = LocalFocusManager.current
    SettingsDisclosure(
        expanded = fields.expanded,
        onExpandedChange = onExpandedChange,
        isRadioReady = isRadioReady,
        title = stringResource(R.string.remotenodes_remote_nodes_settings_security),
        isLoading = false,
        footer = stringResource(R.string.remotenodes_remote_nodes_settings_security_footer),
    ) {
        SettingsDisclosureFields {
            AppOutlinedPasswordField(
                value = newPassword,
                onValueChange = onNewPassword,
                label = { Text(stringResource(R.string.remotenodes_remote_nodes_settings_new_password)) },
                keyboardOptions = NODE_SETTINGS_PASSWORD_KEYBOARD,
                onKeyboardAction = { focusManager.clearFocus() },
                modifier = Modifier.fillMaxWidth(),
            )
            AppOutlinedPasswordField(
                value = confirmPassword,
                onValueChange = onConfirmPassword,
                label = { Text(stringResource(R.string.remotenodes_remote_nodes_settings_confirm_password)) },
                keyboardOptions = NODE_SETTINGS_PASSWORD_KEYBOARD,
                onKeyboardAction = { focusManager.clearFocus() },
                modifier = Modifier.fillMaxWidth(),
            )
            ApplyButton(
                isRadioReady = isRadioReady,
                label = stringResource(R.string.remotenodes_remote_nodes_settings_change_password),
                enabled = passwordChangeApplyEnabled(
                    newPassword = newPassword,
                    confirmPassword = confirmPassword,
                    isChanging = isChangingPassword,
                ) &&
                    !syncBlocked,
                isApplying = isChangingPassword,
                showSuccess = changePasswordSuccess,
                onClick = onChangePassword,
            )
        }
    }
}

@StringRes fun RemoteNodeError.messageResource(): Int = when (this) {
    is RemoteNodeError.NotConnected -> R.string.localizable_error_remote_node_not_connected
    is RemoteNodeError.LoginFailed -> R.string.localizable_error_remote_node_login_failed
    is RemoteNodeError.SendFailed -> R.string.localizable_error_remote_node_send_failed
    is RemoteNodeError.RadioCliRejected -> R.string.localizable_error_settings_radio_cli_rejected
    is RemoteNodeError.InvalidResponse -> R.string.localizable_error_remote_node_invalid_response
    is RemoteNodeError.PermissionDenied -> R.string.localizable_error_remote_node_permission_denied
    is RemoteNodeError.Timeout -> R.string.localizable_error_remote_node_timeout
    is RemoteNodeError.SessionNotFound -> R.string.localizable_error_remote_node_session_not_found
    is RemoteNodeError.PasswordNotFound -> R.string.localizable_error_remote_node_password_not_found
    is RemoteNodeError.InvalidPasswordLength -> R.string.localizable_error_remote_node_invalid_password_length
    is RemoteNodeError.InvalidSensorSetting -> R.string.localizable_error_remote_node_invalid_sensor_setting
    is RemoteNodeError.FloodRouted -> R.string.localizable_error_remote_node_flood_routed
    is RemoteNodeError.PathDiscoveryFailed -> R.string.localizable_error_remote_node_path_discovery_failed
    else -> contactMessageResource()
}

@StringRes private fun RemoteNodeError.contactMessageResource(): Int = when (this) {
    is RemoteNodeError.ContactNotFound -> R.string.localizable_error_remote_node_contact_not_found
    is RemoteNodeError.RadioContactsFull -> R.string.localizable_error_remote_node_radio_contacts_full
    is RemoteNodeError.Cancelled -> R.string.localizable_error_remote_node_cancelled
    is RemoteNodeError.DeviceLocked -> R.string.localizable_error_remote_node_not_connected
    is RemoteNodeError.RemoveFromWatchlistBeforeUnfavorite ->
        R.string.localizable_error_contact_service_remove_from_watchlist_before_unfavorite
    is RemoteNodeError.SensorSettingRejected -> R.string.localizable_error_remote_node_sensor_setting_rejected
    is RemoteNodeError.SensorOutcomeUnknown -> R.string.localizable_error_remote_node_sensor_outcome_unknown
    is RemoteNodeError.SessionError -> error.messageResource()
    is RemoteNodeError.NotConnected,
    is RemoteNodeError.LoginFailed,
    is RemoteNodeError.SendFailed,
    is RemoteNodeError.RadioCliRejected,
    is RemoteNodeError.InvalidResponse,
    is RemoteNodeError.PermissionDenied,
    is RemoteNodeError.Timeout,
    is RemoteNodeError.SessionNotFound,
    is RemoteNodeError.PasswordNotFound,
    is RemoteNodeError.InvalidPasswordLength,
    is RemoteNodeError.InvalidSensorSetting,
    is RemoteNodeError.FloodRouted,
    is RemoteNodeError.PathDiscoveryFailed,
    -> messageResource()
}

fun RemoteNodeError.messageFormatArgs(): List<Any> = when (this) {
    is RemoteNodeError.SessionError -> error.messageFormatArgs()
    is RemoteNodeError.InvalidPasswordLength -> listOf(MAX_REMOTE_PASSWORD_BYTES)
    is RemoteNodeError.RadioCliRejected -> listOf(reply)
    else -> emptyList()
}

val MESH_ERROR_RESOURCES: Set<Int> = setOf(
    R.string.localizable_error_mesh_core_timeout,
    R.string.localizable_error_mesh_core_preempted,
    R.string.localizable_error_mesh_core_not_connected,
    R.string.localizable_error_mesh_core_connection_lost_no_detail,
    R.string.localizable_error_device_unsupported_command,
    R.string.localizable_error_device_not_found,
    R.string.localizable_error_device_storage_full,
    R.string.localizable_error_device_invalid_state,
    R.string.localizable_error_device_file_system,
    R.string.localizable_error_device_invalid_parameter,
    R.string.localizable_error_device_unknown,
)

private val REMOTE_NODE_ERROR_RESOURCES: Set<Int> = setOf(
    R.string.localizable_error_remote_node_not_connected,
    R.string.localizable_error_remote_node_login_failed,
    R.string.localizable_error_remote_node_send_failed,
    R.string.localizable_error_remote_node_invalid_response,
    R.string.localizable_error_remote_node_permission_denied,
    R.string.localizable_error_remote_node_timeout,
    R.string.localizable_error_remote_node_session_not_found,
    R.string.localizable_error_remote_node_password_not_found,
    R.string.localizable_error_remote_node_invalid_password_length,
    R.string.localizable_error_remote_node_flood_routed,
    R.string.localizable_error_remote_node_path_discovery_failed,
    R.string.localizable_error_remote_node_contact_not_found,
    R.string.localizable_error_remote_node_radio_contacts_full,
    R.string.localizable_error_remote_node_cancelled,
    R.string.localizable_error_remote_node_invalid_sensor_setting,
    R.string.localizable_error_remote_node_sensor_setting_rejected,
    R.string.localizable_error_remote_node_sensor_outcome_unknown,
) + MESH_ERROR_RESOURCES

@Composable
fun rememberRemoteNodeErrorText(): (Throwable) -> String? = rememberMappedErrorText(
    REMOTE_NODE_ERROR_RESOURCES,
    { it as? RemoteNodeError },
    RemoteNodeError::messageResource,
    RemoteNodeError::messageFormatArgs,
)

fun nodeAuthSurfaceText(
    remote: (Throwable) -> String?,
    bridge: (Throwable) -> String?,
    unmapped: String,
): (Throwable) -> String = { error -> remote(error) ?: bridge(error) ?: unmapped }

@Composable
fun rememberNodeAuthErrorText(): (Throwable) -> String {
    val remote = rememberRemoteNodeErrorText()
    val bridge = rememberMeshBridgeErrorText()
    val unmapped = stringResource(R.string.contacts_common_error_occurred)
    return remember(remote, bridge, unmapped) { nodeAuthSurfaceText(remote, bridge, unmapped) }
}

fun resolveRemoteNodeErrorText(context: Context, error: Throwable): String? = resolveMappedErrorText(
    context = context,
    error = error,
    select = { it as? RemoteNodeError },
    resource = RemoteNodeError::messageResource,
    args = RemoteNodeError::messageFormatArgs,
)

fun resolveNodeAuthErrorText(context: Context, error: Throwable): String = resolveRemoteNodeErrorText(context, error)
    ?: resolveMeshBridgeErrorText(context, error)
    ?: context.getString(R.string.contacts_common_error_occurred)

@Composable
fun RemoteSectionHeader(
    title: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    isLoading: Boolean,
    onReload: (() -> Unit)?,
    reloadAccessibilityLabel: String? = null,
    reloadEnabled: Boolean = true,
    isRadioReady: Boolean = true,
    figure: String? = null,
) {
    val description = stringResource(
        if (expanded) {
            R.string.android_chats_message_action_expanded
        } else {
            R.string.android_chats_message_action_collapsed
        },
    )
    val reloadActionsEnabled = isRadioReady && reloadEnabled
    ListItem(
        trailingContent = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(HEADER_ACTION_GAP),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (figure != null) {
                    Text(
                        text = figure,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (expanded) {
                    when {
                        isLoading -> CircularProgressIndicator(
                            modifier = Modifier.size(SPINNER_SIZE),
                            strokeWidth = SPINNER_STROKE,
                        )
                        onReload != null -> AppIconButton(
                            icon = AppIcons.Refresh,
                            contentDescription = reloadAccessibilityLabel
                                ?: stringResource(R.string.remotenodes_remote_nodes_status_refresh),
                            onClick = onReload,
                            enabled = reloadActionsEnabled,
                            modifier = Modifier.radioConnectionHint(isRadioReady),
                            tint = gatedContentColor(reloadActionsEnabled, LocalContentColor.current),
                        )
                    }
                }
                Icon(
                    painter = painterResource(if (expanded) AppIcons.KeyboardArrowUp else AppIcons.ExpandMore),
                    contentDescription = null,
                )
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .semantics { stateDescription = description }
            .clickable(role = Role.Button) { onExpandedChange(!expanded) },
    ) { Text(title) }
}

private val HEADER_ACTION_GAP = 8.dp
private val SPINNER_SIZE = 20.dp
private val SPINNER_STROKE = 2.dp

private val RADIO_RESTART_WARNING_CORNER = 8.dp
private val RADIO_RESTART_WARNING_PADDING = 12.dp
private val RADIO_RESTART_WARNING_ICON_SIZE = 20.dp
private val RADIO_RESTART_WARNING_ICON_SPACING = 8.dp
private const val RADIO_RESTART_WARNING_BACKGROUND_ALPHA = 0.1f

@Composable
fun RadioRestartWarning(text: String, modifier: Modifier = Modifier) {
    val tint = MaterialTheme.colorScheme.tertiary
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(RADIO_RESTART_WARNING_CORNER))
            .background(tint.copy(alpha = RADIO_RESTART_WARNING_BACKGROUND_ALPHA))
            .padding(RADIO_RESTART_WARNING_PADDING),
        horizontalArrangement = Arrangement.spacedBy(RADIO_RESTART_WARNING_ICON_SPACING),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(AppIcons.Warning),
            contentDescription = null,
            modifier = Modifier.size(RADIO_RESTART_WARNING_ICON_SIZE),
            tint = tint,
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
fun RegionDeleteButton(
    isRadioReady: Boolean,
    deleteEnabled: Boolean,
    isRemovingRegion: Boolean,
    onRemove: () -> Unit,
) {
    val enabled = deleteEnabled && !isRemovingRegion
    AppIconButton(
        icon = AppIcons.Delete,
        contentDescription = stringResource(R.string.localizable_common_delete),
        onClick = onRemove,
        enabled = enabled,
        modifier = Modifier.radioConnectionHint(isRadioReady),
        tint = if (enabled) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.error.copy(alpha = DISABLED_CONTENT_ALPHA)
        },
    )
}

@Composable
fun RemoteSettingsLocationHost(
    loadKey: Any,
    onLoad: () -> Unit,
    latitudeText: String,
    longitudeText: String,
    locationService: LocationService?,
    isRadioReady: Boolean,
    onSave: (latitude: Double, longitude: Double) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (openLocationPicker: () -> Unit) -> Unit,
) {
    var showLocationPicker by remember { mutableStateOf(false) }
    LaunchedEffect(loadKey) { onLoad() }
    if (
        LocationPickerCover(
            visible = showLocationPicker,
            latitudeText = latitudeText,
            longitudeText = longitudeText,
            locationService = locationService,
            isRadioReady = isRadioReady,
            onSave = onSave,
            onCancel = { showLocationPicker = false },
            modifier = modifier,
        )
    ) {
        return
    }
    content { showLocationPicker = true }
}

enum class AdminManagementTab { SETTINGS, CLI, TELEMETRY }

@StringRes internal fun AdminManagementTab.labelResource(): Int = when (this) {
    AdminManagementTab.SETTINGS -> R.string.remotenodes_remote_nodes_settings_tab_settings
    AdminManagementTab.CLI -> R.string.remotenodes_remote_nodes_settings_tab_cli
    AdminManagementTab.TELEMETRY -> R.string.remotenodes_remote_nodes_settings_tab_telemetry
}

@Composable
fun AdminManagementTabRow(
    selected: AdminManagementTab,
    tabs: List<AdminManagementTab> = AdminManagementTab.entries,
    onSelect: (AdminManagementTab) -> Unit,
) {
    val picker = stringResource(R.string.remotenodes_remote_nodes_settings_tab_picker)
    val selectedIndex = tabs.indexOf(selected).coerceAtLeast(0)
    SecondaryTabRow(
        selectedTabIndex = selectedIndex,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = picker },
    ) {
        tabs.forEach { entry ->
            Tab(
                selected = selected == entry,
                onClick = { onSelect(entry) },
                text = {
                    Text(
                        stringResource(entry.labelResource()),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
    }
}

@StringRes fun MeshError.messageResource(): Int = when (this) {
    is MeshError.Timeout -> R.string.localizable_error_mesh_core_timeout
    is MeshError.Preempted -> R.string.localizable_error_mesh_core_preempted
    is MeshError.NotConnected -> R.string.localizable_error_mesh_core_not_connected
    is MeshError.ConnectionLost -> R.string.localizable_error_mesh_core_connection_lost_no_detail
    is MeshError.DeviceError -> MeshBridgeErrorMessage.deviceResource(code)
}

fun MeshError.messageFormatArgs(): List<Any> = when {
    this is MeshError.DeviceError && messageResource() == R.string.localizable_error_device_unknown ->
        listOf(code)
    else -> emptyList()
}

@Immutable
data class NeighborChartTarget(val name: String, val prefix: ByteArray) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NeighborChartTarget) return false
        return name == other.name && prefix.contentEquals(other.prefix)
    }

    override fun hashCode(): Int = 31 * name.hashCode() + prefix.contentHashCode()
}

object NodeRoutePathLogic {
    data class ResolvedPathHop(val index: Int, val hex: String, val resolution: NodeNameResolution)

    fun summaryText(contact: ContactDto, floodLabel: String, directLabel: String): String = when {
        contact.isFloodRouted -> floodLabel
        contact.pathHops.isEmpty() -> directLabel
        else -> contact.pathString
    }

    fun resolveHops(
        contact: ContactDto,
        contacts: List<ContactDto>,
        unknownHopLabel: String,
        discovered: List<DiscoveredNodeRecord> = emptyList(),
        userLocation: UserLocation? = null,
    ): List<ResolvedPathHop> {
        if (contact.isFloodRouted) return emptyList()
        val hops = contact.pathHops
        if (hops.isEmpty()) return emptyList()
        val repeaters = contacts.filter {
            ContactType.fromRaw(it.typeRawValue) == ContactType.REPEATER
        }
        val discoveredRepeaters = discovered.filter { it.contactType == ContactType.REPEATER }
        return hops.mapIndexed { index, hop ->
            ResolvedPathHop(
                index = index,
                hex = hop.hex,
                resolution = resolveHop(hop, repeaters, discoveredRepeaters, userLocation, unknownHopLabel),
            )
        }
    }

    private fun resolveHop(
        hop: PathHop,
        repeaters: List<ContactDto>,
        discoveredRepeaters: List<DiscoveredNodeRecord>,
        userLocation: UserLocation?,
        unknownHopLabel: String,
    ): NodeNameResolution {
        val resolution = NeighborPrefixResolver.resolve(hop.raw, repeaters, discoveredRepeaters, userLocation)
        return if (resolution.matchKind == NodeNameMatchKind.UNRESOLVED) {
            NodeNameResolution(displayName = unknownHopLabel, matchKind = NodeNameMatchKind.UNRESOLVED)
        } else {
            resolution
        }
    }
}

val NODE_SETTINGS_NUMBER_KEYBOARD = KeyboardOptions(
    keyboardType = KeyboardType.Number,
    imeAction = ImeAction.Done,
)

val NODE_SETTINGS_DECIMAL_KEYBOARD = KeyboardOptions(
    keyboardType = KeyboardType.Decimal,
    imeAction = ImeAction.Done,
)

val NODE_SETTINGS_COORDINATE_KEYBOARD = KeyboardOptions(
    keyboardType = KeyboardType.DecimalSigned,
    imeAction = ImeAction.Done,
)

fun identityCoordinateKeyboard(): KeyboardOptions = NODE_SETTINGS_COORDINATE_KEYBOARD

val NODE_SETTINGS_PASSWORD_KEYBOARD = KeyboardOptions(
    keyboardType = KeyboardType.Password,
    imeAction = ImeAction.Done,
)

fun nodeSettingsDoneKeyboardActions(focusManager: FocusManager): KeyboardActions =
    KeyboardActions(onDone = { focusManager.clearFocus() })
