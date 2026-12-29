package one.meshcore.onboarding

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.connection.BleMac
import one.meshcore.connection.CompanionAssociateResult
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.ConnectionActions
import one.meshcore.connection.PairingTarget
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.StatusPillState
import one.meshcore.connection.clearStaleCompanionPairings
import one.meshcore.core.resources.R
import one.meshcore.ui.ActivityUiHost
import one.meshcore.ui.AppHaptics
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.OnboardingPermission
import one.meshcore.ui.PoliteLiveRegion
import one.meshcore.ui.SystemPairingSetupDialog
import one.meshcore.ui.busyProgressTitleResource
import one.meshcore.ui.rememberAppHaptics
import kotlin.coroutines.ContinuationInterceptor

private const val PAIR_SESSION_CLOSEABLE_KEY = "one.meshcore.onboarding.PairStepSession"

private class PairStepSession(
    val scope: CoroutineScope,
    private val companionDevices: () -> CompanionDeviceRegistry?,
    private val actions: () -> ConnectionActions,
) : AutoCloseable {
    val attempt = OnboardingPairAttempt()
    val scanning = MutableStateFlow(false)
    val autoRequestScanPermission = MutableStateFlow(true)
    val pairing = MutableStateFlow(false)
    val connecting = MutableStateFlow(false)
    val didInitiatePairing = MutableStateFlow(false)
    val pendingSetup = MutableStateFlow<List<CompanionAssociation>?>(null)

    var uiBridge: ActivityUiHost? = null
    var haptics: AppHaptics? = null

    fun cancelTransientPairing() {
        companionDevices()?.cancelAssociate()
        attempt.pairingJob?.cancel()
        attempt.job?.cancel()
        attempt.pairingJob = null
        attempt.job = null
        attempt.pairingLatched = false
        pairing.value = false
        connecting.value = false
        actions().setPairingInProgress(false)
    }

    override fun close() {
        cancelTransientPairing()
        scope.cancel()
        uiBridge = null
        haptics = null
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PairStep(viewModel: OnboardingViewModel) {
    val composeScope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    val uiBridge = LocalActivityUiHost.current
    val context = LocalContext.current
    val currentViewModel by rememberUpdatedState(viewModel)
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val statusPill by viewModel.statusPill.collectAsStateWithLifecycle()

    val pairSession = remember(viewModel) {
        viewModel.getCloseable<PairStepSession>(PAIR_SESSION_CLOSEABLE_KEY)
            ?: PairStepSession(
                scope = CoroutineScope(
                    SupervisorJob(viewModel.viewModelScope.coroutineContext[Job]) +
                        (composeScope.coroutineContext[ContinuationInterceptor] ?: Dispatchers.Main.immediate),
                ),
                companionDevices = { viewModel.companionDevices },
                actions = { viewModel.actions },
            ).also { viewModel.addCloseable(PAIR_SESSION_CLOSEABLE_KEY, it) }
    }
    val scope = pairSession.scope
    DisposableEffect(pairSession, uiBridge, haptics) {
        pairSession.uiBridge = uiBridge
        pairSession.haptics = haptics
        onDispose {
            if (pairSession.uiBridge === uiBridge) pairSession.uiBridge = null
            if (pairSession.haptics === haptics) pairSession.haptics = null
        }
    }

    val scanning by pairSession.scanning.collectAsStateWithLifecycle()
    val autoRequestScanPermission by pairSession.autoRequestScanPermission.collectAsStateWithLifecycle()
    val pairDialogName by viewModel.pairDialogName.collectAsStateWithLifecycle()
    val dialog = viewModel.currentPairDialog(pairDialogName)
    val pairing by pairSession.pairing.collectAsStateWithLifecycle()
    val connecting by pairSession.connecting.collectAsStateWithLifecycle()
    val externalConnecting = isOnboardingConnectionBusy(connectionState)
    val connectActive = connecting || externalConnecting
    val busy = pairing || connectActive
    val didInitiatePairing by pairSession.didInitiatePairing.collectAsStateWithLifecycle()
    LaunchedEffect(externalConnecting) {
        if (externalConnecting) pairSession.didInitiatePairing.value = true
    }
    LaunchedEffect(connectionState) {
        if (connectionState.isReady) pairSession.scanning.value = false
    }
    val pendingSetup by pairSession.pendingSetup.collectAsStateWithLifecycle()
    var troubleshootingAssociations by remember { mutableStateOf<List<CompanionAssociation>>(emptyList()) }
    val pairAttempt = pairSession.attempt
    val companionDevices = viewModel.companionDevices
    LaunchedEffect(dialog, companionDevices) {
        troubleshootingAssociations = if (dialog == PairDialog.TROUBLESHOOTING) {
            withContext(Dispatchers.IO) { companionDevices?.associations().orEmpty() }
        } else {
            emptyList()
        }
    }
    val actions = viewModel.actions
    DisposableEffect(companionDevices, actions, context) {
        onDispose {
            if (context.findActivity()?.isChangingConfigurations != true) {
                pairSession.cancelTransientPairing()
            }
        }
    }

    val demoModeStore = viewModel.demoModeStore
    val demoModeFlow = remember(demoModeStore) { demoModeEnabledState(demoModeStore?.isEnabled) }
    val demoEnabled by demoModeFlow.collectAsStateWithLifecycle()

    val exploreWithoutRadio = { scope.launch { currentViewModel.onboarding.complete() } }

    val notePairing: (Boolean) -> Unit = { inProgress ->
        pairAttempt.pairingLatched = inProgress
        currentViewModel.actions.setPairingInProgress(inProgress)
    }

    val beginConnect: (suspend () -> Unit, suspend () -> Unit) -> Unit = { block, onSuccess ->
        pairSession.didInitiatePairing.value = true
        val token = pairAttempt.token + 1
        pairAttempt.token = token
        pairAttempt.job?.cancel()
        pairAttempt.job = launchPairConnect(
            scope = scope,
            connect = { runConnect(haptics = { pairSession.haptics }, connect = block) },
            onSuccess = onSuccess,
            setConnecting = { pairSession.connecting.value = it },
            attempt = token,
            currentAttempt = { pairAttempt.token },
        )
    }

    val cancelPairAttempt = {
        cancelOnboardingPairAttempt(
            attempt = pairAttempt,
            pairing = pairSession.pairing.value,
            connecting = pairSession.connecting.value,
            externalConnecting = externalConnecting,
            cancelAssociate = { currentViewModel.companionDevices?.cancelAssociate() },
            disconnectAdmitted = { currentViewModel.actions.disconnect() },
            clearPairing = { currentViewModel.actions.setPairingInProgress(false) },
            setPairing = { pairSession.pairing.value = it },
            setConnecting = { pairSession.connecting.value = it },
            scope = scope,
        )
    }

    val currentPairing: suspend () -> OnboardingCompanionPairing = {
        val associations = withContext(Dispatchers.IO) {
            currentViewModel.companionDevices?.associations().orEmpty()
        }
        OnboardingCompanionPairing(
            associations = associations,
            savedDevices = currentViewModel.actions.listSavedDevices(),
            connectionState = currentViewModel.connectionState.value,
            lastConnectedId = currentViewModel.actions.lastConnectedRadioId(),
            isRadioLinked = currentViewModel.connectionState.value.isRadioLinked,
            companionAvailable = currentViewModel.companionDevices?.isAvailable == true,
            bluetoothGranted = pairSession.uiBridge?.permissions?.state?.value
                ?.isGranted(OnboardingPermission.BLUETOOTH) == true,
            disconnect = { currentViewModel.actions.disconnectForPairing() },
            noteWantsConnection = { currentViewModel.actions.noteWantsConnection() },
            setPendingSetup = { pairSession.pendingSetup.value = it },
            setPairingInProgress = notePairing,
            requestBluetoothAndAwait = {
                pairSession.uiBridge?.permissions?.requestAndAwait(OnboardingPermission.BLUETOOTH) == true
            },
            showInAppScan = { requestPermission ->
                pairSession.autoRequestScanPermission.value = requestPermission
                pairSession.scanning.value = true
            },
            associate = { currentViewModel.companionDevices?.associate() ?: CompanionAssociateResult.Unavailable },
            onConnect = { handle ->
                beginConnect({
                    currentViewModel.actions.connect(PairingTarget.Ble(BleMac.parse(handle)))
                }) { currentViewModel.onboarding.advance(OnboardingStep.PAIR) }
            },
            onCancelled = { notePairing(false) },
        )
    }

    val beginCompanionPairing: () -> Unit = {
        pairSession.didInitiatePairing.value = true
        startOnboardingCompanionPairing(
            attempt = pairAttempt,
            busy = busy,
            stopScan = { currentViewModel.bleScan.stopScan() },
            setPairing = { pairSession.pairing.value = it },
            scope = scope,
            session = currentPairing,
        )
    }

    val showConnectPicker by viewModel.shouldShowConnectPicker.collectAsStateWithLifecycle()
    LaunchedEffect(showConnectPicker) {
        openOnboardingConnectPicker(
            show = showConnectPicker,
            consumePicker = { currentViewModel.consumeConnectPicker() },
            consumeCompanion = { currentViewModel.consumeCompanionPairingOnPicker() },
            begin = beginCompanionPairing,
        )
    }

    val completeFreshCompanionPairing: (suspend () -> Unit) -> Unit = { beforeAssociate ->
        pairSession.didInitiatePairing.value = true
        completeFreshOnboardingPairing(
            attempt = pairAttempt,
            busy = busy,
            setPairingInProgress = notePairing,
            setPairing = { pairSession.pairing.value = it },
            stopScan = { currentViewModel.bleScan.stopScan() },
            beforeAssociate = beforeAssociate,
            scope = scope,
            session = currentPairing,
        )
    }

    val confirmLeftoverForget: () -> Unit = {
        val accessories = pendingSetup.orEmpty()
        pairSession.pendingSetup.value = null
        completeFreshCompanionPairing {
            withContext(Dispatchers.IO) {
                forgetLeftoverCompanionAccessories(accessories) { handle ->
                    currentViewModel.companionDevices?.disassociate(handle)
                }
            }
        }
    }

    if (shouldShowAlreadyPaired(connectionState, didInitiatePairing, connecting)) {
        AlreadyPairedContent(
            showAlreadyPairedMessage = !didInitiatePairing,
            onContinue = {
                scope.launch { currentViewModel.onboarding.advance(OnboardingStep.PAIR) }
            },
            onBack = { currentViewModel.onboarding.back() },
        )
        return
    }

    OnboardingScaffold(
        onBack = { currentViewModel.onboarding.back() },
        primary = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(MEDIUM_SPACING),
            ) {
                PairStepPrimaryButton(
                    demoEnabled = demoEnabled,
                    connecting = busy,
                    status = pairPrimaryBusyStatus(pairing, connectionState, statusPill),
                    onScan = { beginCompanionPairing() },
                    onSimulatorConnect = {
                        beginConnect({
                            currentViewModel.actions.connectSimulator()
                        }) { currentViewModel.onboarding.advance(OnboardingStep.PAIR) }
                    },
                )
                if (busy) {
                    if (shouldShowPairCancelButton(connectionState)) {
                        TextButton(onClick = cancelPairAttempt, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.localizable_common_cancel))
                        }
                    }
                } else {
                    OutlinedButton(
                        onClick = { viewModel.setPairDialog(PairDialog.WIFI) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.onboarding_device_scan_connect_via_wifi))
                    }
                }
                TextButton(
                    onClick = { viewModel.setPairDialog(PairDialog.TROUBLESHOOTING) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.onboarding_device_scan_device_not_appearing))
                }
                OutlinedButton(
                    onClick = { viewModel.setPairDialog(PairDialog.NO_DEVICE) },
                    modifier = Modifier.fillMaxWidth().testTag("onboarding_no_device_yet"),
                ) {
                    Text(stringResource(R.string.onboarding_device_scan_no_device_yet))
                }
            }
        },
    ) {
        PulsingAntenna()
        Box(
            modifier = Modifier
                .testTag("onboarding_pair_title")
                .pointerInput(viewModel.demoModeStore) {
                    detectTapGestures {
                        if (viewModel.demoModeStore?.registerUnlockTap() == true) {
                            haptics.success()
                            viewModel.setPairDialog(PairDialog.DEMO_UNLOCKED)
                        }
                    }
                },
        ) {
            StepTitle(stringResource(R.string.onboarding_device_scan_title))
        }
        StepSubtitle(stringResource(R.string.onboarding_device_scan_subtitle))
    }

    if (scanning) {
        McModalBottomSheet(
            onDismiss = {
                if (connectActive) cancelPairAttempt() else notePairing(false)
                pairSession.scanning.value = false
            },
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(PAIR_SCANNER_SHEET_HEIGHT)
                    .padding(bottom = 16.dp),
            ) {
                Text(
                    text = stringResource(R.string.onboarding_device_scanner_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
                Column(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                ) {
                    BleDevicePicker(
                        viewModel = viewModel,
                        connecting = connectActive,
                        autoRequestPermission = autoRequestScanPermission,
                        onSelect = { id ->
                            startScannedDeviceConnect(
                                connecting = connectActive,
                                stopScan = { currentViewModel.bleScan.stopScan() },
                                connect = {
                                    beginConnect({
                                        currentViewModel.actions.connect(PairingTarget.Ble(BleMac.parse(id)))
                                    }) {
                                        currentViewModel.onboarding.advance(OnboardingStep.PAIR)
                                    }
                                },
                            )
                        },
                    )
                }
            }
        }
    }

    PairStepDialogs(
        dialog = dialog,
        connecting = connectActive,
        openBluetoothSettings = uiBridge::openBluetoothSettings,
        onExplore = {
            viewModel.setPairDialog(null)
            cancelPairAttempt()
            exploreWithoutRadio()
        },
        onDismiss = {
            if (dialog == PairDialog.WIFI && connectActive) cancelPairAttempt()
            viewModel.setPairDialog(null)
        },
        onConnectWiFi = { host, port ->
            beginConnect({ currentViewModel.actions.connectViaWiFi(host, port) }) {
                viewModel.setPairDialog(null)
                currentViewModel.onboarding.advance(OnboardingStep.PAIR)
            }
        },
        companionAssociations = troubleshootingAssociations,
        onClearStalePairings = {
            scope.launch {
                withContext(Dispatchers.IO) {
                    val associations = currentViewModel.companionDevices?.associations().orEmpty()
                    clearStaleCompanionPairings(associations) { handle ->
                        currentViewModel.companionDevices?.disassociate(handle)
                    }
                }
                currentViewModel.setPairDialog(null)
            }
        },
    )
    pendingSetup?.let { accessories ->
        SystemPairingSetupDialog(
            accessories = accessories,
            onForget = { confirmLeftoverForget() },
            onCancel = {
                pairSession.pendingSetup.value = null
                notePairing(false)
            },
        )
    }
}

