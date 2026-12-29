package one.meshcore.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.connection.BleMac
import one.meshcore.connection.PairingTarget
import one.meshcore.connection.clearStaleCompanionPairings
import one.meshcore.core.resources.R
import one.meshcore.onboarding.TroubleshootingDialog
import one.meshcore.settings.ui.rememberSettingsErrorText
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.icons.CloseIconButton

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConnectRadioSheet(viewModel: AppRootViewModel, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val uiBridge = LocalActivityUiHost.current
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val devices by viewModel.bleScan.devices.collectAsStateWithLifecycle()
    val availability by viewModel.bleScan.availability.collectAsStateWithLifecycle()
    val sheet = remember { ConnectRadioSheetState(!connectionState.isReady) }
    val permissionState by uiBridge.permissions.state.collectAsStateWithLifecycle()
    val sorted = remember(devices) {
        devices.sortedWith(compareBy({ it.name ?: "" }, { it.id }))
    }
    val transportErrorText = rememberTcpTransportErrorText()
    val settingsErrorText = rememberSettingsErrorText()
    val currentViewModel by rememberUpdatedState(viewModel)
    val currentUiBridge by rememberUpdatedState(uiBridge)
    val currentTransportErrorText by rememberUpdatedState(transportErrorText)
    val currentSettingsErrorText by rememberUpdatedState(settingsErrorText)
    val currentDismiss by rememberUpdatedState(onDismiss)
    val bleScan = viewModel.bleScan
    val companionDevices = viewModel.companionDevices
    val actions = viewModel.actions
    val permissions = uiBridge.permissions
    val connectionUi = viewModel.connectionUi
    val call = remember(scope) {
        ConnectSheetCall(
            scope = scope,
            host = { currentViewModel },
            uiBridge = currentUiBridge,
            transportErrorText = { error -> currentTransportErrorText(error) },
            settingsErrorText = { error -> currentSettingsErrorText(error) },
            dismiss = { currentDismiss() },
            connectionState = { currentViewModel.connectionState.value },
            launchConnection = { work -> currentViewModel.actions.launchConnection(work) },
            stopScan = { currentViewModel.bleScan.stopScan() },
        )
    }

    LaunchedEffect(bleScan, companionDevices, actions) {
        sheet.openConnectSheet(call)
    }
    DisposableEffect(bleScan, companionDevices, actions) {
        onDispose {
            bleScan.stopScan()
            if (shouldReleaseConnectSheetPairingLatch(sheet.startedConnect)) {
                companionDevices?.cancelAssociate()
                actions.setPairingInProgress(false)
            }
        }
    }
    LaunchedEffect(connectionState) {
        sheet.onConnectionStateChanged(call)
    }
    LaunchedEffect(sheet.savedDevices, connectionState, sheet.lastConnectedId, companionDevices) {
        sheet.refreshNeedsSetup(call)
    }
    LaunchedEffect(permissionState.isGranted(OnboardingPermission.BLUETOOTH), bleScan, permissions) {
        sheet.onBluetoothPermissionGranted(
            call,
            permissionState.isGranted(OnboardingPermission.BLUETOOTH),
        )
    }
    LaunchedEffect(connectionUi) {
        sheet.consumePendingCompanionPairing(call)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = SHEET_H_PADDING, end = 4.dp, top = SHEET_V_PADDING),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.settings_device_selection_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            CloseIconButton(
                onClick = { sheet.closeIfIdle(call) },
                enabled = !sheet.connecting,
            )
        }
        ConnectRadioBody(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(vertical = SHEET_V_PADDING),
            savedDevices = sheet.savedDevices,
            needsSetup = sheet.needsSetup,
            connecting = sheet.connecting,
            showScanSection = sheet.showScanSection,
            error = sheet.error.takeIf { !sheet.showWiFi },
            availability = availability,
            sortedScan = sorted,
            onSavedSelect = { device -> sheet.selectSaved(call, device) },
            onSavedDelete = { device -> sheet.pendingForget = device },
            onSavedEdit = { device ->
                sheet.editingWifi = device
                sheet.error = null
                sheet.showWiFi = true
            },
            onScanSelect = { handle ->
                sheet.beginConnect(call, dismissWhenStarted = true) {
                    viewModel.actions.connect(PairingTarget.Ble(BleMac.parse(handle)))
                }
            },
            onRequestBluetooth = { uiBridge.permissions.request(OnboardingPermission.BLUETOOTH) },
            onOpenSettings = uiBridge::openAppSettings,
            onOpenBluetoothSettings = uiBridge::openBluetoothSettings,
            onOpenLocationSettings = uiBridge::openLocationSettings,
            onShowWiFi = {
                sheet.editingWifi = null
                sheet.error = null
                sheet.showWiFi = true
            },
            onShowScan = { sheet.beginCompanionPairing(call) },
            onSetup = { accessory -> sheet.pendingSetup = listOf(accessory) },
            onShowHelp = { sheet.showTroubleshooting = true },
        )
    }

    if (sheet.showWiFi) {
        val wifiDraft = sheet.editingWifi?.let(::savedWifiEditDraft)
        WiFiConnectDialog(
            initialHost = wifiDraft?.first.orEmpty(),
            initialPort = wifiDraft?.second?.toString() ?: DEFAULT_WIFI_PORT,
            isEditing = wifiDraft != null,
            error = sheet.error,
            onDismiss = { sheet.dismissWifiEditorIfIdle() },
            connecting = sheet.connecting,
            onConnect = { host, port ->
                sheet.beginConnect(call) {
                    viewModel.actions.connectViaWiFi(host, port)
                    sheet.showWiFi = false
                    sheet.editingWifi = null
                }
            },
        )
    }
    if (sheet.showTroubleshooting) {
        TroubleshootingDialog(
            onDismiss = { sheet.showTroubleshooting = false },
            onOpenBluetoothSettings = uiBridge::openBluetoothSettings,
            associations = viewModel.companionDevices?.associations().orEmpty(),
            onClearStalePairings = {
                clearStaleCompanionPairings(viewModel.companionDevices?.associations().orEmpty()) { handle ->
                    viewModel.companionDevices?.disassociate(handle)
                }
                sheet.showTroubleshooting = false
            },
        )
    }
    sheet.pendingSetup?.let { accessories ->
        SystemPairingSetupDialog(
            accessories = accessories,
            onForget = { sheet.confirmLeftoverForget(call) },
            onCancel = { sheet.pendingSetup = null },
        )
    }
    sheet.pendingForget?.let { device ->
        ConfirmAlertDialog(
            title = stringResource(R.string.settings_device_selection_forget_this_device),
            message = stringResource(R.string.settings_device_selection_setup_conversations),
            confirmLabel = stringResource(R.string.localizable_common_delete),
            dismissLabel = stringResource(R.string.localizable_common_cancel),
            onConfirm = { sheet.forgetSavedDevice(call, device) },
            onDismiss = { sheet.pendingForget = null },
            confirmButtonColors = ButtonDefaults.textButtonColors(
                contentColor = MaterialTheme.colorScheme.error,
            ),
        )
    }
}

private val SHEET_H_PADDING = 16.dp
private val SHEET_V_PADDING = 8.dp
