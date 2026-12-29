package one.meshcore.onboarding

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import one.meshcore.connection.CompanionAssociateResult
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.FreshCompanionAssociate
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.SavedRadioDevice
import one.meshcore.connection.completeFreshCompanionAssociate
import one.meshcore.connection.leftoverCompanionAssociationsForPairing
import one.meshcore.connection.prepareCompanionChooser
import one.meshcore.connection.shouldFallBackToInAppBleScan
import one.meshcore.model.Uuid
import one.meshcore.ui.prepareScannedDeviceConnect

internal fun demoModeEnabledState(enabled: StateFlow<Boolean>?): StateFlow<Boolean> = enabled ?: MutableStateFlow(false)

@Immutable
internal data class OnboardingCompanionPairing(
    val associations: List<CompanionAssociation>,
    val savedDevices: List<SavedRadioDevice>,
    val connectionState: RadioConnectionState,
    val lastConnectedId: Uuid?,
    val isRadioLinked: Boolean,
    val companionAvailable: Boolean,
    val bluetoothGranted: Boolean,
    val disconnect: suspend () -> Unit,
    val noteWantsConnection: suspend () -> Unit,
    val setPendingSetup: (List<CompanionAssociation>) -> Unit,
    val setPairingInProgress: (Boolean) -> Unit,
    val requestBluetoothAndAwait: suspend () -> Boolean,
    val showInAppScan: (requestPermission: Boolean) -> Unit,
    val associate: suspend () -> CompanionAssociateResult,
    val onConnect: (String) -> Unit,
    val onCancelled: () -> Unit,
)

internal class OnboardingPairAttempt {
    var pairingJob: Job? = null
    var job: Job? = null
    var token: Int = 0
    var pairingLatched: Boolean = false
}

internal fun isOnboardingConnectionBusy(connectionState: RadioConnectionState): Boolean =
    connectionState.isRadioLinked && !connectionState.isReady

internal fun launchPairConnect(
    scope: CoroutineScope,
    connect: suspend () -> Boolean,
    onSuccess: suspend () -> Unit,
    setConnecting: (Boolean) -> Unit,
    attempt: Int,
    currentAttempt: () -> Int,
): Job {
    setConnecting(true)
    return scope.launch {
        val ok = try {
            connect()
        } catch (cancelled: CancellationException) {
            // A newer attempt or an explicit cancel owns the busy flag. A superseded connect does not.
            if (currentAttempt() == attempt) setConnecting(false)
            throw cancelled
        }
        if (currentAttempt() != attempt) return@launch
        if (ok) {
            onSuccess()
        } else {
            setConnecting(false)
        }
    }
}

@Suppress("LongParameterList")
internal fun cancelOnboardingPairAttempt(
    attempt: OnboardingPairAttempt,
    pairing: Boolean = false,
    connecting: Boolean,
    externalConnecting: Boolean = false,
    cancelAssociate: () -> Unit,
    disconnectAdmitted: suspend () -> Unit,
    clearPairing: () -> Unit,
    setPairing: (Boolean) -> Unit = {},
    setConnecting: (Boolean) -> Unit,
    scope: CoroutineScope,
) {
    val pairingJob = attempt.pairingJob
    val job = attempt.job
    val pairingLatched = attempt.pairingLatched
    val hasActiveWork = pairingJob != null || pairingLatched || pairing
    val shouldDisconnect = job != null || connecting || externalConnecting
    if (!hasActiveWork && !shouldDisconnect) return
    attempt.pairingJob = null
    attempt.job = null
    attempt.token += 1
    val token = attempt.token
    cancelAssociate()
    pairingJob?.cancel()
    job?.cancel()
    scope.launch {
        try {
            if (shouldDisconnect) disconnectAdmitted()
            pairingJob?.join()
            job?.join()
        } finally {
            if (attempt.token == token) {
                if (pairingLatched) {
                    attempt.pairingLatched = false
                    clearPairing()
                }
                setPairing(false)
                setConnecting(false)
            }
        }
    }
}

internal fun consumeOnboardingCompanionResult(pairing: OnboardingCompanionPairing, result: CompanionAssociateResult) {
    when (result) {
        is CompanionAssociateResult.Associated -> pairing.onConnect(result.association.handle)
        CompanionAssociateResult.Cancelled -> pairing.onCancelled()
        else -> if (shouldFallBackToInAppBleScan(result)) pairing.showInAppScan(true)
    }
}

