package one.meshcore.android.di

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.BleMac
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.RadioEndpoint
import one.meshcore.connection.meshLinkFactory
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.persistence.seedDevice
import one.meshcore.transport.LinkDropReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BluetoothPowerOnReconnectTest {
    @Test
    fun btPowerOnStartsServiceExecutesSingleBleReconnectWithoutWifiAndHoldsWakeLockUntilSettled() = runBlocking {
        val bleHandle = "AA:BB:CC:DD:EE:65"
        val bleMac = BleMac.parse(bleHandle)
        val radioId = Uuid.normalized("B0000000-0000-4000-8000-000000000065")
        val radioKey = ByteArray(32) { 0x65 }
        val runtime = TestRustRuntime(
            prefix = "bt-power-on-6-5-",
            initialDevices = listOf(
                seedDevice(
                    radioID = radioId,
                    publicKey = radioKey,
                    endpoints = listOf(
                        RadioEndpoint.Ble(bleMac, bleHandle),
                        RadioEndpoint.Wifi("192.168.4.1", 5000, null),
                    ),
                ),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val prefs = InMemoryPreferencesStore()
        val adapterEnabled = AtomicBoolean(true)
        val countingPowerOn = AtomicBoolean(false)
        val bleAttempts = AtomicInteger(0)
        val wifiAttempts = AtomicInteger(0)
        val serviceStarts = AtomicInteger(0)
        val serviceStops = AtomicInteger(0)
        val prompts = AtomicInteger(0)
        val wakeLockHeld = AtomicBoolean(false)
        val wakeLockHeldDuringConnect = AtomicBoolean(false)
        val wakeLockReleasedBeforeReady = AtomicBoolean(false)
        val serviceStartedBeforeBleConnect = AtomicBoolean(false)
        val connectEntered = CompletableDeferred<Unit>()
        val loggedHandles = mutableListOf<String>()
        lateinit var initialLink: TestMeshLink

        try {
            val transport = AndroidRadioTransport(
                scope = scope,
                links = meshLinkFactory(
                    ble = { handle ->
                        assertEquals(bleHandle, handle)
                        if (countingPowerOn.get()) {
                            bleAttempts.incrementAndGet()
                            wakeLockHeldDuringConnect.set(wakeLockHeld.get())
                            serviceStartedBeforeBleConnect.set(serviceStarts.get() == 1)
                            connectEntered.complete(Unit)
                        }
                        TestMeshLink(publicKey = radioKey, nodeName = "DualRadio").also {
                            if (!countingPowerOn.get()) initialLink = it
                        }
                    },
                    wifi = { _, _, _ ->
                        wifiAttempts.incrementAndGet()
                        TestMeshLink(publicKey = radioKey, nodeName = "DualRadio")
                    },
                    bluetoothAdapterEnabled = { adapterEnabled.get() },
                    bluetoothConnectAuthorized = { true },
                ),
                nowEpochSeconds = { 1_700_000_000.0 },
                preferences = prefs,
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )

            withTimeout(10_000L) { transport.connectBle(bleMac) }
            assertTrue(transport.state.value is RadioConnectionState.Ready)
            adapterEnabled.set(false)
            initialLink.drop(LinkDropReason.CONNECTION_LOST)
            withTimeout(5_000L) {
                transport.state.first { it is RadioConnectionState.Disconnected }
            }
            transport.standDownBleReconnectOnAdapterOff()

            adapterEnabled.set(true)
            countingPowerOn.set(true)
            val ran = withTimeout(10_000L) {
                handleBluetoothAdapterPowerOn(
                    radioTransport = transport,
                    startConnectionService = {
                        serviceStarts.incrementAndGet()
                        true
                    },
                    stopConnectionService = { serviceStops.incrementAndGet() },
                    postReconnectPrompt = { prompts.incrementAndGet() },
                    withWakeLock = { block ->
                        wakeLockHeld.set(true)
                        try {
                            block()
                        } finally {
                            if (transport.state.value !is RadioConnectionState.Ready) {
                                wakeLockReleasedBeforeReady.set(true)
                            }
                            wakeLockHeld.set(false)
                        }
                    },
                    onLogAttempting = { loggedHandles += it },
                )
            }

            assertTrue(ran)
            assertTrue(connectEntered.isCompleted)
            assertEquals(1, serviceStarts.get())
            assertEquals(0, serviceStops.get())
            assertEquals(0, prompts.get())
            assertEquals(1, bleAttempts.get())
            assertEquals(0, wifiAttempts.get())
            assertTrue(serviceStartedBeforeBleConnect.get())
            assertTrue(wakeLockHeldDuringConnect.get())
            assertFalse(wakeLockReleasedBeforeReady.get())
            assertFalse(wakeLockHeld.get())
            assertEquals(listOf(bleHandle), loggedHandles)
            assertTrue(transport.state.value is RadioConnectionState.Ready)
            assertEquals(radioId, transport.radioId)

            transport.disconnect()
        } finally {
            scope.cancel()
            runtime.close()
        }
    }

    @Test
    fun btPowerOnAbortsEarlyAndPostsPromptWhenForegroundServiceDenied() = runBlocking {
        val bleHandle = "AA:BB:CC:DD:EE:66"
        val bleMac = BleMac.parse(bleHandle)
        val radioId = Uuid.normalized("B0000000-0000-4000-8000-000000000066")
        val radioKey = ByteArray(32) { 0x66 }
        val runtime = TestRustRuntime(
            prefix = "bt-power-on-denied-6-5-",
            initialDevices = listOf(
                seedDevice(
                    radioID = radioId,
                    publicKey = radioKey,
                    endpoints = listOf(
                        RadioEndpoint.Ble(bleMac, bleHandle),
                        RadioEndpoint.Wifi("192.168.4.1", 5000, null),
                    ),
                ),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapterEnabled = AtomicBoolean(true)
        val countingPowerOn = AtomicBoolean(false)
        val bleAttempts = AtomicInteger(0)
        val wifiAttempts = AtomicInteger(0)
        val serviceStarts = AtomicInteger(0)
        val prompts = AtomicInteger(0)
        lateinit var initialLink: TestMeshLink

        try {
            val transport = AndroidRadioTransport(
                scope = scope,
                links = meshLinkFactory(
                    ble = {
                        if (countingPowerOn.get()) bleAttempts.incrementAndGet()
                        TestMeshLink(publicKey = radioKey).also {
                            if (!countingPowerOn.get()) initialLink = it
                        }
                    },
                    wifi = { _, _, _ ->
                        wifiAttempts.incrementAndGet()
                        TestMeshLink(publicKey = radioKey)
                    },
                    bluetoothAdapterEnabled = { adapterEnabled.get() },
                    bluetoothConnectAuthorized = { true },
                ),
                nowEpochSeconds = { 1_700_000_000.0 },
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )

            withTimeout(10_000L) { transport.connectBle(bleMac) }
            adapterEnabled.set(false)
            initialLink.drop(LinkDropReason.CONNECTION_LOST)
            withTimeout(5_000L) {
                transport.state.first { it is RadioConnectionState.Disconnected }
            }
            transport.standDownBleReconnectOnAdapterOff()

            adapterEnabled.set(true)
            countingPowerOn.set(true)
            val ran = handleBluetoothAdapterPowerOn(
                radioTransport = transport,
                startConnectionService = {
                    serviceStarts.incrementAndGet()
                    false
                },
                stopConnectionService = {},
                postReconnectPrompt = { prompts.incrementAndGet() },
                withWakeLock = { it() },
                onLogAttempting = {},
            )

            assertFalse(ran)
            assertEquals(1, serviceStarts.get())
            assertEquals(1, prompts.get())
            assertEquals(0, bleAttempts.get())
            assertEquals(0, wifiAttempts.get())
        } finally {
            scope.cancel()
            runtime.close()
        }
    }

    @Test
    fun packetsPerMinuteCollectorOnlyRunsWhenForegroundAndConnected() = runBlocking {
        val isForeground = MutableStateFlow(false)
        val connectionState = MutableStateFlow<RadioConnectionState>(RadioConnectionState.Disconnected.Idle)
        val activeCollectors = AtomicInteger(0)
        val latestPpm = MutableStateFlow(-1)
        val emitted = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            collectPacketsPerMinuteWhileActive(
                isForeground = isForeground,
                connectionState = connectionState,
                observePacketsPerMinute = {
                    flow {
                        activeCollectors.incrementAndGet()
                        try {
                            emit(12)
                            emitted.complete(Unit)
                            kotlinx.coroutines.awaitCancellation()
                        } finally {
                            activeCollectors.decrementAndGet()
                        }
                    }
                },
                onPacketsPerMinute = { latestPpm.value = it },
            )
        }
        try {
            withTimeout(5_000L) { latestPpm.first { it == 0 } }
            assertEquals(0, activeCollectors.get())

            connectionState.value = RadioConnectionState.Ready("AA:BB:CC:DD:EE:01")
            assertEquals(0, activeCollectors.get())

            isForeground.value = true
            withTimeout(5_000L) {
                emitted.await()
                latestPpm.first { it == 12 }
            }
            assertEquals(1, activeCollectors.get())

            isForeground.value = false
            withTimeout(5_000L) { latestPpm.first { it == 0 } }
            assertEquals(0, activeCollectors.get())
        } finally {
            job.cancel()
            scope.cancel()
        }
    }
}
