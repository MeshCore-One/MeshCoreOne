package one.meshcore.ui

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import one.meshcore.connection.BleMac
import one.meshcore.connection.CompanionAssociateResult
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.ConnectionActions
import one.meshcore.connection.PairingTarget
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.RadioEndpoint
import one.meshcore.connection.SavedRadioDevice
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.SendAdvertShortcutOutcome
import one.meshcore.onboarding.OnboardingStateStore
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.ui.ActivityUiHost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ConnectRadioSheetDismissTest {
    @Test
    fun changeDeviceWhileReadyDoesNotDismiss() {
        assertFalse(shouldDismissConnectSheetAfterReady(startedConnect = false, sawNonReady = false))
    }

    @Test
    fun aConnectThisSheetStartedDismissesAfterLeavingReady() {
        assertTrue(shouldDismissConnectSheetAfterReady(startedConnect = true, sawNonReady = true))
    }

    @Test
    fun aConnectThatNeverLeftReadyDoesNotDismiss() {
        assertFalse(shouldDismissConnectSheetAfterReady(startedConnect = true, sawNonReady = false))
    }

    @Test
    fun anAcceptedConnectDismissesBeforeTheWorkRuns() {
        val state = ConnectRadioSheetState(initialSawNonReady = true)
        var dismissed = false
        var ran = false
        var submitted: (suspend () -> Unit)? = null
        state.beginConnect(
            call = handoffCall(
                launchConnection = { submitted = it },
                dismiss = { dismissed = true },
            ),
            dismissWhenStarted = true,
        ) {
            ran = true
        }
        assertTrue(dismissed)
        assertTrue(state.startedConnect)
        assertFalse(state.connecting)
        assertFalse(ran)
        assertNotNull(submitted)
    }

    @Test
    fun aSecondAcceptedConnectDoesNotSubmitAgain() {
        val state = ConnectRadioSheetState(initialSawNonReady = true)
        var submits = 0
        val call = handoffCall(
            launchConnection = { submits += 1 },
            dismiss = {},
        )
        state.beginConnect(call, dismissWhenStarted = true) {}
        state.beginConnect(call, dismissWhenStarted = true) {}
        assertEquals(1, submits)
    }

    @Test
    fun aConnectStillInFlightDoesNotDismissOnReady() {
        assertFalse(
            shouldDismissConnectSheetAfterReady(
                startedConnect = true,
                sawNonReady = true,
                connectInFlight = true,
            ),
        )
    }

    @Test
    fun aDisconnectedSheetAutoStartsBleScan() {
        assertTrue(shouldAutoStartConnectSheetBleScan(RadioConnectionState.Disconnected.Idle))
    }

    @Test
    fun aLiveOrConnectingSheetDoesNotAutoStartBleScan() {
        assertFalse(shouldAutoStartConnectSheetBleScan(RadioConnectionState.Connecting(handle = "AA:BB:CC:DD:EE:FF")))
        assertFalse(shouldAutoStartConnectSheetBleScan(RadioConnectionState.Syncing(handle = "AA:BB:CC:DD:EE:FF")))
        assertFalse(shouldAutoStartConnectSheetBleScan(RadioConnectionState.Ready(handle = "AA:BB:CC:DD:EE:FF")))
    }

    @Test
    fun aSuccessfulConnectDismissesTheSheet() {
        assertTrue(
            shouldDismissConnectSheetAfterAttempt(success = true, dismissOnFailure = false),
        )
    }

    @Test
    fun aFailedConnectStaysOpenUnlessToldToDismiss() {
        assertFalse(
            shouldDismissConnectSheetAfterAttempt(success = false, dismissOnFailure = false),
        )
        assertTrue(
            shouldDismissConnectSheetAfterAttempt(success = false, dismissOnFailure = true),
        )
    }

    @Test
    fun emptySavedListShowsNoPairedChromeUntilScan() {
        assertTrue(shouldShowConnectRadioEmptyState(savedCount = 0, showScanSection = false))
        assertFalse(shouldShowConnectRadioEmptyState(savedCount = 0, showScanSection = true))
        assertFalse(shouldShowConnectRadioEmptyState(savedCount = 1, showScanSection = false))
        assertFalse(
            shouldShowConnectRadioEmptyState(
                savedCount = 0,
                showScanSection = false,
                needsSetupCount = 1,
            ),
        )
        assertFalse(
            shouldShowConnectRadioEmptyState(
                savedCount = 0,
                showScanSection = false,
                connecting = true,
            ),
        )
    }

    @Test
    fun companionAssociationStopsScanAndHandsOffConnectImmediately() = runTest {
        val startedConnects = mutableListOf<String>()
        val launchedWork = mutableListOf<suspend () -> Unit>()
        var dismissed = false
        val coordinator = NavigationCoordinator(scope = backgroundScope)
        val scanController = RecordingScanController()
        val vm = AppRootViewModel(
            savedStateHandle = SavedStateHandle(),
            coordinator = coordinator,
            onboarding = OnboardingStateStore(InMemoryPreferencesStore()),
            preferences = InMemoryPreferencesStore(),
            bleScan = scanController,
            actions = object : ConnectionActions {
                override suspend fun connect(target: PairingTarget) {
                    startedConnects += (target as PairingTarget.Ble).mac.formatted
                }

                override suspend fun connectViaWiFi(host: String, port: Int) = Unit

                override suspend fun connectSimulator() = Unit

                override suspend fun disconnect() = Unit

                override suspend fun sendAdvert(flood: Boolean) = SendAdvertShortcutOutcome.Sent

                override fun dismissAlert() = Unit
            },
            initialOnboardingComplete = true,
        )
        val state = ConnectRadioSheetState(initialSawNonReady = false)
        val call = ConnectSheetCall(
            scope = this,
            host = { vm },
            uiBridge = object : ActivityUiHost {
                override val permissions: PermissionController = FakePermissions()
            },
            transportErrorText = { null },
            settingsErrorText = { "unused" },
            dismiss = { dismissed = true },
            connectionState = { RadioConnectionState.Disconnected.Idle },
            launchConnection = { work -> launchedWork += work },
            stopScan = { scanController.stopCalls++ },
        )
        state.consumeCompanionAssociateResult(
            call = call,
            result = CompanionAssociateResult.Associated(CompanionAssociation("AA:BB:CC:DD:EE:FF", "Ada")),
        )
        assertFalse(state.connecting)
        assertTrue(state.startedConnect)
        assertTrue(dismissed)
        assertEquals(1, launchedWork.size)
        launchedWork.single().invoke()
        assertEquals(listOf("AA:BB:CC:DD:EE:FF"), startedConnects)
    }

    @Test
    fun deniedBluetoothPermissionStopsCompanionProgressAndOpensScanWithoutRePrompting() = runTest {
        val progressEvents = mutableListOf<Boolean>()
        val permissionRequests = mutableListOf<OnboardingPermission>()
        val scanController = RecordingScanController()
        val coordinator = NavigationCoordinator(scope = backgroundScope)
        val vm = AppRootViewModel(
            savedStateHandle = SavedStateHandle(),
            coordinator = coordinator,
            onboarding = OnboardingStateStore(InMemoryPreferencesStore()),
            preferences = InMemoryPreferencesStore(),
            bleScan = scanController,
            actions = object : ConnectionActions {
                override suspend fun connect(target: PairingTarget) = Unit

                override suspend fun connectViaWiFi(host: String, port: Int) = Unit

                override suspend fun connectSimulator() = Unit

                override suspend fun disconnect() = Unit

                override suspend fun sendAdvert(flood: Boolean) = SendAdvertShortcutOutcome.Sent

                override fun dismissAlert() = Unit

                override fun setPairingInProgress(inProgress: Boolean) {
                    progressEvents += inProgress
                }
            },
            initialOnboardingComplete = true,
            companionDevices = object : CompanionDeviceRegistry {
                override val isAvailable: Boolean = true

                override fun associations(): List<CompanionAssociation> = emptyList()

                override suspend fun associate(): CompanionAssociateResult = CompanionAssociateResult.Unavailable

                override fun disassociate(handle: String) = Unit
            },
        )
        val permissions = FakePermissions(
            granted = emptySet(),
            onRequest = { permissionRequests += it },
            onRequestAndAwait = {
                permissionRequests += it
                false
            },
        )
        val state = ConnectRadioSheetState(initialSawNonReady = false)
        val call = ConnectSheetCall(
            scope = this,
            host = { vm },
            uiBridge = object : ActivityUiHost {
                override val permissions: PermissionController = permissions
            },
            transportErrorText = { null },
            settingsErrorText = { "unused" },
            dismiss = {},
            connectionState = { RadioConnectionState.Disconnected.Idle },
        )
        state.beginCompanionPairing(call)
        testScheduler.advanceUntilIdle()
        assertFalse(state.companionFlowActive)
        assertTrue(state.showScanSection)
        assertEquals(listOf(true, false), progressEvents)
        assertEquals(listOf(OnboardingPermission.BLUETOOTH), permissionRequests)
        assertEquals(1, scanController.startCalls)
    }

    @Test
    fun onBluetoothPermissionGrantedIgnoresAutoScanWhileCompanionFlowActive() {
        val scanController = RecordingScanController()
        val coordinator = NavigationCoordinator(scope = CoroutineScope(SupervisorJob()))
        val vm = AppRootViewModel(
            savedStateHandle = SavedStateHandle(),
            coordinator = coordinator,
            onboarding = OnboardingStateStore(InMemoryPreferencesStore()),
            preferences = InMemoryPreferencesStore(),
            bleScan = scanController,
            actions = object : ConnectionActions {
                override suspend fun connect(target: PairingTarget) = Unit

                override suspend fun connectViaWiFi(host: String, port: Int) = Unit

                override suspend fun connectSimulator() = Unit

                override suspend fun disconnect() = Unit

                override suspend fun sendAdvert(flood: Boolean) = SendAdvertShortcutOutcome.Sent

                override fun dismissAlert() = Unit
            },
            initialOnboardingComplete = true,
        )
        val state = ConnectRadioSheetState(initialSawNonReady = false).apply { companionFlowActive = true }
        val call = ConnectSheetCall(
            scope = CoroutineScope(SupervisorJob()),
            host = { vm },
            uiBridge = object : ActivityUiHost {
                override val permissions: PermissionController = FakePermissions()
            },
            transportErrorText = { null },
            settingsErrorText = { "unused" },
            dismiss = {},
            connectionState = { RadioConnectionState.Disconnected.Idle },
        )
        state.onBluetoothPermissionGranted(call, granted = true)
        assertEquals(0, scanController.startCalls)
    }

    @Test
    fun wifiSavedDeviceExposesEditDraft() {
        val wifi = SavedRadioDevice(
            radioId = Uuid.normalized("AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE"),
            name = "Kitchen",
            wifi = RadioEndpoint.Wifi("192.168.1.20", 5000, null),
            bleMac = null,
            lastConnected = 0.0,
        )
        assertEquals("192.168.1.20" to 5000, savedWifiEditDraft(wifi))
    }

    @Test
    fun bleSavedDeviceHasNoWifiEditDraft() {
        val ble = SavedRadioDevice(
            radioId = Uuid.normalized("AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE"),
            name = "Pocket",
            wifi = null,
            bleMac = BleMac.parse("AA:BB:CC:DD:EE:FF"),
            lastConnected = 0.0,
        )
        assertNull(savedWifiEditDraft(ble))
    }

    @Test
    fun wifiSavedDeviceIsNeverUnreachableWithoutRssi() {
        assertFalse(savedBleDeviceIsUnreachable(connectsViaWiFi = true, rssi = null))
    }

    @Test
    fun bleSavedDeviceWithoutRssiIsUnreachable() {
        assertTrue(savedBleDeviceIsUnreachable(connectsViaWiFi = false, rssi = null))
    }

    @Test
    fun bleSavedDeviceWithRssiIsReachable() {
        assertFalse(savedBleDeviceIsUnreachable(connectsViaWiFi = false, rssi = -70))
    }

    @Test
    fun anUnreachableBleRowCannotBeSelected() {
        assertFalse(savedBleRowIsEnabled(connecting = false, isConnectable = true, unreachable = true))
        assertTrue(savedBleRowIsEnabled(connecting = false, isConnectable = true, unreachable = false))
        assertFalse(savedBleRowIsEnabled(connecting = true, isConnectable = true, unreachable = false))
    }

    @Test
    fun connectingPreservesTheWifiEditorAndError() {
        val state = wifiEditorState(connecting = true)
        val editor = state.editingWifi

        state.dismissWifiEditorIfIdle()

        assertTrue(state.showWiFi)
        assertSame(editor, state.editingWifi)
        assertEquals("Connection attempt failed", state.error)
    }

    @Test
    fun idleDismissalClearsTheWifiEditorAndRetainsError() {
        val state = wifiEditorState(connecting = false)

        state.dismissWifiEditorIfIdle()

        assertFalse(state.showWiFi)
        assertNull(state.editingWifi)
        assertEquals("Connection attempt failed", state.error)
    }

    @Test
    fun unreachableSavedRowSpeaksOutOfRangeInsideTheDeviceLabel() {
        val speech = savedDeviceSpeech(speechInput(unreachable = true, tierWord = null))
        assertEquals("Out of range", speech.status)
        assertEquals("Kitchen, Out of range", speech.label)
    }

    @Test
    fun aLiveSavedRowSpeaksTheTransportAndSignal() {
        val speech = savedDeviceSpeech(speechInput(unreachable = false, tierWord = "Good"))
        assertEquals("Bluetooth, Good", speech.status)
        assertEquals("Kitchen, Bluetooth, Good", speech.label)
    }

    @Test
    fun aSavedRowWithoutASignalWordSpeaksTheTransport() {
        val speech = savedDeviceSpeech(speechInput(unreachable = false, tierWord = null))
        assertEquals("Bluetooth", speech.status)
        assertEquals("Kitchen, Bluetooth", speech.label)
    }

    @Test
    fun aScannedRowSpeaksTheSignalWord() {
        assertEquals(
            "Hilltop, Good",
            scannedDeviceSpokenLabel("Hilltop", "Good", "Out of range", "%s, %s"),
        )
    }

    @Test
    fun aScannedRowWithoutAReadingSpeaksOutOfRange() {
        assertEquals(
            "Hilltop, Out of range",
            scannedDeviceSpokenLabel("Hilltop", null, "Out of range", "%s, %s"),
        )
    }

    @Test
    fun anUnmappedConnectFaultShowsFallbackNotEnglish() {
        val error = IllegalStateException("radio down")
        assertEquals(
            "connect fail",
            connectFailureMessage(error, transportErrorText = { null }, fallback = { "connect fail" }),
        )
        assertEquals(
            "wifi mapped",
            connectFailureMessage(error, transportErrorText = { "wifi mapped" }, fallback = { "connect fail" }),
        )
    }
}