internal fun startOnboardingCompanionPairing(
    attempt: OnboardingPairAttempt,
    busy: Boolean,
    stopScan: () -> Unit,
    setPairing: (Boolean) -> Unit,
    scope: CoroutineScope,
    session: suspend () -> OnboardingCompanionPairing,
) {
    if (busy || attempt.pairingJob?.isActive == true) return
    stopScan()
    setPairing(true)
    lateinit var launched: Job
    launched = scope.launch(start = CoroutineStart.LAZY) {
        try {
            continueOnboardingCompanionPairing(session())
        } finally {
            if (attempt.pairingJob === launched) {
                attempt.pairingJob = null
                setPairing(false)
            }
        }
    }
    attempt.pairingJob = launched
    launched.start()
}

private suspend fun continueOnboardingCompanionPairing(pairing: OnboardingCompanionPairing) {
    val leftovers = leftoverCompanionAssociationsForPairing(
        associations = pairing.associations,
        savedDevices = pairing.savedDevices,
        connectionState = pairing.connectionState,
        lastConnectedRadioId = pairing.lastConnectedId,
    )
    if (!prepareCompanionChooser(
            isRadioLinked = pairing.isRadioLinked,
            hasLeftovers = leftovers.isNotEmpty(),
            disconnect = pairing.disconnect,
            noteWantsConnection = pairing.noteWantsConnection,
        )
    ) {
        pairing.setPendingSetup(leftovers)
        return
    }
    pairing.setPairingInProgress(true)
    if (!pairing.companionAvailable) {
        pairing.showInAppScan(true)
        return
    }
    if (!pairing.bluetoothGranted && !pairing.requestBluetoothAndAwait()) {
        pairing.setPairingInProgress(false)
        pairing.showInAppScan(false)
        return
    }
    consumeOnboardingCompanionResult(pairing, pairing.associate())
}

@Suppress("LongParameterList")
internal fun completeFreshOnboardingPairing(
    attempt: OnboardingPairAttempt,
    busy: Boolean,
    setPairingInProgress: (Boolean) -> Unit,
    setPairing: (Boolean) -> Unit,
    stopScan: () -> Unit,
    beforeAssociate: suspend () -> Unit = {},
    scope: CoroutineScope,
    session: suspend () -> OnboardingCompanionPairing,
) {
    if (busy || attempt.pairingJob?.isActive == true) return
    setPairingInProgress(true)
    setPairing(true)
    stopScan()
    lateinit var launched: Job
    launched = scope.launch(start = CoroutineStart.LAZY) {
        try {
            beforeAssociate()
            val pairing = session()
            if (!pairing.bluetoothGranted && !pairing.requestBluetoothAndAwait()) {
                pairing.setPairingInProgress(false)
                pairing.showInAppScan(false)
                return@launch
            }
            consumeOnboardingCompanionResult(
                pairing,
                completeFreshCompanionAssociate(
                    FreshCompanionAssociate(
                        isRadioLinked = pairing.isRadioLinked,
                        disconnect = pairing.disconnect,
                        isAvailable = pairing.companionAvailable,
                        associate = pairing.associate,
                        noteWantsConnection = pairing.noteWantsConnection,
                    ),
                ),
            )
        } finally {
            if (attempt.pairingJob === launched) {
                attempt.pairingJob = null
                setPairing(false)
            }
        }
    }
    attempt.pairingJob = launched
    launched.start()
}

internal fun forgetLeftoverCompanionAccessories(
    accessories: List<CompanionAssociation>,
    disassociate: (String) -> Unit,
) {
    accessories.forEach { disassociate(it.handle) }
}

internal fun startScannedDeviceConnect(connecting: Boolean, stopScan: () -> Unit, connect: () -> Unit) {
    if (prepareScannedDeviceConnect(connecting, stopScan)) connect()
}

internal fun openOnboardingConnectPicker(
    show: Boolean,
    consumePicker: () -> Unit,
    consumeCompanion: () -> Unit,
    begin: () -> Unit,
) {
    if (!show) return
    consumePicker()
    consumeCompanion()
    begin()
}
