package one.meshcore.ui

import kotlinx.coroutines.launch
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.leftoverCompanionAssociationsForPairing

internal fun ConnectRadioSheetState.reloadSaved(call: ConnectSheetCall) {
    call.scope.launch { call.viewModel.actions.listSavedDevices().also { savedDevices = it } }
}

internal fun ConnectRadioSheetState.currentLeftovers(call: ConnectSheetCall): List<CompanionAssociation> =
    leftoverCompanionAssociationsForPairing(
        associations = call.viewModel.companionDevices?.associations().orEmpty(),
        savedDevices = savedDevices,
        connectionState = call.connectionState(),
        lastConnectedRadioId = lastConnectedId,
    )

internal fun ConnectRadioSheetState.refreshNeedsSetup(call: ConnectSheetCall) {
    needsSetup = currentLeftovers(call)
}

internal suspend fun ConnectRadioSheetState.openConnectSheet(call: ConnectSheetCall) {
    savedDevices = call.viewModel.actions.listSavedDevices()
    lastConnectedId = call.viewModel.actions.lastConnectedRadioId()
    refreshNeedsSetup(call)
    if (shouldAutoStartConnectSheetBleScan(call.connectionState())) {
        startBleScanRequestingPermission(call.uiBridge.permissions, call.viewModel.bleScan)
    }
}

internal fun ConnectRadioSheetState.onConnectionStateChanged(call: ConnectSheetCall) {
    val state = call.connectionState()
    if (!state.isReady) {
        sawNonReady = true
        return
    }
    if (shouldDismissConnectSheetAfterReady(
            startedConnect = startedConnect,
            sawNonReady = sawNonReady,
            connectInFlight = connecting,
        )
    ) {
        call.dismiss()
    }
}

internal fun ConnectRadioSheetState.onBluetoothPermissionGranted(call: ConnectSheetCall, granted: Boolean) {
    if (companionFlowActive) return
    val shouldScan = showScanSection || shouldAutoStartConnectSheetBleScan(call.connectionState())
    if (granted && shouldScan) {
        call.viewModel.bleScan.stopScan()
        call.viewModel.bleScan.startScan()
    }
}

internal fun ConnectRadioSheetState.beginConnect(
    call: ConnectSheetCall,
    dismissOnFailure: Boolean = false,
    dismissWhenStarted: Boolean = false,
    block: suspend () -> Unit,
) {
    if (dismissWhenStarted && startedConnect) return
    if (!prepareScannedDeviceConnect(connecting) { call.stopScan() }) return
    if (dismissWhenStarted) {
        startedConnect = true
        call.launchConnection { runHandedOffConnect(block) }
        call.dismiss()
        return
    }
    startedConnect = true
    call.scope.launch {
        connecting = true
        error = null
        val ok = runConnect(block, call.transportErrorText, call.settingsErrorText)
        if (!ok.success) connecting = false
        if (shouldDismissConnectSheetAfterAttempt(ok.success, dismissOnFailure)) {
            call.dismiss()
        } else {
            error = ok.message
        }
    }
}
