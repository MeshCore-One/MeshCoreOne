package one.meshcore.app

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.DeviceDto
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.BleMac
import one.meshcore.connection.CompanionAssociateResult
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.ConnectionAlert
import one.meshcore.connection.ConnectionIntent
import one.meshcore.connection.ConnectionIntentStore
import one.meshcore.connection.ConnectionUiState
import one.meshcore.connection.DeviceSelectionFilter
import one.meshcore.connection.DisconnectReason
import one.meshcore.connection.PairingFailure
import one.meshcore.connection.PairingFailureKind
import one.meshcore.connection.PairingTarget
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.RadioEndpoint
import one.meshcore.connection.StatusPillState
import one.meshcore.connection.TransportType
import one.meshcore.connection.meshLinkFactory
import one.meshcore.connection.persistLastConnection
import one.meshcore.contact.notifyNodeStorageFull
import one.meshcore.di.SimulatorSessionSpec
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.notification.BatteryNotifier
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.session.ConnectionServiceBridge
import one.meshcore.testing.persistence.seedDevice
import one.meshcore.transport.BondLostException
import one.meshcore.transport.CharacteristicNotFoundException
import one.meshcore.transport.MeshLink
import one.meshcore.transport.MeshLinkConnectException
import one.meshcore.transport.NotificationsNotEnabledException
import one.meshcore.transport.WakefulScheduler
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class AppSessionCoordinatorTest {
    private var runtime: TestRustRuntime? = null
    private lateinit var prefs: InMemoryPreferencesStore

    private val publicKey = ByteArray(32) { 0x01 }
    private val radioId = Uuid.normalized("B0000000-0000-0000-0000-000000000002")
    private val simulatorTestId = Uuid.normalized("00000000-0000-0000-0000-000000000001")

    @BeforeTest
    fun setUp() {
        runtime = TestRustRuntime("app-session-coord-")
        prefs = InMemoryPreferencesStore()
    }

    @AfterTest
    fun tearDown() {
        runtime?.close()
        runtime = null
    }

    private fun seedDevices(vararg devices: DeviceDto) {
        runtime?.close()
        runtime = TestRustRuntime("app-session-coord-", initialDevices = devices.toList())
    }

    private fun currentRuntime(): TestRustRuntime = checkNotNull(runtime)

    @Test
    fun activateSkipsWhenUserExplicitlyDisconnected() = withScope { scope ->
        ConnectionIntentStore(prefs).persist(ConnectionIntent.UserDisconnected)
        prefs.persistLastConnection(radioId, "Radio", handle = BLE_HANDLE)
        seedDevices(deviceEntity(listOf(RadioEndpoint.Wifi(HOST, PORT))))
        val bleCalls = AtomicInteger()
        val wifiCalls = AtomicInteger()
        val vm = viewModel(scope, bleCalls, wifiCalls)

        assertEquals(AutoReconnectDecision.SKIP_USER_DISCONNECTED, vm.activate())
        assertEquals(0, bleCalls.get())
        assertEquals(0, wifiCalls.get())
    }

    @Test
    fun activateSkipsWhenPairingIsInProgress() = withScope { scope ->
        prefs.persistLastConnection(radioId, "Radio", handle = BLE_HANDLE)
        seedDevices(deviceEntity(listOf(RadioEndpoint.Ble(BLE_MAC))))
        val bleCalls = AtomicInteger()
        val wifiCalls = AtomicInteger()
        val vm = viewModel(scope, bleCalls, wifiCalls, pairingInProgress = true)

        assertEquals(AutoReconnectDecision.SKIP_PAIRING_IN_PROGRESS, vm.activate())
        assertEquals(0, bleCalls.get())
        assertEquals(0, wifiCalls.get())
    }

    @Test
    fun activateReconnectsTheSimulatorWithoutTouchingRadios() = withScope { scope ->
        val simulatorId = simulatorTestId
        prefs.persistLastConnection(simulatorId, "Sim", handle = simulatorId.value)
        val bleCalls = AtomicInteger()
        val wifiCalls = AtomicInteger()
        val vm = viewModel(scope, bleCalls, wifiCalls)

        assertEquals(AutoReconnectDecision.RECONNECT_SIMULATOR, vm.activate())
        assertEquals(0, bleCalls.get())
        assertEquals(0, wifiCalls.get())
    }

    @Test
    fun activateDoesNothingWithNoLastConnectedDevice() = withScope { scope ->
        val vm = viewModel(scope, AtomicInteger(), AtomicInteger())
        assertEquals(AutoReconnectDecision.NOTHING_TO_RECONNECT, vm.activate())
    }

    @Test
    fun activateReconnectsViaWiFiWhenTheLastDeviceHasAWiFiMethod() = withScope { scope ->
        prefs.persistLastConnection(radioId, "Radio", handle = "$HOST:$PORT")
        seedDevices(deviceEntity(listOf(RadioEndpoint.Wifi(HOST, PORT))))
        val bleCalls = AtomicInteger()
        val wifiCalls = AtomicInteger()
        val vm = viewModel(scope, bleCalls, wifiCalls)

        assertEquals(AutoReconnectDecision.RECONNECT_WIFI, vm.activate())
        assertEquals(1, wifiCalls.get())
        assertEquals(0, bleCalls.get())
    }

    @Test
    fun activateFallsBackToBleWhenOnlyABluetoothMethodAndHandleExist() = withScope { scope ->
        prefs.persistLastConnection(radioId, "Radio", handle = BLE_HANDLE)
        seedDevices(deviceEntity(listOf(RadioEndpoint.Ble(BLE_MAC))))
        val bleCalls = AtomicInteger()
        val wifiCalls = AtomicInteger()
        val vm = viewModel(scope, bleCalls, wifiCalls)

        assertEquals(AutoReconnectDecision.RECONNECT_BLE, vm.activate())
        assertEquals(1, bleCalls.get())
        assertEquals(0, wifiCalls.get())
    }

    @Test
    fun activateDoesNotBleConnectAWifiTransportHandle() = withScope { scope ->
        val wifiHandle = DeviceSelectionFilter.wifiTransportHandle(HOST, PORT)
        prefs.persistLastConnection(radioId, "Radio", handle = wifiHandle)
        seedDevices(
            deviceEntity(
                listOf(
                    RadioEndpoint.Wifi(HOST, PORT),
                    RadioEndpoint.CoreBluetooth(Uuid.normalized("C0000000-0000-0000-0000-000000000003")),
                ),
            ),
        )
        val bleCalls = AtomicInteger()
        val wifiCalls = AtomicInteger()
        val vm = viewModel(scope, bleCalls, wifiCalls)

        assertEquals(AutoReconnectDecision.RECONNECT_WIFI, vm.activate())
        assertEquals(1, wifiCalls.get())
        assertEquals(0, bleCalls.get())
    }

    @Test
    fun activateArmsWifiReconnectWhenInitialWifiOnlyConnectFailsAndRecovers() = withScope { scope ->
        prefs.persistLastConnection(radioId, "WifiRadio", handle = "$HOST:$PORT")
        seedDevices(deviceEntity(listOf(RadioEndpoint.Wifi(HOST, PORT))))
        val rt = currentRuntime()
        val wifiCalls = AtomicInteger()
        val wifiOnline = AtomicBoolean(false)
        val manager = AndroidRadioTransport(
            scope = scope,
            links = meshLinkFactory(
                ble = { TestMeshLink(publicKey = publicKey) },
                wifi = { _, _, _ ->
                    val call = wifiCalls.incrementAndGet()
                    if (call == 1 || !wifiOnline.get()) {
                        if (call == 1) wifiOnline.set(true)
                        throw MeshLinkConnectException("wifi not yet associated")
                    }
                    TestMeshLink(publicKey = publicKey)
                },
            ),
            nowEpochSeconds = { 1_000.0 },
            preferences = prefs,
            intentStore = ConnectionIntentStore(prefs),
            wakefulScheduler = object : WakefulScheduler {
                override suspend fun awaitDelay(duration: Duration) = Unit
            },
            rustHostProvider = rt.hostProvider,
            rustBridgeProvider = rt.bridgeProvider,
        )
        val vm = AppSessionCoordinator(
            radioTransport = manager,
            intentStore = ConnectionIntentStore(prefs),
            prefs = prefs,
            scope = scope,
            connectionUi = ConnectionUiState(scope),
            navigation = NavigationCoordinator(scope),
            deviceStore = rt.deviceStore,
            contactStore = rt.contactStore,
        )

        assertEquals(AutoReconnectDecision.RECONNECT_WIFI, vm.activate())
        assertEquals(RadioEndpoint.Wifi(HOST, PORT), manager.currentEndpoint)
        assertEquals(TransportType.WIFI, manager.currentTransportType)
        assertTrue(manager.shouldMaintainConnectionService)

        awaitCondition { manager.state.value == RadioConnectionState.Ready("$HOST:$PORT") }
        assertTrue(wifiCalls.get() >= 2, "Positive witness: initial connect failed and armed reconnect recovered")
        manager.disconnect()
    }

    @Test
    fun companionDeviceManagerQueriesRunOffCallerThreadOnIoDispatcher() = withScope { scope ->
        prefs.persistLastConnection(radioId, "Radio", handle = BLE_HANDLE)
        val cdmThreadName = "mc1-cdm-io-test"
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, cdmThreadName) }
        val cdmDispatcher = executor.asCoroutineDispatcher()
        val observedThreads = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val registry = object : CompanionDeviceRegistry {
            override val isAvailable = true
            override fun associations(): List<CompanionAssociation> {
                observedThreads += "associations" to Thread.currentThread().name
                return listOf(CompanionAssociation(BLE_HANDLE, "Radio"))
            }

            override suspend fun associate(): CompanionAssociateResult = CompanionAssociateResult.Unavailable

            override fun disassociate(handle: String) {
                observedThreads += "disassociate" to Thread.currentThread().name
            }

            override fun refreshAssociationSnapshot(): List<CompanionAssociation> {
                observedThreads += "refreshAssociationSnapshot" to Thread.currentThread().name
                return emptyList()
            }

            override fun syncObservedPresence(handles: Collection<String>) {
                observedThreads += "syncObservedPresence" to Thread.currentThread().name
            }
        }
        try {
            val rt = currentRuntime()
            val manager = AndroidRadioTransport(
                scope = scope,
                links = meshLinkFactory(ble = { TestMeshLink(publicKey = publicKey) }),
                nowEpochSeconds = { 1_000.0 },
                preferences = prefs,
                intentStore = ConnectionIntentStore(prefs),
                rustHostProvider = rt.hostProvider,
                rustBridgeProvider = rt.bridgeProvider,
            )
            val vm = AppSessionCoordinator(
                radioTransport = manager,
                intentStore = ConnectionIntentStore(prefs),
                prefs = prefs,
                scope = scope,
                connectionUi = ConnectionUiState(scope),
                navigation = NavigationCoordinator(scope),
                deviceStore = rt.deviceStore,
                contactStore = rt.contactStore,
                companionDevices = registry,
                ioDispatcher = cdmDispatcher,
            )

            vm.syncCompanionPresence()
            vm.connect(PairingTarget.Ble(BLE_MAC))
            vm.suggestedOnboardingPath(
                locationPermissionDetermined = true,
                notificationPermissionDetermined = true,
                bluetoothPermissionDetermined = true,
                regionAlreadySet = true,
            )

            val calledOps = observedThreads.map { it.first }.toSet()
            assertTrue(
                calledOps.containsAll(listOf("associations", "refreshAssociationSnapshot", "syncObservedPresence")),
                "Positive witness: all CDM IPCs fired: $calledOps",
            )
            assertTrue(
                observedThreads.all { it.second.startsWith(cdmThreadName) },
                "Every CDM IPC must execute on ioDispatcher ($cdmThreadName), got: $observedThreads",
            )
            manager.disconnect()
        } finally {
            cdmDispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun reconnectLastDevicePrefersWifiOverAWifiTransportHandle() = withScope { scope ->
        val wifiHandle = DeviceSelectionFilter.wifiTransportHandle(HOST, PORT)
        prefs.persistLastConnection(radioId, "Radio", handle = wifiHandle)
        seedDevices(deviceEntity(listOf(RadioEndpoint.Wifi(HOST, PORT))))
        val bleCalls = AtomicInteger()
        val wifiCalls = AtomicInteger()
        val vm = viewModel(scope, bleCalls, wifiCalls)

        assertTrue(vm.reconnectLastDevice())
        assertEquals(1, wifiCalls.get())
        assertEquals(0, bleCalls.get())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun statusPillDerivesFromTimedFlagsOnAVirtualClock() = runTest(UnconfinedTestDispatcher()) {
        val ui = ConnectionUiState(backgroundScope)
        val rt = currentRuntime()
        val manager = AndroidRadioTransport(
            scope = backgroundScope,
            links = meshLinkFactory(ble = { TestMeshLink(publicKey = publicKey) }),
            nowEpochSeconds = { 1_000.0 },
            rustHostProvider = rt.hostProvider,
            rustBridgeProvider = rt.bridgeProvider,
        )
        val vm = AppSessionCoordinator(
            radioTransport = manager,
            intentStore = ConnectionIntentStore(prefs),
            prefs = prefs,
            scope = backgroundScope,
            connectionUi = ui,
            navigation = NavigationCoordinator(backgroundScope),
            deviceStore = rt.deviceStore,
            contactStore = rt.contactStore,
        )
        assertEquals(StatusPillState.Hidden, vm.statusPill.value)

        ui.syncStarted()
        assertEquals(StatusPillState.Syncing, vm.statusPill.value)

        ui.syncEnded(succeeded = true, connectionState = RadioConnectionState.Disconnected.Idle)
        assertFalse(ui.showReadyToast.value)
        assertEquals(StatusPillState.Hidden, vm.statusPill.value)

        ui.showReadyToastBriefly()
        assertEquals(StatusPillState.Hidden, vm.statusPill.value)
        advanceTimeBy(2_100.milliseconds)
        runCurrent()
        assertFalse(ui.showReadyToast.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun theDisconnectedPillArmsWhileDisconnectedWithALastRadioAndNoUserDisconnect() =
        runTest(UnconfinedTestDispatcher()) {
            prefs.persistLastConnection(radioId, "Radio", handle = BLE_HANDLE)
            val ui = ConnectionUiState(backgroundScope)
            val vm = harness(backgroundScope, ui) { TestMeshLink(publicKey = publicKey) }.viewModel

            advanceTimeBy(PILL_DELAY_ELAPSED)
            runCurrent()

            assertTrue(ui.disconnectedPillVisible.value, "the pill must arm on the iOS condition")
            assertEquals(StatusPillState.Disconnected, vm.statusPill.value)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun theDisconnectedPillStaysHiddenAfterAnExplicitUserDisconnect() = runTest(UnconfinedTestDispatcher()) {
        prefs.persistLastConnection(radioId, "Radio", handle = BLE_HANDLE)
        ConnectionIntentStore(prefs).persist(ConnectionIntent.UserDisconnected)
        val ui = ConnectionUiState(backgroundScope)
        harness(backgroundScope, ui) { TestMeshLink(publicKey = publicKey) }

        advanceTimeBy(PILL_DELAY_ELAPSED)
        runCurrent()

        assertFalse(ui.disconnectedPillVisible.value, "an explicit disconnect suppresses the pill")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aFailedConnectRearmsTheDisconnectedPillOnceTheRungSettles() = runTest(UnconfinedTestDispatcher()) {
        prefs.persistLastConnection(radioId, "Radio", handle = BLE_HANDLE)
        val ui = ConnectionUiState(backgroundScope)
        val vm = harness(backgroundScope, ui) {
            TestMeshLink(publicKey = publicKey).apply {
                failConnectWith = MeshLinkConnectException("radio out of range")
            }
        }.viewModel

        assertFailsWith<MeshLinkConnectException> { vm.connect(PairingTarget.Ble(BLE_MAC)) }
        advanceTimeBy(PILL_DELAY_ELAPSED)
        runCurrent()

        assertTrue(ui.disconnectedPillVisible.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aFailedConnectToASavedRadioPresentsTheConnectionFailureAlert() = runTest(UnconfinedTestDispatcher()) {
        val ui = ConnectionUiState(backgroundScope)
        seedSavedBleRadio()
        val vm = harness(backgroundScope, ui) {
            TestMeshLink(publicKey = publicKey).apply {
                failConnectWith = MeshLinkConnectException("radio out of range")
            }
        }.viewModel

        assertFailsWith<MeshLinkConnectException> { vm.connect(PairingTarget.Ble(BLE_MAC)) }
        runCurrent()

        assertEquals(ConnectionAlert.Generic(null), vm.connectionAlert.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aFreshPairThatWillNotConnectOffersTheRetryRecovery() = runTest(UnconfinedTestDispatcher()) {
        val ui = ConnectionUiState(backgroundScope)
        val vm = harness(backgroundScope, ui) {
            TestMeshLink(publicKey = publicKey).apply {
                failConnectWith = MeshLinkConnectException("radio out of range")
            }
        }.viewModel

        assertFailsWith<MeshLinkConnectException> { vm.connect(PairingTarget.Ble(BLE_MAC)) }
        runCurrent()

        assertEquals(
            ConnectionAlert.Pairing(PairingTarget.Ble(BLE_MAC), PairingFailureKind.TRANSIENT),
            vm.connectionAlert.value,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anInvalidatedBondOnASavedRadioPresentsTheGuidedRepairAlert() = runTest(UnconfinedTestDispatcher()) {
        val ui = ConnectionUiState(backgroundScope)
        seedSavedBleRadio()
        val harness = harness(backgroundScope, ui) {
            TestMeshLink(publicKey = publicKey).apply {
                failConnectWith = BondLostException("bond invalidated")
            }
        }

        assertFailsWith<BondLostException> { harness.viewModel.connect(PairingTarget.Ble(BLE_MAC)) }
        runCurrent()

        assertEquals(RadioConnectionState.BondLost(BLE_MAC), harness.manager.state.value)
        assertEquals(
            ConnectionAlert.Pairing(PairingTarget.Ble(BLE_MAC), PairingFailureKind.AUTHENTICATION),
            harness.viewModel.connectionAlert.value,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aFreshPairRefusedByTheRadioNamesTheRejectedPin() = runTest(UnconfinedTestDispatcher()) {
        val ui = ConnectionUiState(backgroundScope)
        val harness = harness(backgroundScope, ui) {
            TestMeshLink(publicKey = publicKey).apply {
                failConnectWith = BondLostException("bond invalidated")
            }
        }

        assertFailsWith<BondLostException> { harness.viewModel.connect(PairingTarget.Ble(BLE_MAC)) }
        runCurrent()

        assertEquals(
            ConnectionAlert.Pairing(PairingTarget.Ble(BLE_MAC), PairingFailureKind.PIN_REJECTED),
            harness.viewModel.connectionAlert.value,
        )
    }

    private fun seedSavedBleRadio() {
        seedDevices(deviceEntity(listOf(RadioEndpoint.Ble(BLE_MAC))))
    }

    @Test
    fun aLiveConnectionClearsALatchedPairingFailure() = withScope { scope ->
        val ui = ConnectionUiState(scope)
        val harness = harness(scope, ui) { TestMeshLink(publicKey = publicKey) }
        ui.presentPairingFailure(
            PairingFailure.ConnectionFailed(PairingTarget.Ble(BLE_MAC), isAuthenticationFailure = true),
        )
        assertIs<ConnectionAlert.Pairing>(ui.connectionAlert.value)

        harness.manager.connectBle(BLE_MAC)
        awaitCondition { ui.connectionAlert.value == null }
    }

    @Test
    fun losingTheServicesResetsTheConnectionUiFlags() = withScope { scope ->
        val ui = ConnectionUiState(scope)
        val harness = harness(scope, ui) { TestMeshLink(publicKey = publicKey) }
        harness.manager.connectBle(BLE_MAC)
        val contactService = checkNotNull(harness.manager.services).contactService
        ui.syncStarted()
        contactService.notifyNodeStorageFull()
        awaitCondition { ui.isNodeStorageFull }
        assertTrue(contactService.isNodeStorageFull.value)
        assertTrue(ui.isNodeStorageFull)

        harness.viewModel.disconnect()
        awaitCondition { ui.syncActivityCount.value == 0 && !ui.isNodeStorageFull }

        assertEquals(0, ui.syncActivityCount.value)
        assertFalse(contactService.isNodeStorageFull.value)
        assertFalse(ui.isNodeStorageFull)
    }

    @Test
    fun theBatteryPollSeedsTheReadoutAndTheLowBatteryThreshold() = withScope { scope ->
        val notifier = RecordingBatteryNotifier()
        val reading = BatteryInfo(level = LOW_BATTERY_MILLIVOLTS)
        val harness = harness(
            scope = scope,
            ui = ConnectionUiState(scope),
            batteryNotifier = notifier,
        ) { TestMeshLink(publicKey = publicKey, batteryMillivolts = LOW_BATTERY_MILLIVOLTS) }

        harness.manager.connectBle(BLE_MAC)
        awaitCondition { harness.viewModel.battery.value != null }

        assertEquals(reading, harness.viewModel.battery.value)
        awaitCondition { notifier.evaluated.isNotEmpty() }
        val expectedPercent = one.meshcore.battery.BatteryDisplay.percent(
            reading,
            one.meshcore.battery.OCVPreset.LI_ION.ocvArray,
        )
        assertEquals(setOf<Int?>(expectedPercent), notifier.evaluated.toSet())
    }

    @Test
    fun disconnectClearsCachedBatteryReading() = withScope { scope ->
        val harness = harness(
            scope = scope,
            ui = ConnectionUiState(scope),
        ) { TestMeshLink(publicKey = publicKey, batteryMillivolts = LOW_BATTERY_MILLIVOLTS) }

        harness.manager.connectBle(BLE_MAC)
        awaitCondition { harness.viewModel.battery.value != null }
        assertEquals(BatteryInfo(level = LOW_BATTERY_MILLIVOLTS), harness.viewModel.battery.value)

        harness.viewModel.disconnect()
        awaitCondition { harness.viewModel.battery.value == null }
        assertNull(harness.viewModel.battery.value)
    }

    @Test
    fun reconnectRetainsSentLowBatteryAlertStatePerRadio() = withBatteryScope { scope ->
        prefs.persistLastConnection(radioId, "Radio", handle = BLE_HANDLE)
        val poster = one.meshcore.notification.RecordingPoster()
        val coordinator = one.meshcore.notification.NotificationCoordinator(
            poster = poster,
            activeConversation = one.meshcore.notification.ActiveConversationState(),
            scope = scope,
            now = { 1_000.0 },
        )
        val harness = harness(
            scope = scope,
            ui = ConnectionUiState(scope),
            batteryNotifier = coordinator,
        ) { TestMeshLink(publicKey = publicKey) }

        val firstEvents = MutableSharedFlow<BatteryInfo>(extraBufferCapacity = 4)
        harness.viewModel.startBatteryCollector(firstEvents)
        awaitCondition { firstEvents.subscriptionCount.value > 0 }
        firstEvents.tryEmit(BatteryInfo(level = LOW_BATTERY_MILLIVOLTS))
        awaitCondition { poster.lowBatteryPosts.size == 1 }

        harness.viewModel.batteryEventsCollector?.cancel()
        harness.viewModel.batteryReading.value = null
        assertNull(harness.viewModel.battery.value)

        val secondEvents = MutableSharedFlow<BatteryInfo>(extraBufferCapacity = 4)
        harness.viewModel.startBatteryCollector(secondEvents)
        awaitCondition { secondEvents.subscriptionCount.value > 0 }
        secondEvents.tryEmit(BatteryInfo(level = LOW_BATTERY_MILLIVOLTS))
        awaitCondition { harness.viewModel.battery.value?.level == LOW_BATTERY_MILLIVOLTS }
        assertEquals(1, poster.lowBatteryPosts.size)
    }

    @Test
    fun beginLinkSwitchDialsBluetoothWhenWifiIsLive() = withScope { scope ->
        prefs.persistLastConnection(radioId, "Radio", handle = "$HOST:$PORT")
        seedDevices(deviceEntity(listOf(RadioEndpoint.Wifi(HOST, PORT), RadioEndpoint.Ble(BLE_MAC))))
        val bleCalls = AtomicInteger()
        val wifiCalls = AtomicInteger()
        val vm = viewModel(scope, bleCalls, wifiCalls, liveTransport = TransportType.WIFI)

        withTimeout(AWAIT_TIMEOUT_MS) { vm.beginLinkSwitch(TransportType.BLUETOOTH) }

        assertEquals(1, bleCalls.get())
        assertEquals(0, wifiCalls.get())
    }

    @Test
    fun beginLinkSwitchSkipsBluetoothWhenTheRowHasNoHandle() = withScope { scope ->
        val coreBluetooth = RadioEndpoint.CoreBluetooth(Uuid.normalized("C0000000-0000-0000-0000-000000000003"))
        prefs.persistLastConnection(radioId, "Radio", handle = "$HOST:$PORT")
        seedDevices(deviceEntity(listOf(RadioEndpoint.Wifi(HOST, PORT), coreBluetooth)))
        val bleCalls = AtomicInteger()
        val wifiCalls = AtomicInteger()
        val vm = viewModel(scope, bleCalls, wifiCalls, liveTransport = TransportType.WIFI)

        withTimeout(AWAIT_TIMEOUT_MS) { vm.beginLinkSwitch(TransportType.BLUETOOTH) }

        assertEquals(0, bleCalls.get())
        assertEquals(0, wifiCalls.get())
    }

    private class Harness(val manager: AndroidRadioTransport, val viewModel: AppSessionCoordinator)

    private fun harness(
        scope: CoroutineScope,
        ui: ConnectionUiState,
        batteryNotifier: BatteryNotifier? = null,
        link: (String) -> MeshLink,
    ): Harness {
        val rt = currentRuntime()
        val manager = AndroidRadioTransport(
            scope = scope,
            links = meshLinkFactory(ble = link),
            nowEpochSeconds = { 1_000.0 },
            preferences = prefs,
            intentStore = ConnectionIntentStore(prefs),
            rustHostProvider = rt.hostProvider,
            rustBridgeProvider = rt.bridgeProvider,
        )
        return Harness(
            manager,
            AppSessionCoordinator(
                radioTransport = manager,
                intentStore = ConnectionIntentStore(prefs),
                prefs = prefs,
                scope = scope,
                connectionUi = ui,
                navigation = NavigationCoordinator(scope),
                batteryNotifier = batteryNotifier,
                deviceStore = rt.deviceStore,
                contactStore = rt.contactStore,
            ),
        )
    }

    private class RecordingBatteryNotifier : BatteryNotifier {
        val evaluated = mutableListOf<Int?>()

        override suspend fun evaluateBatteryThreshold(
            radioID: Uuid,
            deviceName: String,
            percentage: Int?,
            isBatteryPresent: Boolean,
        ) {
            evaluated += percentage
        }
    }

    private suspend fun awaitCondition(condition: suspend () -> Boolean) {
        withTimeout(AWAIT_TIMEOUT_MS) {
            while (!condition()) delay(AWAIT_POLL_MS)
        }
    }

    private fun viewModel(
        scope: CoroutineScope,
        bleCalls: AtomicInteger,
        wifiCalls: AtomicInteger,
        pairingInProgress: Boolean = false,
        liveTransport: TransportType? = null,
    ): AppSessionCoordinator {
        val rt = currentRuntime()
        val manager = AndroidRadioTransport(
            scope = scope,
            links = meshLinkFactory(
                ble = {
                    bleCalls.incrementAndGet()
                    TestMeshLink(publicKey = publicKey)
                },
                wifi = { _, _, _ ->
                    wifiCalls.incrementAndGet()
                    TestMeshLink(publicKey = publicKey)
                },
                isSimulatorHandle = { it == simulatorTestId.value },
                isSimulatorDeviceId = { it == simulatorTestId },
                createSimulatorSession = { now ->
                    SimulatorSessionSpec(
                        handle = simulatorTestId.value,
                        deviceName = "MeshCore One Sim",
                        device = deviceEntity(emptyList()).copy(
                            radioID = simulatorTestId,
                            lastConnected = now,
                        ),
                        link = TestMeshLink(),
                    )
                },
            ),
            nowEpochSeconds = { 1_000.0 },
            preferences = prefs,
            intentStore = ConnectionIntentStore(prefs),
            rustHostProvider = rt.hostProvider,
            rustBridgeProvider = rt.bridgeProvider,
        )
        if (pairingInProgress) manager.setPairingInProgress(true)
        if (liveTransport != null) manager.currentTransportType = liveTransport
        return AppSessionCoordinator(
            radioTransport = manager,
            intentStore = ConnectionIntentStore(prefs),
            prefs = prefs,
            scope = scope,
            connectionUi = ConnectionUiState(scope),
            navigation = NavigationCoordinator(scope),
            deviceStore = rt.deviceStore,
            contactStore = rt.contactStore,
        )
    }

    private fun withBatteryScope(handler: CoroutineExceptionHandler? = null, block: suspend (CoroutineScope) -> Unit) =
        runBlocking {
            val base = SupervisorJob() + Dispatchers.Unconfined
            val scope = CoroutineScope(if (handler == null) base else base + handler)
            try {
                block(scope)
            } finally {
                withTimeout(AWAIT_TIMEOUT_MS) { scope.coroutineContext.job.cancelAndJoin() }
            }
        }

    private fun withScope(block: suspend (CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            block(scope)
        } finally {
            withTimeout(AWAIT_TIMEOUT_MS) { scope.coroutineContext.job.cancelAndJoin() }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun autoReconnectToSingletonHostServicesHidesDisconnectedPillAndStaysReadyAfterToastExpiry() = runTest {
        val transportScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val ui = ConnectionUiState(backgroundScope)
        val rt = currentRuntime()
        val manager = AndroidRadioTransport(
            scope = transportScope,
            links = meshLinkFactory(ble = { TestMeshLink(publicKey = publicKey) }),
            nowEpochSeconds = { 1_000.0 },
            preferences = prefs,
            intentStore = ConnectionIntentStore(prefs),
            connectionUi = ui,
            rustHostProvider = rt.hostProvider,
            rustBridgeProvider = rt.bridgeProvider,
        )
        val vm = AppSessionCoordinator(
            radioTransport = manager,
            intentStore = ConnectionIntentStore(prefs),
            prefs = prefs,
            scope = backgroundScope,
            connectionUi = ui,
            navigation = NavigationCoordinator(backgroundScope),
            deviceStore = rt.deviceStore,
            contactStore = rt.contactStore,
        )
        runCurrent()
        try {
            withContext(Dispatchers.Default) { manager.connectBle(BLE_MAC) }
            runCurrent()
            assertIs<RadioConnectionState.Ready>(vm.connectionState.value)
            val firstServices = checkNotNull(manager.services)

            withContext(Dispatchers.Default) { manager.disconnect(DisconnectReason.RESYNC_FAILED) }
            runCurrent()
            advanceTimeBy(PILL_DELAY_ELAPSED)
            runCurrent()
            assertTrue(ui.disconnectedPillVisible.value, "Positive witness: disconnected pill must be visible")
            assertEquals(StatusPillState.WaitingToReconnect, vm.statusPill.value)

            withContext(Dispatchers.Default) { manager.connectBle(BLE_MAC) }
            runCurrent()
            assertIs<RadioConnectionState.Ready>(vm.connectionState.value)
            assertSame(firstServices, manager.services, "Singleton RustHostServices must be reused")
            assertFalse(ui.disconnectedPillVisible.value, "Disconnected pill must clear on auto-reconnect")

            advanceTimeBy(2_500.milliseconds)
            runCurrent()
            assertFalse(ui.showReadyToast.value)
            assertEquals(StatusPillState.Hidden, vm.statusPill.value)
            assertIs<RadioConnectionState.Ready>(vm.connectionState.value)

            withContext(Dispatchers.Default) { manager.disconnect() }
        } finally {
            transportScope.cancel()
        }
    }

    @Test
    fun freshPairingFailureRoutesConnectAndCharacteristicErrorsToTransient() {
        val target = PairingTarget.Ble(BleMac.parse("AA:BB:CC:DD:EE:FF"))
        assertEquals(
            PairingFailure.ConnectionFailed(target, isAuthenticationFailure = false),
            freshPairingFailure(target, MeshLinkConnectException("connect failed")),
        )
        assertEquals(
            PairingFailure.ConnectionFailed(target, isAuthenticationFailure = false),
            freshPairingFailure(target, CharacteristicNotFoundException()),
        )
        assertEquals(
            PairingFailure.ConnectionFailed(target, isAuthenticationFailure = false),
            freshPairingFailure(target, NotificationsNotEnabledException()),
        )
    }

    @Test
    fun isSavedRadioMatchesMixedCaseBleHandles() = withScope { scope ->
        seedDevices(deviceEntity(listOf(RadioEndpoint.Ble(BleMac.parse("AA:BB:CC:DD:EE:FF")))))
        val rt = currentRuntime()
        val manager = AndroidRadioTransport(
            scope = scope,
            links = meshLinkFactory(
                ble = {
                    TestMeshLink(publicKey = publicKey).apply {
                        failConnectWith = MeshLinkConnectException("fail")
                    }
                },
            ),
            nowEpochSeconds = { 1_000.0 },
            preferences = prefs,
            intentStore = ConnectionIntentStore(prefs),
            rustHostProvider = rt.hostProvider,
            rustBridgeProvider = rt.bridgeProvider,
        )
        val ui = ConnectionUiState(scope)
        val coordinator = AppSessionCoordinator(
            radioTransport = manager,
            intentStore = ConnectionIntentStore(prefs),
            prefs = prefs,
            scope = scope,
            connectionUi = ui,
            navigation = NavigationCoordinator(scope),
            deviceStore = rt.deviceStore,
            contactStore = rt.contactStore,
        )

        runCatching { coordinator.connect(PairingTarget.Ble(BleMac.parse("aa:bb:cc:dd:ee:ff"))) }
        assertIs<ConnectionAlert.Generic>(ui.connectionAlert.value)

        val unknownTarget = PairingTarget.Ble(BleMac.parse("11:22:33:44:55:66"))
        runCatching { coordinator.connect(unknownTarget) }
        assertEquals(
            ConnectionAlert.Pairing(unknownTarget, PairingFailureKind.TRANSIENT),
            ui.connectionAlert.value,
        )
    }

    @Test
    fun activateStartsConnectionServiceBeforeDialingAndSkipsBackgroundOrSimulator() = withScope { scope ->
        prefs.persistLastConnection(radioId, "Radio", handle = BLE_HANDLE)
        seedDevices(deviceEntity(listOf(RadioEndpoint.Ble(BLE_MAC))))
        val rt = currentRuntime()
        val order = Collections.synchronizedList(mutableListOf<String>())
        val manager = AndroidRadioTransport(
            scope = scope,
            links = meshLinkFactory(
                ble = {
                    order += "dial"
                    TestMeshLink(publicKey = publicKey)
                },
            ),
            nowEpochSeconds = { 1_000.0 },
            preferences = prefs,
            intentStore = ConnectionIntentStore(prefs),
            rustHostProvider = rt.hostProvider,
            rustBridgeProvider = rt.bridgeProvider,
        )
        val coordinator = AppSessionCoordinator(
            radioTransport = manager,
            intentStore = ConnectionIntentStore(prefs),
            prefs = prefs,
            scope = scope,
            connectionUi = ConnectionUiState(scope),
            navigation = NavigationCoordinator(scope),
            deviceStore = rt.deviceStore,
            contactStore = rt.contactStore,
            serviceBridge = object : ConnectionServiceBridge {
                override fun startConnectionService() {
                    order += "startService"
                }

                override fun stopConnectionService() {
                    order += "stopService"
                }
            },
        )

        assertEquals(AutoReconnectDecision.RECONNECT_BLE, coordinator.activate())
        assertEquals(listOf("startService", "dial"), order.take(2))
        manager.disconnect(DisconnectReason.RESYNC_FAILED)

        order.clear()
        coordinator.setAppActive(false)
        assertEquals(AutoReconnectDecision.RECONNECT_BLE, coordinator.activate())
        assertFalse("startService" in order)
        assertTrue("dial" in order)
        manager.disconnect(DisconnectReason.RESYNC_FAILED)
    }

    private fun deviceEntity(endpoints: List<RadioEndpoint>) = seedDevice(radioId, publicKey, endpoints)

    private companion object {
        const val HOST = "10.0.0.5"
        const val PORT = 4403
        const val BLE_HANDLE = "AA:BB:CC:DD:EE:01"
        val BLE_MAC: BleMac = BleMac.parse(BLE_HANDLE)
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val AWAIT_POLL_MS = 10L

        const val LOW_BATTERY_MILLIVOLTS = 3_300

        val PILL_DELAY_ELAPSED = 1_100.milliseconds
    }
}