private fun handoffCall(launchConnection: (suspend () -> Unit) -> Unit, dismiss: () -> Unit) = ConnectSheetCall(
    scope = CoroutineScope(SupervisorJob()),
    host = { error("the handoff does not read the shell") },
    uiBridge = object : ActivityUiHost {
        override val permissions: PermissionController = object : PermissionController {
            override val state: StateFlow<PermissionUiState> = MutableStateFlow(PermissionUiState())
            override fun request(permission: OnboardingPermission) = Unit
            override fun refresh() = Unit
        }
    },
    transportErrorText = { null },
    settingsErrorText = { "unused" },
    dismiss = dismiss,
    connectionState = { RadioConnectionState.Disconnected.Idle },
    launchConnection = launchConnection,
    stopScan = {},
)

private class RecordingScanController : one.meshcore.connection.BleScanController {
    override val availability = MutableStateFlow(one.meshcore.connection.BleAvailability.READY)
    override val devices = MutableStateFlow<List<one.meshcore.connection.ScannedDevice>>(emptyList())
    var startCalls = 0
    var stopCalls = 0

    override fun startScan() {
        startCalls++
    }

    override fun stopScan() {
        stopCalls++
    }
}

private class FakePermissions(
    granted: Set<OnboardingPermission> = setOf(OnboardingPermission.BLUETOOTH),
    private val onRequest: (OnboardingPermission) -> Unit = {},
    private val onRequestAndAwait: suspend (OnboardingPermission) -> Boolean = { true },
) : PermissionController {
    override val state: StateFlow<PermissionUiState> = MutableStateFlow(
        PermissionUiState(granted = granted),
    )

    override fun request(permission: OnboardingPermission) {
        onRequest(permission)
    }

    override suspend fun requestAndAwait(permission: OnboardingPermission): Boolean = onRequestAndAwait(permission)

    override fun refresh() = Unit
}

private fun speechInput(unreachable: Boolean, tierWord: String?) = SavedDeviceSpeechInput(
    unreachable = unreachable,
    deviceName = "Kitchen",
    methodLabel = "Bluetooth",
    outOfRange = "Out of range",
    labelTemplate = "%s, %s",
    tierWord = tierWord,
)

private fun wifiEditorState(connecting: Boolean) = ConnectRadioSheetState(initialSawNonReady = true).apply {
    showWiFi = true
    this.connecting = connecting
    error = "Connection attempt failed"
    editingWifi = SavedRadioDevice(
        radioId = Uuid.normalized("AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE"),
        name = "Kitchen",
        wifi = RadioEndpoint.Wifi("192.168.1.20", 5000, null),
        bleMac = null,
        lastConnected = 0.0,
    )
}
