package one.meshcore.settings.ui

import android.os.PowerManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import one.meshcore.connection.ActiveLinkSwitch
import one.meshcore.connection.ConnectionLinkRow
import one.meshcore.connection.ConnectionLinkSnapshot
import one.meshcore.connection.ConnectionSettingsSnapshot
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.TransportType
import one.meshcore.connection.WifiAddressValidator
import one.meshcore.connection.connectionLinkPresentation
import one.meshcore.connection.wifiPortDraftText
import one.meshcore.core.resources.R
import one.meshcore.settings.RadioWifiViewModel
import one.meshcore.settings.linkFacts
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.ConnectedToggleGroup
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubSegmentedScope
import one.meshcore.ui.PreferenceHubValueRow
import one.meshcore.ui.WIFI_HOST_KEYBOARD
import one.meshcore.ui.WIFI_PORT_KEYBOARD
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubEdgeFill
import one.meshcore.ui.preferenceHubScroll
import one.meshcore.ui.radioConnectionHint
import one.meshcore.ui.textFieldClearTrailingIcon
import one.meshcore.ui.wifiHostKeyboardActions
import one.meshcore.ui.wifiPortKeyboardActions

internal fun connectionSnapshotAfterBlePinSaved(
    snapshot: ConnectionSettingsSnapshot?,
    pin: Long,
): ConnectionSettingsSnapshot? = snapshot?.copy(blePin = pin)

internal fun connectionSnapshotAfterWifiSaved(
    snapshot: ConnectionSettingsSnapshot?,
    host: String,
    port: Int,
): ConnectionSettingsSnapshot? = snapshot?.copy(wifiHost = host, wifiPort = port)

