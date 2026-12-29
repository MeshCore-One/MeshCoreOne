package one.meshcore.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import one.meshcore.connection.ActiveLinkSwitch
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.BleMac
import one.meshcore.connection.ConnectionIntentStore
import one.meshcore.connection.ConnectionLinkWifiDial
import one.meshcore.connection.ConnectionUiState
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.RadioEndpoint
import one.meshcore.connection.TransportType
import one.meshcore.connection.WifiSettingsSupport
import one.meshcore.connection.lastConnectedRadioId
import one.meshcore.connection.meshLinkFactory
import one.meshcore.connection.persistLastConnection
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.settings.RadioWifiLinkFacts
import one.meshcore.testing.persistence.seedDevice
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AppStateLinkSwitchTest {
    @Test
    fun leavingTheScreenDoesNotCancelTheAppOwnedDial() = withRadio { vm, manager, link, _ ->
        val gate = CompletableDeferred<Unit>()
        link.connectGate = gate
        val screen = launch { vm.beginLinkSwitch(TransportType.BLUETOOTH) }
        awaitCondition { link.connectCount == 1 }
        screen.cancelAndJoin()
        gate.complete(Unit)
        awaitCondition { manager.state.value is RadioConnectionState.Ready }
        awaitCondition { vm.activeLinkSwitch.value == null }
        assertEquals(RADIO, manager.radioId)
        assertEquals(1, link.connectCount)
    }

    @Test
    fun recoveryOnTheOriginalLinkClearsTheHeldRecord() = withRadio { vm, manager, _, _ ->
        vm.mutableActiveLinkSwitch.value = heldRecord().copy(previousTransport = TransportType.BLUETOOTH)
        manager.connectBle(HANDLE_MAC, forceReconnect = true)
        awaitCondition { vm.activeLinkSwitch.value == null }
        assertEquals(RADIO, manager.radioId)
    }

    @Test
    fun explicitDisconnectRetiresAPendingSwitch() = withRadio { vm, manager, link, _ ->
        val gate = CompletableDeferred<Unit>()
        link.connectGate = gate
        val screen = launch { vm.beginLinkSwitch(TransportType.BLUETOOTH) }
        awaitCondition { link.connectCount == 1 }
        vm.disconnect()
        gate.complete(Unit)
        screen.join()
        assertNull(vm.activeLinkSwitch.value)
        assertEquals(RadioConnectionState.Disconnected.Idle, manager.state.value)
    }

    @Test
    fun anotherRadioClearsEvenAnInProgressRecord() = withRadio { vm, manager, _, _ ->
        vm.mutableActiveLinkSwitch.value = heldRecord().copy(
            radioId = PERIPHERAL,
            target = TransportType.BLUETOOTH,
        )
        manager.connectBle(HANDLE_MAC, forceReconnect = true)
        awaitCondition { vm.activeLinkSwitch.value == null }
        assertEquals(RADIO, manager.radioId)
    }

    @Test
    fun anotherStartCannotPassASuspendedDialFactsRead() = withRadio { vm, manager, link, prefs ->
        val linkGate = CompletableDeferred<Unit>()
        link.connectGate = linkGate
        prefs.holdNextDeviceRead.set(true)
        val first = launch { vm.beginLinkSwitch(TransportType.BLUETOOTH) }
        withTimeout(WAIT_MS) { prefs.entered.await() }
        val second = launch { vm.beginLinkSwitch(TransportType.BLUETOOTH) }
        try {
            awaitCondition { second.isCompleted || link.connectCount > 0 }
            assertTrue(second.isCompleted)
            assertEquals(0, link.connectCount)
        } finally {
            prefs.release.complete(Unit)
            linkGate.complete(Unit)
            withTimeout(WAIT_MS) { first.join() }
            second.join()
        }
        assertEquals(1, link.connectCount)
        assertEquals(RADIO, manager.radioId)
    }

    @Test
    fun disconnectDuringDialFactsReadCannotRestoreTheHeldAttempt() = withRadio { vm, manager, link, prefs ->
        vm.mutableActiveLinkSwitch.value = heldRecord()
        prefs.holdNextDeviceRead.set(true)
        val screen = launch { vm.beginLinkSwitch(TransportType.BLUETOOTH) }
        withTimeout(WAIT_MS) { prefs.entered.await() }
        vm.disconnect()
        prefs.release.complete(Unit)
        screen.join()
        assertEquals(0, link.connectCount)
        assertNull(vm.activeLinkSwitch.value)
        assertEquals(RadioConnectionState.Disconnected.Idle, manager.state.value)
    }

    @Test
    fun freshWifiNeedsCurrentAssociationAndAUsableEndpoint() {
        val probe = AtomicReference<RadioWifiLinkFacts?>(null)
        val dials = mutableListOf<Pair<String, Int>>()
        withRadio(probe, { host, port -> dials += host to port }) { vm, manager, _, _ ->
            manager.connectBle(HANDLE_MAC)
            val denied = listOf(
                null,
                RadioWifiLinkFacts(WifiSettingsSupport.UNAVAILABLE, false, null, RADIO),
                RadioWifiLinkFacts(WifiSettingsSupport.SUPPORTED, false, "192.0.2.8", RADIO),
                RadioWifiLinkFacts(WifiSettingsSupport.SUPPORTED, true, null, RADIO),
            )
            for (facts in denied) {
                probe.set(facts)
                vm.beginLinkSwitch(TransportType.WIFI)
                assertTrue(dials.isEmpty())
                assertNull(vm.activeLinkSwitch.value)
            }
        }
    }

    @Test
    fun wifiAdmissionUsesRoomSavedHostAndPortBeforeReportedIp() {
        val probe = AtomicReference<RadioWifiLinkFacts?>(null)
        val dials = mutableListOf<Pair<String, Int>>()
        withRadio(probe, { host, port -> dials += host to port }) { vm, manager, _, _ ->
            manager.connectBle(HANDLE_MAC)
            val radioId = manager.preferences!!.lastConnectedRadioId()!!
            manager.rustDeviceStore.updateWifiEndpoint(radioId, "saved.example", 4321, null)
            probe.set(
                RadioWifiLinkFacts(
                    WifiSettingsSupport.SUPPORTED,
                    true,
                    "192.0.2.8",
                    RADIO,
                ),
            )
            vm.beginLinkSwitch(TransportType.WIFI)
            assertEquals(listOf("saved.example" to 4321), dials)
            assertEquals(RADIO, manager.radioId)
            assertEquals(TransportType.WIFI, manager.currentTransportType)
        }
    }

    @Test
    fun changedOwnerDuringSavedFactsReadCannotDial() {
        val probe = AtomicReference<RadioWifiLinkFacts?>(null)
        val dials = mutableListOf<Pair<String, Int>>()
        withRadio(probe, { host, port -> dials += host to port }) { vm, manager, _, prefs ->
            manager.connectBle(HANDLE_MAC)
            probe.set(
                RadioWifiLinkFacts(
                    WifiSettingsSupport.SUPPORTED,
                    true,
                    "192.0.2.8",
                    RADIO,
                ),
            )
            val originalGeneration = manager.sessionGeneration
            prefs.holdReadJob.set { vm.linkSwitchJob }
            prefs.holdNextDeviceRead.set(true)
            val attempt = launch { vm.beginLinkSwitch(TransportType.WIFI) }
            withTimeout(WAIT_MS) { prefs.entered.await() }
            assertSame(vm.linkSwitchJob, prefs.blockedJob.get())
            manager.connectBle(REPLACEMENT_MAC, forceReconnect = true)
            assertTrue(manager.sessionGeneration > originalGeneration)
            prefs.release.complete(Unit)
            attempt.join()
            assertTrue(dials.isEmpty())
            assertNull(vm.activeLinkSwitch.value)
        }
    }

    @Test
    fun heldWifiRetryKeepsItsCapturedEndpointWithoutAProbe() {
        val dials = mutableListOf<Pair<String, Int>>()
        withRadio(onWifiDial = { host, port -> dials += host to port }) { vm, manager, _, _ ->
            manager.currentTransportType = null
            vm.mutableActiveLinkSwitch.value = heldRecord().copy(
                previousTransport = TransportType.BLUETOOTH,
                wifi = ConnectionLinkWifiDial("held.example", 4321),
            )
            vm.beginLinkSwitch(TransportType.WIFI)
            assertEquals(listOf("held.example" to 4321), dials)
            assertEquals(RADIO, manager.radioId)
        }
    }

    @Test
    fun retireConnectionLinkSwitchWaitsSoImmediateReswitchIsNotDropped() {
        val gate = CompletableDeferred<Unit>()
        withRadio { vm, manager, link, _ ->
            link.connectGate = gate
            val first = launch { vm.beginLinkSwitch(TransportType.BLUETOOTH) }
            awaitCondition { link.connectCount == 1 }

            link.connectGate = null
            vm.connectViaWiFi(WIFI_HOST, WIFI_PORT)
            assertNull(vm.linkSwitchJob)
            assertFalse(vm.linkSwitchMutex.isLocked)
            withTimeout(WAIT_MS) { first.join() }

            vm.beginLinkSwitch(TransportType.BLUETOOTH)
            assertEquals(EXPECTED_RESWITCH_CONNECTS, link.connectCount)
            assertTrue(manager.state.value is RadioConnectionState.Ready)
            assertEquals(TransportType.BLUETOOTH, manager.currentTransportType)
        }
    }

    private fun withRadio(
        probe: AtomicReference<RadioWifiLinkFacts?> = AtomicReference(null),
        onWifiDial: (String, Int) -> Unit = { _, _ -> },
        block: suspend CoroutineScope.(
            AppSessionCoordinator,
            AndroidRadioTransport,
            TestMeshLink,
            ReadGatePreferences,
        ) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val runtime = TestRustRuntime(
            prefix = "mesh-switch-owner-",
            initialDevices = listOf(
                seedDevice(
                    radioID = RADIO,
                    publicKey = ByteArray(KEY_LENGTH) { 1 },
                    endpoints = listOf(RadioEndpoint.Ble(HANDLE_MAC)),
                ),
            ),
        )
        val prefs = ReadGatePreferences()
        try {
            runBlocking {
                prefs.persistLastConnection(RADIO, "Radio", "10.0.0.5:4403")
                val link = TestMeshLink(publicKey = ByteArray(KEY_LENGTH) { 1 })
                val manager = AndroidRadioTransport(
                    scope = scope,
                    links = meshLinkFactory(
                        ble = { link },
                        wifi = { host, port, _ ->
                            onWifiDial(host, port)
                            link
                        },
                    ),
                    nowEpochSeconds = { 1_000.0 },
                    preferences = prefs,
                    rustHostProvider = runtime.hostProvider,
                    rustBridgeProvider = runtime.bridgeProvider,
                )
                manager.currentTransportType = TransportType.WIFI
                val gatedDeviceStore = RustDeviceStore(
                    RustRuntimeHostProvider {
                        prefs.awaitDeviceReadGate()
                        runtime.hostProvider.awaitHost()
                    },
                )
                val vm = AppSessionCoordinator(
                    radioTransport = manager,
                    intentStore = ConnectionIntentStore(prefs),
                    prefs = prefs,
                    scope = scope,
                    connectionUi = ConnectionUiState(scope),
                    navigation = NavigationCoordinator(scope),
                    radioWifiLinkFactsProvider = { probe.get() },
                    deviceStore = gatedDeviceStore,
                    contactStore = runtime.contactStore,
                )
                withTimeout(WAIT_MS) { prefs.initialRead.await() }
                block(vm, manager, link, prefs)
            }
        } finally {
            runBlocking { scope.coroutineContext.job.cancelAndJoin() }
            runtime.close()
        }
    }

    private fun heldRecord() = ActiveLinkSwitch(
        previousTransport = TransportType.WIFI,
        hasBluetoothPeripheral = true,
        radioId = RADIO,
        bluetoothMac = HANDLE_MAC,
    )

    private suspend fun awaitCondition(predicate: () -> Boolean) {
        withTimeout(WAIT_MS) {
            while (!predicate()) delay(POLL_MS)
        }
    }

    private class ReadGatePreferences(private val backing: PreferencesStore = InMemoryPreferencesStore()) :
        PreferencesStore by backing {
        val initialRead = CompletableDeferred<Unit>()
        val holdNextDeviceRead = AtomicBoolean(false)
        val holdReadJob = AtomicReference<(() -> Job?)?>(null)
        val blockedJob = AtomicReference<Job?>(null)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        suspend fun awaitDeviceReadGate() {
            val requestedOwner = holdReadJob.get()
            val eligibleJob = requestedOwner == null || requestedOwner() === currentCoroutineContext().job
            if (eligibleJob && holdNextDeviceRead.compareAndSet(true, false)) {
                blockedJob.set(currentCoroutineContext().job)
                entered.complete(Unit)
                release.await()
            }
        }

        override suspend fun getString(key: String): String? {
            val value = backing.getString(key)
            if (key == PersistenceKeys.LAST_CONNECTED_RADIO_ID && initialRead.complete(Unit)) return value
            val isDeviceLookupKey = key == PersistenceKeys.LAST_CONNECTED_RADIO_ID ||
                key == PersistenceKeys.LAST_CONNECTED_DEVICE_HANDLE
            if (isDeviceLookupKey) awaitDeviceReadGate()
            return value
        }
    }

    private companion object {
        val RADIO = Uuid.normalized("B0000000-0000-0000-0000-000000000002")
        val PERIPHERAL = Uuid.normalized("C0000000-0000-0000-0000-000000000003")
        const val WIFI_HOST = "10.0.0.5"
        const val WIFI_PORT = 4403
        const val EXPECTED_RESWITCH_CONNECTS = 3
        val HANDLE_MAC = BleMac.parse("AA:BB:CC:DD:EE:01")
        val REPLACEMENT_MAC = BleMac.parse("AA:BB:CC:DD:EE:02")
        const val KEY_LENGTH = 32
        const val WAIT_MS = 5_000L
        const val POLL_MS = 10L
    }
}
