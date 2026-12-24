package one.meshcore.onboarding

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.ScannedDevice
import one.meshcore.connection.bleSignalTier
import one.meshcore.core.resources.R
import one.meshcore.settings.ui.DISABLED_CONTENT_ALPHA
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.BleScanRemedyContent
import one.meshcore.ui.BleScanScanningContent
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.DeviceTransportGlyph
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.OnboardingPermission
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.SignalBars
import one.meshcore.ui.WiFiConnectDialog
import one.meshcore.ui.bleScanRemedy
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.scannedDeviceAccessibilityLabel
import one.meshcore.ui.startBleScanRequestingPermission

@Composable
internal fun PairStepDialogs(
    dialog: PairDialog?,
    connecting: Boolean,
    openBluetoothSettings: () -> Unit,
    onExplore: () -> Unit,
    onDismiss: () -> Unit,
    onConnectWiFi: (host: String, port: Int) -> Unit,
    companionAssociations: List<CompanionAssociation>,
    onClearStalePairings: () -> Unit,
) {
    when (dialog) {
        PairDialog.NO_DEVICE -> NoDeviceSheet(onConfirm = onExplore, onDismiss = onDismiss)
        PairDialog.DEMO_UNLOCKED -> DemoModeUnlockedAlert(onDismiss = onDismiss)
        PairDialog.WIFI -> WiFiConnectDialog(
            connecting = connecting,
            onDismiss = onDismiss,
            onConnect = onConnectWiFi,
            allowDismissWhileConnecting = true,
        )
        PairDialog.TROUBLESHOOTING -> TroubleshootingDialog(
            onDismiss = onDismiss,
            onOpenBluetoothSettings = openBluetoothSettings,
            associations = companionAssociations,
            onClearStalePairings = onClearStalePairings,
        )
        null -> Unit
    }
}

@Composable
internal fun AlreadyPairedContent(
    onContinue: () -> Unit,
    onBack: () -> Unit,
    showAlreadyPairedMessage: Boolean = true,
) {
    OnboardingScaffold(
        onBack = onBack,
        primary = {
            Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.onboarding_device_scan_continue))
            }
        },
    ) {
        Spacer(Modifier.size(LARGE_SPACING))
        PulsingAntenna()
        StepTitle(
            stringResource(
                if (showAlreadyPairedMessage) {
                    R.string.onboarding_device_scan_already_paired
                } else {
                    R.string.onboarding_device_scan_title
                },
            ),
        )
    }
}

@Composable
internal fun BleDevicePicker(
    viewModel: OnboardingViewModel,
    connecting: Boolean,
    autoRequestPermission: Boolean = true,
    onSelect: (String) -> Unit,
) {
    val uiBridge = LocalActivityUiHost.current
    val bleScan = viewModel.bleScan
    val permissionController = uiBridge.permissions
    val actions = viewModel.actions
    val devices by bleScan.devices.collectAsStateWithLifecycle()
    val availability by bleScan.availability.collectAsStateWithLifecycle()
    val permissions by permissionController.state.collectAsStateWithLifecycle()

    LaunchedEffect(bleScan, permissionController, actions, autoRequestPermission) {
        if (autoRequestPermission) {
            actions.setPairingInProgress(true)
            startBleScanRequestingPermission(permissionController, bleScan)
        } else {
            if (permissions.isGranted(OnboardingPermission.BLUETOOTH)) {
                actions.setPairingInProgress(true)
            }
            bleScan.startScan()
        }
    }
    LaunchedEffect(permissions.isGranted(OnboardingPermission.BLUETOOTH), bleScan, permissionController, actions) {
        if (permissions.isGranted(OnboardingPermission.BLUETOOTH)) {
            actions.setPairingInProgress(true)
            bleScan.stopScan()
            bleScan.startScan()
        }
    }
    DisposableEffect(bleScan, actions) {
        onDispose {
            bleScan.stopScan()
            actions.setPairingInProgress(false)
        }
    }

    val sorted = devices.sortedWith(compareBy({ it.name ?: "" }, { it.id }))
    val remedy = bleScanRemedy(availability)

    if (remedy != null || sorted.isEmpty()) {
        PreferenceHubCard(applyHorizontalPadding = false) {
            if (remedy != null) {
                BleScanRemedyContent(
                    remedy = remedy,
                    onRequestBluetooth = { permissionController.request(OnboardingPermission.BLUETOOTH) },
                    onOpenSettings = uiBridge::openAppSettings,
                    onOpenBluetoothSettings = uiBridge::openBluetoothSettings,
                    onOpenLocationSettings = uiBridge::openLocationSettings,
                )
            } else {
                BleScanScanningContent()
            }
        }
    } else {
        PreferenceHubSegmentedGroup(applyHorizontalPadding = false) {
            sorted.forEach { device ->
                row(key = device.id) {
                    DeviceRow(device, enabled = !connecting, onSelect = onSelect)
                }
            }
        }
    }
}

@Composable
internal fun DeviceRow(device: ScannedDevice, enabled: Boolean, onSelect: (String) -> Unit) {
    val name = device.name ?: stringResource(R.string.onboarding_device_scanner_unknown_device)
    val rowLabel = scannedDeviceAccessibilityLabel(name, device.rssi)
    ListItem(
        modifier = Modifier
            .clickable(enabled = enabled) { onSelect(device.id) }
            .semantics { contentDescription = rowLabel },
        leadingContent = { DeviceTransportGlyph(viaWifi = false, enabled = enabled) },
        trailingContent = device.rssi?.let { rssi ->
            { SignalBars(bleSignalTier(rssi), enabled = enabled) }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    ) {
        Text(
            text = name,
            style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) {
                Color.Unspecified
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
            },
        )
    }
}

@Composable
private fun NoDeviceSheet(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val haptics = rememberAppHaptics()
    ConfirmAlertDialog(
        title = stringResource(R.string.onboarding_no_device_sheet_title),
        message = stringResource(R.string.onboarding_no_device_sheet_body),
        confirmLabel = stringResource(R.string.onboarding_no_device_sheet_confirm),
        dismissLabel = stringResource(R.string.onboarding_no_device_sheet_cancel),
        confirmModifier = Modifier
            .semantics { testTagsAsResourceId = true }
            .testTag("onboarding_no_device_confirm"),
        onConfirm = {
            haptics.selection()
            onConfirm()
        },
        onDismiss = onDismiss,
    )
}

@Composable
private fun DemoModeUnlockedAlert(onDismiss: () -> Unit) {
    AcknowledgedAlertDialog(
        title = stringResource(R.string.onboarding_device_scan_demo_mode_alert_title),
        message = stringResource(R.string.onboarding_device_scan_demo_mode_alert_message),
        confirmLabel = stringResource(R.string.localizable_common_ok),
        onDismiss = onDismiss,
    )
}