@Composable
fun ConnectionSettingsScreen(
    snapshot: ConnectionSettingsSnapshot?,
    connectionState: StateFlow<RadioConnectionState>,
    modifier: Modifier = Modifier,
    onOpenBatteryOptimization: (() -> Unit)? = null,
    onOpenLinkInfo: (TransportType) -> Unit = {},
    onSwitchLink: (suspend (TransportType) -> Unit)? = null,
    activeSwitch: StateFlow<ActiveLinkSwitch?>? = null,
    radioWifiViewModel: RadioWifiViewModel? = null,
) {
    val liveState by connectionState.collectAsStateWithLifecycle()
    val isConnected = liveState.isReady
    val switchFlow = activeSwitch ?: remember { MutableStateFlow(null) }
    val activeRecord by switchFlow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val currentSnapshot = snapshot
    val wifiState = radioWifiViewModel?.state?.collectAsStateWithLifecycle()?.value

    if (currentSnapshot == null && activeRecord == null) {
        Column(modifier.preferenceHubEdgeFill()) {
            UnrestrictedBatteryRow(onOpenBatteryOptimization)
            SettingsNoDeviceEmpty(Modifier.weight(1f).fillMaxWidth())
        }
    } else {
        Column(modifier.preferenceHubScroll()) {
            UnrestrictedBatteryRow(onOpenBatteryOptimization)
            val linkPresentation =
                connectionLinkPresentation(
                    currentSnapshot,
                    activeRecord,
                    radioWifiViewModel?.linkFacts.takeIf {
                        wifiState !=
                            null
                    },
                )
            radioWifiViewModel?.let { RadioWifiRefreshRow(it) }
            val onSwitch: ((TransportType) -> Unit)? = if (onSwitchLink == null) {
                null
            } else {
                { link ->
                    scope.launch { onSwitchLink(link) }
                }
            }
            if (isConnected || linkPresentation.rows.isNotEmpty()) {
                PreferenceHubSegmentedGroup(
                    title = stringResource(R.string.android_settings_device_info_connection_header),
                ) {
                    connectionLinkChoiceRows(
                        presentation = linkPresentation,
                        onOpenInfo = onOpenLinkInfo,
                        onSwitch = onSwitch,
                        liveTransport = currentSnapshot?.transportType.takeIf { isConnected },
                    )
                    if (isConnected && currentSnapshot != null) {
                        row {
                            PreferenceHubValueRow(
                                stringResource(R.string.android_settings_device_info_connection_status),
                                stringResource(R.string.android_settings_device_connected),
                            )
                        }
                        val liveTransportType = currentSnapshot.transportType
                        if (linkPresentation.rows.isEmpty() && liveTransportType != null) {
                            row {
                                val liveTransport = when (liveTransportType) {
                                    TransportType.BLUETOOTH ->
                                        stringResource(R.string.settings_device_selection_bluetooth)
                                    TransportType.WIFI ->
                                        stringResource(R.string.settings_connection_link_wifi)
                                }
                                PreferenceHubValueRow(
                                    stringResource(R.string.android_settings_device_info_connection_header),
                                    liveTransport,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UnrestrictedBatteryRow(onOpenBatteryOptimization: (() -> Unit)?) {
    val open = onOpenBatteryOptimization ?: return
    val context = LocalContext.current
    var isUnrestricted by remember(context) {
        mutableStateOf(isIgnoringBatteryOptimizations(context))
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        isUnrestricted = isIgnoringBatteryOptimizations(context)
    }
    PreferenceHubSegmentedGroup {
        row {
            ListItem(
                supportingContent = isUnrestricted?.let { granted ->
                    {
                        Text(
                            stringResource(
                                if (granted) {
                                    R.string.localizable_accessibility_on
                                } else {
                                    R.string.localizable_accessibility_off
                                },
                            ),
                        )
                    }
                },
                trailingContent = {
                    Icon(
                        painter = painterResource(AppIcons.Link),
                        contentDescription = stringResource(
                            R.string.android_settings_connection_unrestricted_battery_accessibility_hint,
                        ),
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth().clickable(onClick = open),
            ) {
                Text(stringResource(R.string.android_settings_connection_unrestricted_battery_title))
            }
        }
    }
    PreferenceHubFooter(
        stringResource(R.string.android_settings_connection_unrestricted_battery_footer),
    )
}

@Suppress("TooGenericExceptionCaught")
private fun isIgnoringBatteryOptimizations(context: android.content.Context): Boolean? = try {
    val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as? PowerManager
    powerManager?.isIgnoringBatteryOptimizations(context.packageName)
} catch (_: Exception) {
    null
}

private val LINK_CHOICE_MARKER_SIZE = 24.dp

internal fun PreferenceHubSegmentedScope.connectionLinkChoiceRows(
    presentation: ConnectionLinkSnapshot,
    onOpenInfo: (TransportType) -> Unit,
    onSwitch: ((TransportType) -> Unit)?,
    liveTransport: TransportType?,
) {
    presentation.rows.forEach { linkRow ->
        row(key = linkRow.link) {
            ConnectionLinkChoiceRow(
                row = linkRow,
                checked = presentation.checked == linkRow.link,
                live = liveTransport == linkRow.link,
                switching = presentation.target == linkRow.link,
                canTap = onSwitch != null && linkRow.canSwitch && presentation.target == null,
                onOpenInfo = { onOpenInfo(linkRow.link) },
                onSwitch = { onSwitch?.invoke(linkRow.link) },
            )
        }
    }
}

@Composable
private fun ConnectionLinkChoiceRow(
    row: ConnectionLinkRow,
    checked: Boolean,
    live: Boolean,
    switching: Boolean,
    canTap: Boolean,
    onOpenInfo: () -> Unit,
    onSwitch: () -> Unit,
) {
    val title = stringResource(
        if (row.link == TransportType.BLUETOOTH) {
            R.string.settings_bluetooth_header
        } else {
            R.string.settings_connection_link_wifi
        },
    )
    val infoLabel = stringResource(
        if (row.link == TransportType.BLUETOOTH) {
            R.string.settings_connection_link_bluetooth_info
        } else {
            R.string.settings_connection_link_wifi_info
        },
    )
    val inUse = stringResource(R.string.settings_connection_link_in_use)
    val switchingLabel = stringResource(R.string.settings_connection_link_switching)
    val switchHint = stringResource(R.string.settings_connection_link_switch_hint)
    val address = row.address
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        ListItem(
            supportingContent = address?.let { host ->
                {
                    Text(
                        text = host,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics {
                            stateDescription = host.toList().joinToString(separator = " ")
                        },
                    )
                }
            },
            leadingContent = when {
                switching -> {
                    {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .size(LINK_CHOICE_MARKER_SIZE)
                                .semantics { contentDescription = switchingLabel },
                            strokeWidth = 2.dp,
                        )
                    }
                }
                checked -> {
                    {
                        Icon(
                            painter = painterResource(AppIcons.Check),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                else -> null
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier
                .weight(1f)
                .clickable(
                    enabled = canTap,
                    onClickLabel = if (canTap) switchHint else null,
                    onClick = onSwitch,
                )
                .semantics {
                    when {
                        live -> stateDescription = inUse
                        switching -> stateDescription = switchingLabel
                    }
                },
        ) { Text(title) }
        IconButton(onClick = onOpenInfo) {
            Icon(
                painter = painterResource(AppIcons.Info),
                contentDescription = infoLabel,
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

internal const val PIN_LENGTH = 6
private const val BLE_PIN_MIN = 100_000L
private const val BLE_PIN_MAX = 999_999L

internal enum class PinDialog { SET, CHANGE, REVERT }

@Composable
internal fun PinDialogHost(
    dialog: PinDialog?,
    pinDraft: String,
    onPinDraftChange: (String) -> Unit,
    invalidPinMessage: String,
    onDismiss: () -> Unit,
    onSave: (Long) -> Unit,
    onValidationError: (String) -> Unit,
) {
    when (dialog) {
        PinDialog.SET, PinDialog.CHANGE -> PinEntryDialog(
            isChange = dialog == PinDialog.CHANGE,
            value = pinDraft,
            onValueChange = onPinDraftChange,
            onCancel = onDismiss,
            onConfirm = {
                val pin = pinDraft.toLongOrNull()
                onDismiss()
                if (pin == null || pin !in BLE_PIN_MIN..BLE_PIN_MAX) {
                    onValidationError(invalidPinMessage)
                } else {
                    onSave(pin)
                }
            },
        )
        PinDialog.REVERT -> ConfirmAlertDialog(
            title = stringResource(R.string.settings_bluetooth_alert_change_pin_type_title),
            message = stringResource(R.string.settings_bluetooth_alert_change_pin_type_message),
            confirmLabel = stringResource(R.string.settings_bluetooth_alert_change),
            dismissLabel = stringResource(R.string.localizable_common_cancel),
            onConfirm = {
                onDismiss()
                onSave(ConnectionSettingsSnapshot.BLE_PIN_FIRMWARE_DEFAULT)
            },
            onDismiss = onDismiss,
        )
        null -> Unit
    }
}

@Composable
private fun PinEntryDialog(
    isChange: Boolean,
    value: String,
    onValueChange: (String) -> Unit,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = {
            Text(
                stringResource(
                    if (isChange) {
                        R.string.settings_bluetooth_alert_change_pin_title
                    } else {
                        R.string.settings_bluetooth_alert_set_pin_title
                    },
                ),
            )
        },
        text = {
            Column {
                Text(
                    text = stringResource(
                        if (isChange) {
                            R.string.settings_bluetooth_alert_change_pin_message
                        } else {
                            R.string.settings_bluetooth_alert_set_pin_message
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                AppOutlinedTextField(
                    value = value,
                    onValueChange = onValueChange,
                    label = { Text(stringResource(R.string.settings_bluetooth_pin_placeholder)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = value.length == PIN_LENGTH,
            ) {
                Text(
                    if (isChange) {
                        stringResource(R.string.settings_bluetooth_change_pin)
                    } else {
                        stringResource(R.string.settings_bluetooth_set_pin)
                    },
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.localizable_common_cancel))
            }
        },
    )
}

private const val PIN_MASK = "••••••"
private val PIN_EYE_GAP = 4.dp

private enum class BluetoothPinType { DEFAULT, CUSTOM }

internal data class BlePinSave(
    val pin: Long,
    val onSavingChange: (Boolean) -> Unit,
    val onError: (String?) -> Unit,
    val onSaved: () -> Unit,
    val retryAlert: RetryAlertState,
    val settingsErrorText: (Throwable) -> String,
) {
    override fun toString(): String = "BlePinSave(pin=[REDACTED])"
}

internal fun launchBlePinSave(scope: CoroutineScope, save: (suspend (Long) -> Unit)?, request: BlePinSave) {
    val write = save ?: return
    request.onSavingChange(true)
    request.onError(null)
    scope.launchRetryableSettingsWrite(
        report = SettingsWriteReport(
            retryAlert = request.retryAlert,
            onError = request.onError,
            settingsErrorText = request.settingsErrorText,
            onRetry = { launchBlePinSave(scope, save, request) },
            onMaxRetriesExceeded = {
            },
        ),
        onFinished = { request.onSavingChange(false) },
    ) {
        write(request.pin)
        request.onSaved()
    }
}

@Composable
internal fun BluetoothPinSection(
    snapshot: ConnectionSettingsSnapshot,
    canWrite: Boolean,
    isRadioReady: Boolean,
    isSaving: Boolean,
    onSaveBlePin: (suspend (Long) -> Unit)?,
    onSavingChange: (Boolean) -> Unit,
    onError: (String?) -> Unit,
    onPinSaved: (Long) -> Unit,
    retryAlert: RetryAlertState,
) {
    var openDialog by remember { mutableStateOf<PinDialog?>(null) }
    var pinDraft by remember { mutableStateOf("") }
    var isPinVisible by remember(snapshot.blePin) { mutableStateOf(false) }
    val invalidPinMessage = stringResource(R.string.settings_bluetooth_error_invalid_pin)
    val settingsErrorText = rememberSettingsErrorText()
    val scope = rememberCoroutineScope()
    val selectedType = if (snapshot.isCustomBlePin) BluetoothPinType.CUSTOM else BluetoothPinType.DEFAULT
    val blePinControlsEnabled = isRadioReady && !isSaving

    PreferenceHubCard(
        title = stringResource(R.string.settings_bluetooth_header),
    ) {
        if (canWrite) {
            Text(
                text = stringResource(R.string.settings_bluetooth_pin_type),
                style = MaterialTheme.typography.bodySmall,
                color = gatedContentColor(
                    blePinControlsEnabled,
                    MaterialTheme.colorScheme.onSurfaceVariant,
                ),
                modifier = Modifier.padding(horizontal = PreferenceHubCardPadding, vertical = 8.dp),
            )
            ConnectedToggleGroup(
                items = BluetoothPinType.entries,
                selected = selectedType,
                onSelect = { type ->
                    when (type) {
                        BluetoothPinType.DEFAULT -> {
                            if (selectedType == BluetoothPinType.CUSTOM) openDialog = PinDialog.REVERT
                        }
                        BluetoothPinType.CUSTOM -> {
                            if (selectedType == BluetoothPinType.DEFAULT) {
                                pinDraft = ""
                                openDialog = PinDialog.SET
                            }
                        }
                    }
                },
                enabled = blePinControlsEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubCardPadding)
                    .radioConnectionHint(isRadioReady),
                label = { type ->
                    stringResource(
                        when (type) {
                            BluetoothPinType.DEFAULT -> R.string.settings_bluetooth_pin_type_default
                            BluetoothPinType.CUSTOM -> R.string.settings_bluetooth_pin_type_custom
                        },
                    )
                },
            )
        } else {
            PreferenceHubValueRow(
                stringResource(R.string.settings_bluetooth_pin_type),
                if (snapshot.isCustomBlePin) {
                    stringResource(R.string.settings_bluetooth_pin_type_custom)
                } else {
                    stringResource(R.string.settings_bluetooth_pin_type_default)
                },
            )
        }

        if (snapshot.isCustomBlePin) {
            ListItem(
                trailingContent = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(PIN_EYE_GAP),
                    ) {
                        Text(
                            text = if (isPinVisible) snapshot.blePin.toString() else PIN_MASK,
                            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Icon(
                            painter = painterResource(
                                if (isPinVisible) AppIcons.VisibilityOff else AppIcons.Visibility,
                            ),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { isPinVisible = !isPinVisible },
            ) { Text(stringResource(R.string.settings_bluetooth_current_pin)) }
            if (canWrite) {
                Button(
                    onClick = {
                        pinDraft = ""
                        openDialog = PinDialog.CHANGE
                    },
                    enabled = blePinControlsEnabled,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PreferenceHubCardPadding, vertical = 8.dp)
                        .radioConnectionHint(isRadioReady),
                ) {
                    Text(stringResource(R.string.settings_bluetooth_change_pin))
                }
            }
        }
    }

    if (selectedType == BluetoothPinType.DEFAULT) {
        PreferenceHubFooter(
            stringResource(R.string.settings_bluetooth_default_pin_footer),
        )
    }

    PinDialogHost(
        dialog = openDialog,
        pinDraft = pinDraft,
        onPinDraftChange = { pinDraft = it.filter(Char::isDigit).take(PIN_LENGTH) },
        invalidPinMessage = invalidPinMessage,
        onDismiss = { openDialog = null },
        onSave = { pin ->
            launchBlePinSave(
                scope,
                onSaveBlePin,
                BlePinSave(
                    pin = pin,
                    onSavingChange = onSavingChange,
                    onError = onError,
                    onSaved = { onPinSaved(pin) },
                    retryAlert = retryAlert,
                    settingsErrorText = settingsErrorText,
                ),
            )
        },
        onValidationError = { onError(invalidPinMessage) },
    )
}

private const val WIFI_PORT_DRAFT_MAX_DIGITS = 5

internal fun connectionWifiHasChanges(
    savedHost: String?,
    savedPort: Int?,
    hostDraft: String,
    portDraft: String,
): Boolean = savedHost == null ||
    savedPort == null ||
    hostDraft != savedHost ||
    portDraft != savedPort.toString()

internal data class WifiEndpointSave(
    val isSaving: Boolean,
    val hostDraft: String,
    val portDraft: String,
    val hasChanges: Boolean,
    val invalidHostMessage: String,
    val invalidPortMessage: String,
    val onSavingChange: (Boolean) -> Unit,
    val onReconnectingChange: (Boolean) -> Unit,
    val onError: (String?) -> Unit,
    val onSaved: (host: String, port: Int) -> Unit,
    val settingsErrorText: (Throwable) -> String,
)

@Suppress("TooGenericExceptionCaught")
internal fun launchWifiEndpointSave(
    scope: CoroutineScope,
    save: (suspend (host: String, port: Int) -> Unit)?,
    request: WifiEndpointSave,
) {
    val write = save ?: return
    if (request.isSaving) return
    if (!WifiAddressValidator.isValidHost(request.hostDraft)) {
        request.onError(request.invalidHostMessage)
        return
    }
    val port = request.portDraft.toIntOrNull()
    if (port == null || !WifiAddressValidator.isValidPort(request.portDraft)) {
        request.onError(request.invalidPortMessage)
        return
    }
    if (!request.hasChanges) return
    scope.launch {
        request.onSavingChange(true)
        request.onReconnectingChange(true)
        request.onError(null)
        try {
            write(request.hostDraft, port)
            request.onSaved(request.hostDraft, port)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            request.onError(request.settingsErrorText(error))
        } finally {
            request.onSavingChange(false)
            request.onReconnectingChange(false)
        }
    }
}

@Composable
internal fun WifiSectionSaveButton(reconnecting: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    ) {
        if (reconnecting) {
            FilledButtonProgress()
        }
        Text(
            if (reconnecting) {
                stringResource(R.string.settings_wifi_edit_reconnecting)
            } else {
                stringResource(R.string.settings_wifi_edit_save_changes)
            },
        )
    }
}

@Composable
internal fun ConnectionWifiSection(
    snapshot: ConnectionSettingsSnapshot,
    onSaveWifi: (suspend (host: String, port: Int) -> Unit)?,
    onSnapshotChange: (ConnectionSettingsSnapshot) -> Unit,
) {
    var wifiHostDraft by remember(snapshot.wifiHost) { mutableStateOf(snapshot.wifiHost.orEmpty()) }
    var wifiPortDraft by remember(snapshot.wifiPort) { mutableStateOf(wifiPortDraftText(snapshot.wifiPort)) }
    var isSaving by remember { mutableStateOf(false) }
    var isWifiReconnecting by remember { mutableStateOf(false) }
    var wifiErrorMessage by remember { mutableStateOf<String?>(null) }
    val settingsErrorText = rememberSettingsErrorText()
    val commitScope = rememberCoroutineScope()
    val portFocus = remember { FocusRequester() }
    val invalidPortMessage = stringResource(R.string.settings_wifi_edit_error_invalid_port)
    val invalidHostMessage = stringResource(R.string.localizable_error_wifi_invalid_host)
    val wifiHasChanges = connectionWifiHasChanges(
        snapshot.wifiHost,
        snapshot.wifiPort,
        wifiHostDraft,
        wifiPortDraft,
    )
    val saveRequest = WifiEndpointSave(
        isSaving = isSaving,
        hostDraft = wifiHostDraft,
        portDraft = wifiPortDraft,
        hasChanges = wifiHasChanges,
        invalidHostMessage = invalidHostMessage,
        invalidPortMessage = invalidPortMessage,
        onSavingChange = { isSaving = it },
        onReconnectingChange = { isWifiReconnecting = it },
        onError = { wifiErrorMessage = it },
        onSaved = { host, port ->
            connectionSnapshotAfterWifiSaved(snapshot, host, port)?.let(onSnapshotChange)
        },
        settingsErrorText = settingsErrorText,
    )

    if (snapshot.wifiHost != null || snapshot.wifiPort != null) {
        val notSet = stringResource(R.string.android_value_not_set)
        PreferenceHubSegmentedGroup(
            title = stringResource(R.string.settings_connection_link_wifi),
        ) {
            row {
                PreferenceHubValueRow(
                    label = stringResource(R.string.settings_wifi_address),
                    value = snapshot.wifiHost ?: notSet,
                    monospace = true,
                    besideLabel = true,
                )
            }
            row {
                PreferenceHubValueRow(
                    label = stringResource(R.string.settings_wifi_port),
                    value = snapshot.wifiPort?.toString() ?: notSet,
                    besideLabel = true,
                )
            }
        }
    }
    PreferenceHubFooter(
        text = stringResource(R.string.android_settings_wifi_footer),
    )
    if (onSaveWifi != null) {
        PreferenceHubCard(
            title = stringResource(R.string.settings_wifi_edit_connection_details),
        ) {
            Column(Modifier.padding(PreferenceHubCardPadding)) {
                AppOutlinedTextField(
                    value = wifiHostDraft,
                    onValueChange = { wifiHostDraft = WifiAddressValidator.sanitizeHostInput(it) },
                    label = {
                        Text(stringResource(R.string.onboarding_wifi_connection_ip_address_placeholder))
                    },
                    singleLine = true,
                    keyboardOptions = WIFI_HOST_KEYBOARD,
                    keyboardActions = wifiHostKeyboardActions(portFocus),
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    enabled = !isWifiReconnecting,
                    trailingIcon = textFieldClearTrailingIcon(
                        value = wifiHostDraft,
                        contentDescription = stringResource(
                            R.string.onboarding_wifi_connection_ip_address_clear_accessibility,
                        ),
                        enabled = !isWifiReconnecting,
                        onClear = { wifiHostDraft = "" },
                    ),
                )
                AppOutlinedTextField(
                    value = wifiPortDraft,
                    onValueChange = { wifiPortDraft = it.filter(Char::isDigit).take(WIFI_PORT_DRAFT_MAX_DIGITS) },
                    label = { Text(stringResource(R.string.android_settings_wifi_edit_port_placeholder)) },
                    singleLine = true,
                    keyboardOptions = WIFI_PORT_KEYBOARD,
                    keyboardActions = wifiPortKeyboardActions {
                        launchWifiEndpointSave(commitScope, onSaveWifi, saveRequest)
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).focusRequester(portFocus),
                    enabled = !isWifiReconnecting,
                    trailingIcon = textFieldClearTrailingIcon(
                        value = wifiPortDraft,
                        contentDescription = stringResource(
                            R.string.onboarding_wifi_connection_port_clear_accessibility,
                        ),
                        enabled = !isWifiReconnecting,
                        onClear = { wifiPortDraft = "" },
                    ),
                )
            }
        }
        PreferenceHubFooter(
            stringResource(R.string.settings_wifi_edit_footer),
        )
        wifiErrorMessage?.let { message ->
            NodeConfigErrorLabel(message, icon = AppIcons.Warning)
        }
        WifiSectionSaveButton(
            reconnecting = isWifiReconnecting,
            enabled = !isSaving &&
                WifiAddressValidator.isValidHost(wifiHostDraft) &&
                WifiAddressValidator.isValidPort(wifiPortDraft) &&
                wifiHasChanges,
            onClick = { launchWifiEndpointSave(commitScope, onSaveWifi, saveRequest) },
        )
    }
}
