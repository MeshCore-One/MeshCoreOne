package one.meshcore.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import one.meshcore.connection.BleAvailability
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.SavedRadioDevice
import one.meshcore.connection.ScannedDevice
import one.meshcore.connection.bleScanRssiForHandle
import one.meshcore.connection.bleSignalTier
import one.meshcore.connection.wifiShortDescription
import one.meshcore.connection.wordResource
import one.meshcore.core.resources.R
import one.meshcore.settings.ui.DISABLED_CONTENT_ALPHA
import one.meshcore.settings.ui.gatedContentColor
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McMenuItem

@Composable
fun ConnectRadioBody(
    modifier: Modifier,
    savedDevices: List<SavedRadioDevice>,
    needsSetup: List<CompanionAssociation>,
    connecting: Boolean,
    showScanSection: Boolean,
    error: String?,
    availability: BleAvailability,
    sortedScan: List<ScannedDevice>,
    onSavedSelect: (SavedRadioDevice) -> Unit,
    onSavedDelete: (SavedRadioDevice) -> Unit,
    onSavedEdit: (SavedRadioDevice) -> Unit,
    onScanSelect: (String) -> Unit,
    onRequestBluetooth: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onOpenLocationSettings: () -> Unit = onOpenSettings,
    onShowWiFi: () -> Unit,
    onShowScan: () -> Unit,
    onSetup: (CompanionAssociation) -> Unit,
    onShowHelp: () -> Unit,
) {
    val showingEmpty = shouldShowConnectRadioEmptyState(
        savedCount = savedDevices.size,
        showScanSection = showScanSection,
        needsSetupCount = needsSetup.size,
        connecting = connecting,
    )
    Column(modifier = modifier.fillMaxSize()) {
        if (showingEmpty) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubHorizontalPadding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
            ) {
                Icon(
                    painter = painterResource(CONNECT_RADIO_EMPTY_ICON),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
                )
                Text(
                    text = stringResource(R.string.settings_device_selection_no_paired_devices),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.settings_device_selection_no_paired_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            Column(
                modifier = preferenceHubFormScroll(),
                verticalArrangement = Arrangement.spacedBy(SECTION_GAP),
            ) {
                Text(
                    text = stringResource(
                        if (savedDevices.isEmpty()) {
                            R.string.onboarding_device_scan_subtitle
                        } else {
                            R.string.android_settings_device_selection_select_to_reconnect
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding),
                )

                if (savedDevices.isNotEmpty() || needsSetup.isNotEmpty()) {
                    val signalByHandle = sortedScan.mapNotNull { scan -> scan.rssi?.let { scan.id to it } }.toMap()
                    PreferenceHubSegmentedGroup(
                        title = stringResource(R.string.settings_device_selection_previously_paired),
                    ) {
                        savedDeviceRows(
                            devices = savedDevices,
                            connecting = connecting,
                            signalByHandle = signalByHandle,
                            onSelect = onSavedSelect,
                            onDelete = onSavedDelete,
                            onEdit = onSavedEdit,
                        )
                        needsSetupDeviceRows(
                            accessories = needsSetup,
                            connecting = connecting,
                            onSetup = onSetup,
                        )
                    }
                    if (needsSetup.isNotEmpty()) {
                        PreferenceHubFooter(
                            text = stringResource(
                                if (needsSetup.size == 1) {
                                    R.string.settings_device_selection_setup_footer
                                } else {
                                    R.string.settings_device_selection_setup_footer_plural
                                },
                            ),
                        )
                    }
                }

                if (connecting) {
                    StatusSpinner(stringResource(R.string.localizable_common_status_connecting))
                } else if (showScanSection) {
                    ScanStatusBody(
                        availability = availability,
                        connecting = connecting,
                        devices = sortedScan,
                        onRequestBluetooth = onRequestBluetooth,
                        onOpenSettings = onOpenSettings,
                        onOpenBluetoothSettings = onOpenBluetoothSettings,
                        onOpenLocationSettings = onOpenLocationSettings,
                        onSelect = onScanSelect,
                    )
                }

                error?.let { FormErrorRow(it, Modifier.padding(horizontal = PreferenceHubHorizontalPadding)) }
            }
        }

        val actionHorizontalPadding = Modifier.padding(horizontal = PreferenceHubHorizontalPadding)
        if (!showScanSection) {
            ConnectRadioActionButton(
                text = stringResource(
                    if (savedDevices.isEmpty()) {
                        R.string.settings_device_selection_scan_for_devices
                    } else {
                        R.string.settings_device_selection_scan_bluetooth
                    },
                ),
                icon = CONNECT_RADIO_SCAN_ICON,
                enabled = !connecting,
                onClick = onShowScan,
                modifier = actionHorizontalPadding,
            )
        }
        ConnectRadioActionButton(
            text = stringResource(R.string.settings_device_selection_connect_via_wifi),
            icon = CONNECT_RADIO_WIFI_ICON,
            enabled = !connecting,
            filled = false,
            onClick = onShowWiFi,
            modifier = actionHorizontalPadding,
        )
        TextButton(
            onClick = onShowHelp,
            enabled = !connecting,
            modifier = Modifier.fillMaxWidth().then(actionHorizontalPadding),
        ) {
            Text(stringResource(R.string.onboarding_device_scan_device_not_appearing))
        }
    }
}

internal val CONNECT_RADIO_EMPTY_ICON get() = AppIcons.CellTowerOff

internal val CONNECT_RADIO_WIFI_ICON get() = AppIcons.Wifi

internal val CONNECT_RADIO_SCAN_ICON get() = AppIcons.CellTower

@Composable
private fun ConnectRadioActionButton(
    text: String,
    @DrawableRes icon: Int,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    filled: Boolean = true,
) {
    val content: @Composable () -> Unit = {
        ButtonIconLabel(text, icon)
    }
    if (filled) {
        Button(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier.fillMaxWidth(),
            content = { content() },
        )
    } else {
        OutlinedButton(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier.fillMaxWidth(),
            content = { content() },
        )
    }
}

private val SECTION_GAP = 12.dp

fun shouldDismissConnectSheetAfterReady(
    startedConnect: Boolean,
    sawNonReady: Boolean,
    connectInFlight: Boolean = false,
): Boolean = startedConnect && sawNonReady && !connectInFlight

// Android BLE scanning while a GATT link is up commonly drops the radio, so only auto-start
// when no session is live or in flight.
fun shouldAutoStartConnectSheetBleScan(connectionState: RadioConnectionState): Boolean = !connectionState.isRadioLinked

fun shouldDismissConnectSheetAfterAttempt(success: Boolean, dismissOnFailure: Boolean): Boolean =
    success || dismissOnFailure

fun shouldReleaseConnectSheetPairingLatch(startedConnect: Boolean): Boolean = !startedConnect

fun shouldShowConnectRadioEmptyState(
    savedCount: Int,
    showScanSection: Boolean,
    needsSetupCount: Int = 0,
    connecting: Boolean = false,
): Boolean = savedCount == 0 && needsSetupCount == 0 && !showScanSection && !connecting

fun savedWifiEditDraft(device: SavedRadioDevice): Pair<String, Int>? {
    val wifi = device.wifi ?: return null
    return wifi.host to wifi.port
}

fun savedBleDeviceIsUnreachable(connectsViaWiFi: Boolean, rssi: Int?): Boolean = !connectsViaWiFi && rssi == null

fun savedBleRowIsEnabled(connecting: Boolean, isConnectable: Boolean, unreachable: Boolean): Boolean =
    !connecting && isConnectable && !unreachable

data class SavedDeviceSpeech(val status: String, val label: String)

data class SavedDeviceSpeechInput(
    val unreachable: Boolean,
    val deviceName: String,
    val methodLabel: String,
    val outOfRange: String,
    val labelTemplate: String,
    val tierWord: String?,
)

fun savedDeviceSpeech(input: SavedDeviceSpeechInput): SavedDeviceSpeech {
    val status = when {
        input.unreachable -> input.outOfRange
        input.tierWord != null -> "${input.methodLabel}, ${input.tierWord}"
        else -> input.methodLabel
    }
    val label = formatTemplate(input.labelTemplate, listOf(input.deviceName, status))
    return SavedDeviceSpeech(status, label)
}

@Composable
fun scannedDeviceAccessibilityLabel(name: String, rssi: Int?): String {
    val signalWord = rssi?.let { stringResource(bleSignalTier(it).wordResource()) }
    return scannedDeviceSpokenLabel(
        name = name,
        signalWord = signalWord,
        outOfRange = stringResource(R.string.settings_device_selection_accessibility_out_of_range_hint),
        template = stringResource(R.string.settings_device_selection_accessibility_device_label),
    )
}

fun scannedDeviceSpokenLabel(name: String, signalWord: String?, outOfRange: String, template: String): String =
    formatTemplate(template, listOf(name, signalWord ?: outOfRange))

data class ConnectResult(val success: Boolean, val message: String? = null)

internal fun connectFailureMessage(
    error: Throwable,
    transportErrorText: (Throwable) -> String?,
    fallback: (Throwable) -> String,
): String = transportErrorText(error) ?: fallback(error)

@Suppress("TooGenericExceptionCaught")
suspend fun runHandedOffConnect(connect: suspend () -> Unit) {
    try {
        connect()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
    }
}

@Suppress("TooGenericExceptionCaught")
suspend fun runConnect(
    connect: suspend () -> Unit,
    transportErrorText: (Throwable) -> String?,
    fallbackErrorText: (Throwable) -> String,
): ConnectResult = try {
    connect()
    ConnectResult(success = true)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    ConnectResult(
        success = false,
        message = connectFailureMessage(error, transportErrorText, fallbackErrorText),
    )
}

private fun PreferenceHubSegmentedScope.savedDeviceRows(
    devices: List<SavedRadioDevice>,
    connecting: Boolean,
    signalByHandle: Map<String, Int>,
    onSelect: (SavedRadioDevice) -> Unit,
    onDelete: (SavedRadioDevice) -> Unit,
    onEdit: (SavedRadioDevice) -> Unit,
) {
    devices.forEach { device ->
        row(key = device.radioId) {
            SavedDeviceRow(
                device = device,
                connecting = connecting,
                signalByHandle = signalByHandle,
                onSelect = onSelect,
                onDelete = onDelete,
                onEdit = onEdit,
            )
        }
    }
}

@Composable
private fun SavedDeviceRow(
    device: SavedRadioDevice,
    connecting: Boolean,
    signalByHandle: Map<String, Int>,
    onSelect: (SavedRadioDevice) -> Unit,
    onDelete: (SavedRadioDevice) -> Unit,
    onEdit: (SavedRadioDevice) -> Unit,
) {
    val bleLabel = stringResource(R.string.settings_device_selection_bluetooth)
    val deleteLabel = stringResource(R.string.localizable_common_delete)
    val editLabel = stringResource(R.string.localizable_common_edit)
    val selectAction = stringResource(R.string.android_settings_device_selection_accessibility_select_action)
    val labelTemplate = stringResource(R.string.settings_device_selection_accessibility_device_label)
    val outOfRange = stringResource(R.string.settings_device_selection_accessibility_out_of_range_hint)
    val methodLabel = device.wifi?.let { wifiShortDescription(it) } ?: bleLabel
    val rssi = bleScanRssiForHandle(device.bleHandle, signalByHandle)
    val unreachable = savedBleDeviceIsUnreachable(device.connectsViaWiFi, rssi)
    val enabled = savedBleRowIsEnabled(
        connecting = connecting,
        isConnectable = device.isConnectable,
        unreachable = unreachable,
    )
    val tier = rssi?.let { bleSignalTier(it) }
    val supporting = methodLabel
    val speech = savedDeviceSpeech(
        SavedDeviceSpeechInput(
            unreachable = unreachable,
            deviceName = device.name,
            methodLabel = methodLabel,
            outOfRange = outOfRange,
            labelTemplate = labelTemplate,
            tierWord = tier?.let { stringResource(it.wordResource()) },
        ),
    )
    ListItem(
        leadingContent = { DeviceTransportGlyph(viaWifi = device.connectsViaWiFi, enabled = enabled) },
        supportingContent = {
            Text(
                supporting,
                color = if (enabled) {
                    Color.Unspecified
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DISABLED_CONTENT_ALPHA)
                },
            )
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (tier != null) SignalBars(tier, enabled = enabled)
                if (savedWifiEditDraft(device) != null) {
                    AppIconButton(
                        icon = AppIcons.Edit,
                        contentDescription = editLabel,
                        onClick = { onEdit(device) },
                        enabled = !connecting,
                        tint = gatedContentColor(!connecting, LocalContentColor.current),
                    )
                }
                AppIconButton(
                    icon = AppIcons.Delete,
                    contentDescription = deleteLabel,
                    onClick = { onDelete(device) },
                    enabled = !connecting,
                    tint = gatedContentColor(!connecting, LocalContentColor.current),
                )
                if (device.wifi != null && !device.bleHandle.isNullOrBlank()) {
                    ConnectionChoiceMenu(
                        bluetoothAdvertising = rssi != null,
                        enabled = !connecting,
                        onBluetooth = { onSelect(device.copy(wifi = null)) },
                        onWifi = { onSelect(device.copy(bleMac = null)) },
                    )
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MIN_HIT_TARGET)
            .alpha(if (unreachable) UNREACHABLE_SAVED_ROW_ALPHA else 1f)
            .clickable(enabled = enabled, onClickLabel = selectAction) { onSelect(device) }
            .semantics {
                contentDescription = speech.label
            },
    ) {
        Text(
            device.name,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (enabled) {
                Color.Unspecified
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
            },
        )
    }
}

private fun PreferenceHubSegmentedScope.needsSetupDeviceRows(
    accessories: List<CompanionAssociation>,
    connecting: Boolean,
    onSetup: (CompanionAssociation) -> Unit,
) {
    accessories.forEach { accessory ->
        row(key = "setup_${accessory.handle}") {
            NeedsSetupDeviceRow(
                accessory = accessory,
                connecting = connecting,
                onSetup = onSetup,
            )
        }
    }
}

@Composable
private fun NeedsSetupDeviceRow(
    accessory: CompanionAssociation,
    connecting: Boolean,
    onSetup: (CompanionAssociation) -> Unit,
) {
    val setupTitle = stringResource(R.string.settings_device_selection_setup)
    val setupHint = stringResource(R.string.settings_device_selection_accessibility_setup_hint)
    val labelTemplate = stringResource(R.string.android_settings_device_selection_accessibility_setup_label)
    val spoken = formatTemplate(labelTemplate, listOf(accessory.name))
    val setupEnabled = !connecting
    ListItem(
        leadingContent = { DeviceTransportGlyph(viaWifi = false, enabled = setupEnabled) },
        trailingContent = {
            FilledTonalButton(
                onClick = { onSetup(accessory) },
                enabled = setupEnabled,
            ) {
                Text(setupTitle)
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MIN_HIT_TARGET)
            .clickable(enabled = setupEnabled, onClickLabel = setupTitle) { onSetup(accessory) }
            .semantics {
                contentDescription = spoken
                stateDescription = setupHint
            },
    ) {
        Text(
            accessory.name,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (setupEnabled) {
                Color.Unspecified
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
            },
        )
    }
}

@Composable
internal fun ScanStatusBody(
    availability: BleAvailability,
    connecting: Boolean,
    devices: List<ScannedDevice>,
    onRequestBluetooth: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onOpenLocationSettings: () -> Unit = onOpenSettings,
    onSelect: (String) -> Unit,
) {
    if (connecting) return
    val title = stringResource(R.string.onboarding_device_scanner_title)
    val remedy = bleScanRemedy(availability)
    if (remedy == null && devices.isNotEmpty()) {
        PreferenceHubSegmentedGroup(title = title) {
            devices.forEach { device ->
                row(key = device.id) {
                    DeviceListRow(device = device, onSelect = onSelect)
                }
            }
        }
    } else {
        PreferenceHubCard(title = title) {
            if (remedy == null) {
                BleScanScanningContent()
            } else {
                BleScanRemedyContent(
                    remedy = remedy,
                    onRequestBluetooth = onRequestBluetooth,
                    onOpenSettings = onOpenSettings,
                    onOpenBluetoothSettings = onOpenBluetoothSettings,
                    onOpenLocationSettings = onOpenLocationSettings,
                )
            }
        }
    }
}

@Composable
internal fun StatusSpinner(label: String) {
    ListItem(
        trailingContent = {
            CircularProgressIndicator(
                modifier = Modifier.size(SPINNER_SIZE),
                strokeWidth = 2.dp,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    ) { Text(label) }
}

@Composable
private fun DeviceListRow(device: ScannedDevice, onSelect: (String) -> Unit) {
    val unknown = stringResource(R.string.onboarding_device_scanner_unknown_device)
    val name = device.name ?: unknown
    val rowLabel = scannedDeviceAccessibilityLabel(name, device.rssi)
    val selectAction = stringResource(R.string.android_settings_device_selection_accessibility_select_action)
    ListItem(
        leadingContent = { DeviceTransportGlyph(viaWifi = false) },
        trailingContent = device.rssi?.let { rssi -> { SignalBars(bleSignalTier(rssi)) } },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MIN_HIT_TARGET)
            .clickable(onClickLabel = selectAction) { onSelect(device.id) }
            .semantics { contentDescription = rowLabel },
    ) { Text(name) }
}

private val SPINNER_SIZE = 20.dp
private val MIN_HIT_TARGET = 48.dp
private const val UNREACHABLE_SAVED_ROW_ALPHA = 0.4f

@Composable
private fun ConnectionChoiceMenu(
    bluetoothAdvertising: Boolean,
    enabled: Boolean,
    onBluetooth: () -> Unit,
    onWifi: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        AppIconButton(
            icon = AppIcons.MoreVert,
            contentDescription = stringResource(R.string.settings_device_selection_change_connection),
            onClick = { expanded = true },
            enabled = enabled,
            tint = gatedContentColor(enabled, LocalContentColor.current),
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            McMenuItem(
                text = stringResource(R.string.settings_device_selection_bluetooth),
                enabled = bluetoothAdvertising,
                onClick = {
                    expanded = false
                    onBluetooth()
                },
            )
            McMenuItem(
                text = stringResource(R.string.settings_device_selection_wifi),
                selected = true,
                onClick = {
                    expanded = false
                    onWifi()
                },
            )
        }
    }
}
