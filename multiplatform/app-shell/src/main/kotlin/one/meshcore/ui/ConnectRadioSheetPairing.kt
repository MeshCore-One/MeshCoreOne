package one.meshcore.ui

import kotlinx.coroutines.launch
import one.meshcore.connection.BleMac
import one.meshcore.connection.CompanionAssociateResult
import one.meshcore.connection.FreshCompanionAssociate
import one.meshcore.connection.PairingTarget
import one.meshcore.connection.SavedRadioDevice
import one.meshcore.connection.completeFreshCompanionAssociate
import one.meshcore.connection.prepareCompanionChooser
import one.meshcore.connection.shouldFallBackToInAppBleScan

internal fun ConnectRadioSheetState.showInAppScan(call: ConnectSheetCall, requestPermission: Boolean = true) {
    showScanSection = true
    if (requestPermission) {
        startBleScanRequestingPermission(call.uiBridge.permissions, call.viewModel.bleScan)
    } else {
        call.viewModel.bleScan.startScan()
    }
}

internal suspend fun ConnectRadioSheetState.consumeCompanionAssociateResult(
    call: ConnectSheetCall,
    result: CompanionAssociateResult,
) {
    when (result) {
        is CompanionAssociateResult.Associated -> {
            call.stopScan()
            beginConnect(call, dismissWhenStarted = true) {
                call.viewModel.actions.connect(PairingTarget.Ble(BleMac.parse(result.association.handle)))
            }
        }
        CompanionAssociateResult.Cancelled -> {
            call.viewModel.actions.setPairingInProgress(false)
            if (shouldAutoStartConnectSheetBleScan(call.connectionState())) {
                startBleScanRequestingPermission(call.uiBridge.permissions, call.viewModel.bleScan)
            }
        }
        else -> if (shouldFallBackToInAppBleScan(result)) showInAppScan(call)
    }
    refreshNeedsSetup(call)
}

internal fun ConnectRadioSheetState.beginCompanionPairing(call: ConnectSheetCall) {
    if (connecting || companionFlowActive) return
    call.viewModel.bleScan.stopScan()
    companionFlowActive = true
    call.scope.launch {
        try {
            val leftovers = currentLeftovers(call)
            if (!prepareCompanionChooser(
                    isRadioLinked = call.viewModel.connectionState.value.isRadioLinked,
                    hasLeftovers = leftovers.isNotEmpty(),
                    disconnect = { call.viewModel.actions.disconnectForPairing() },
                    noteWantsConnection = { call.viewModel.actions.noteWantsConnection() },
                )
            ) {
                pendingSetup = leftovers
                refreshNeedsSetup(call)
                return@launch
            }
            call.viewModel.actions.setPairingInProgress(true)
            if (call.viewModel.companionDevices?.isAvailable != true) {
                showInAppScan(call)
                return@launch
            }
            if (!call.uiBridge.permissions.state.value.isGranted(OnboardingPermission.BLUETOOTH) &&
                !call.uiBridge.permissions.requestAndAwait(OnboardingPermission.BLUETOOTH)
            ) {
                call.viewModel.actions.setPairingInProgress(false)
                showInAppScan(call, requestPermission = false)
                return@launch
            }
            consumeCompanionAssociateResult(
                call,
                call.viewModel.companionDevices?.associate() ?: CompanionAssociateResult.Unavailable,
            )
        } finally {
            companionFlowActive = false
        }
    }
}

internal fun ConnectRadioSheetState.consumePendingCompanionPairing(call: ConnectSheetCall) {
    if (call.viewModel.connectionUi?.consumeCompanionPairingOnPicker() == true) beginCompanionPairing(call)
}

internal fun ConnectRadioSheetState.completeFreshCompanionPairing(call: ConnectSheetCall) {
    if (connecting || companionFlowActive) return
    call.viewModel.bleScan.stopScan()
    call.viewModel.actions.setPairingInProgress(true)
    companionFlowActive = true
    call.scope.launch {
        try {
            if (!call.uiBridge.permissions.state.value.isGranted(OnboardingPermission.BLUETOOTH) &&
                !call.uiBridge.permissions.requestAndAwait(OnboardingPermission.BLUETOOTH)
            ) {
                call.viewModel.actions.setPairingInProgress(false)
                showInAppScan(call, requestPermission = false)
                return@launch
            }
            consumeCompanionAssociateResult(
                call,
                completeFreshCompanionAssociate(
                    FreshCompanionAssociate(
                        isRadioLinked = call.viewModel.connectionState.value.isRadioLinked,
                        disconnect = { call.viewModel.actions.disconnectForPairing() },
                        isAvailable = call.viewModel.companionDevices?.isAvailable == true,
                        associate = {
                            call.viewModel.companionDevices?.associate() ?: CompanionAssociateResult.Unavailable
                        },
                        noteWantsConnection = { call.viewModel.actions.noteWantsConnection() },
                    ),
                ),
            )
        } finally {
            companionFlowActive = false
        }
    }
}

internal fun ConnectRadioSheetState.confirmLeftoverForget(call: ConnectSheetCall) {
    val accessories = pendingSetup.orEmpty()
    pendingSetup = null
    accessories.forEach { call.viewModel.companionDevices?.disassociate(it.handle) }
    refreshNeedsSetup(call)
    completeFreshCompanionPairing(call)
}

internal fun ConnectRadioSheetState.closeIfIdle(call: ConnectSheetCall) {
    if (!connecting) call.dismiss()
}

internal fun ConnectRadioSheetState.selectSaved(call: ConnectSheetCall, device: SavedRadioDevice) {
    beginConnect(call, dismissWhenStarted = true) { call.viewModel.actions.connectSavedDevice(device) }
}

internal fun ConnectRadioSheetState.dismissWifiEditorIfIdle() {
    if (!connecting) {
        showWiFi = false
        editingWifi = null
    }
}

internal fun ConnectRadioSheetState.forgetSavedDevice(call: ConnectSheetCall, device: SavedRadioDevice) {
    pendingForget = null
    call.scope.launch {
        call.viewModel.actions.deleteSavedDevice(device.radioId)
        reloadSaved(call)
    }
}