@Composable
private fun PairStepPrimaryButton(
    demoEnabled: Boolean,
    connecting: Boolean,
    status: StatusPillState,
    onScan: () -> Unit,
    onSimulatorConnect: () -> Unit,
) {
    Button(
        onClick = {
            if (demoEnabled) {
                onSimulatorConnect()
            } else {
                onScan()
            }
        },
        enabled = !connecting,
        modifier = Modifier.fillMaxWidth(),
    ) {
        val idleLabel = if (demoEnabled) {
            stringResource(R.string.onboarding_device_scan_continue_demo)
        } else {
            stringResource(R.string.onboarding_device_scan_add_device)
        }
        val label = if (connecting) stringResource(status.busyProgressTitleResource()) else idleLabel
        val connectingTitle = stringResource(R.string.localizable_common_status_connecting)
        if (connecting && label != connectingTitle) PoliteLiveRegion(label)
        PairPrimaryButtonLabel(connecting = connecting, label = label)
    }
}

@Composable
internal fun PairPrimaryButtonLabel(connecting: Boolean, label: String) {
    if (connecting) {
        FilledButtonProgress()
    }
    Text(
        text = label,
        maxLines = if (connecting) BUSY_LABEL_LINE_LIMIT else Int.MAX_VALUE,
        overflow = if (connecting) TextOverflow.Ellipsis else TextOverflow.Clip,
        textAlign = TextAlign.Center,
    )
}

private const val BUSY_LABEL_LINE_LIMIT = 2
private const val PAIR_SCANNER_SHEET_HEIGHT = 0.85f

internal fun shouldShowAlreadyPaired(
    connectionState: RadioConnectionState,
    didInitiatePairing: Boolean,
    connecting: Boolean,
): Boolean = connectionState.isReady && !(didInitiatePairing && connecting)

internal fun shouldShowPairCancelButton(connectionState: RadioConnectionState): Boolean = !connectionState.isReady

internal fun pairPrimaryBusyStatus(
    pairing: Boolean,
    connectionState: RadioConnectionState,
    status: StatusPillState,
): StatusPillState = when {
    connectionState.isReady -> StatusPillState.Ready
    pairing || status is StatusPillState.WaitingToReconnect -> StatusPillState.Connecting
    else -> status
}

internal suspend inline fun runConnect(haptics: () -> AppHaptics?, connect: suspend () -> Unit): Boolean = try {
    connect()
    haptics()?.success()
    true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    haptics()?.failure()
    false
}
