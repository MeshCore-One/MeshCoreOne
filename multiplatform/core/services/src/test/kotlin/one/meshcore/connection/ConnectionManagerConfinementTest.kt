package one.meshcore.connection

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import one.meshcore.channel.ChannelSlotOccupantChanged
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.HandshakeBehavior
import one.meshcore.rust.HostServicesRuntime
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.persistence.seedDevice
import one.meshcore.transport.BondLostException
import one.meshcore.transport.CharacteristicNotFoundException
import one.meshcore.transport.LinkDropReason
import one.meshcore.transport.MeshLink
import one.meshcore.transport.MeshLinkConnectException
import one.meshcore.transport.MeshLinkListener
import one.meshcore.transport.TcpProbeResult
import one.meshcore.transport.WakefulScheduler
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.PushEvent
import uniffi.mc1_ffi.FfiDeadlineUpdate
import uniffi.mc1_ffi.FfiEventBatch
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionManagerConfinementTest {
    @Test
    fun concurrentExternalMutatorsSerializeCleanlyAndWithPairingSuspendedBlocksReconnect() = runBlocking {
        val runtime = TestRustRuntime("conn-confinement-")
        val actorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        try {
            val transport = AndroidRadioTransport(
                scope = actorScope,
                links = meshLinkFactory(
                    ble = { TestMeshLink() },
                    reconnectBle = { TestMeshLink(connectGate = CompletableDeferred()) },
                    bluetoothAdapterEnabled = { true },
                    bluetoothConnectAuthorized = { true },
                ),
                nowEpochSeconds = { 1_700_000_000.0 },
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )

            transport.wantsConnection = true
            transport.currentEndpoint = RadioEndpoint.Ble(BleMac.parse("AA:BB:CC:DD:EE:01"))
            val armedCount = AtomicInteger(0)
            val jobs = (0 until 24).map { idx ->
                async(Dispatchers.IO) {
                    if (idx % 2 == 0) {
                        transport.standDownBleReconnectOnAdapterOff()
                    } else if (transport.armBleReconnectIfWanted()) {
                        armedCount.incrementAndGet()
                    }
                }
            }
            jobs.awaitAll()
            assertTrue(armedCount.get() >= 1, "Positive witness: armBleReconnectIfWanted armed at least once")

            transport.withPairingSuspended {
                assertTrue(transport.pairingInProgress)
                assertFalse(transport.armBleReconnectIfWanted())
            }
            assertFalse(transport.pairingInProgress)
            transport.disconnect()
        } finally {
            actorScope.cancel()
            runtime.close()
        }
    }

    @Test
    fun supersedingConnectCancelsAndJoinsInFlightHandshakeBeforeOpeningNextTransport() = runBlocking {
        val runtime = TestRustRuntime("conn-supersede-6-4-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val timeline = Collections.synchronizedList(mutableListOf<String>())
        val stall = HandshakeBehavior.Stall()
        val keyA = ByteArray(32) { 0x1A }
        val keyB = ByteArray(32) { 0x2B }
        val linkA = TestMeshLink(
            publicKey = keyA,
            nodeName = "RadioA",
            handshakeBehavior = stall,
        )
        val linkB = TestMeshLink(
            publicKey = keyB,
            nodeName = "RadioB",
        )
        var linkADisconnectedBeforeBOpened = false
        try {
            val transport = AndroidRadioTransport(
                scope = scope,
                links = meshLinkFactory(
                    ble = { handle ->
                        if (handle == "AA:BB:CC:DD:EE:0B" && timeline.contains("open:AA:BB:CC:DD:EE:0A")) {
                            linkADisconnectedBeforeBOpened = linkA.disconnectCount.get() >= 1
                        }
                        timeline += "open:$handle"
                        if (handle == "AA:BB:CC:DD:EE:0A") linkA else linkB
                    },
                ),
                nowEpochSeconds = { 1_700_000_000.0 },
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )

            transport.connectBle(BleMac.parse("AA:BB:CC:DD:EE:0B"))
            val storedRadioB = checkNotNull(transport.radioId)
            transport.disconnect()
            timeline.clear()

            val connectA = async(Dispatchers.IO) {
                try {
                    transport.connectBle(BleMac.parse("AA:BB:CC:DD:EE:0A"))
                    timeline += "A:completed"
                } catch (cancelled: CancellationException) {
                    timeline += "A:cancelled"
                    throw cancelled
                }
            }

            withTimeout(5_000L) { stall.firstFrameSent.await() }
            assertFalse(connectA.isCompleted)

            withTimeout(10_000L) { transport.connectBle(BleMac.parse("AA:BB:CC:DD:EE:0B")) }

            val connectAResult = runCatching { connectA.await() }
            assertIs<CancellationException>(connectAResult.exceptionOrNull())
            assertTrue(linkADisconnectedBeforeBOpened, "Connect A must tear down before B opens transport")
            assertTrue(linkA.disconnectCount.get() >= 1, "Connect A's transport must be torn down")
            assertIs<RadioConnectionState.Ready>(transport.state.value)
            assertEquals("AA:BB:CC:DD:EE:0B", transport.state.value.handle)
            assertEquals(storedRadioB, transport.radioId)
            assertEquals(
                listOf("open:AA:BB:CC:DD:EE:0A", "open:AA:BB:CC:DD:EE:0B"),
                timeline.filter { it.startsWith("open:") },
            )

            transport.disconnect()
        } finally {
            scope.cancel()
            runtime.close()
        }
    }

    @Test
    fun caseVariantBleMacNormalizesAndPreservesAllThreeIdentityAxesWithoutGhostRow() = runBlocking {
        val runtime = TestRustRuntime("conn-mac-identity-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val radioKey = ByteArray(32) { 0x42 }
        val openedHandles = mutableListOf<String>()
        try {
            val transport = AndroidRadioTransport(
                scope = scope,
                links = meshLinkFactory(
                    ble = { handle ->
                        openedHandles += handle
                        TestMeshLink(publicKey = radioKey, nodeName = "CaseNode")
                    },
                ),
                nowEpochSeconds = { 1_700_000_000.0 },
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )

            val expectedMac = BleMac.parse("AA:BB:CC:DD:EE:FF")
            transport.connectBle(BleMac.parse("aa:bb:cc:dd:ee:ff"))
            assertIs<RadioConnectionState.Ready>(transport.state.value)
            val firstRadioId = checkNotNull(transport.radioId)
            val firstDevice = runtime.deviceStore.fetchDevices().single()
            assertEquals(expectedMac, DeviceSelectionFilter.bleMac(firstDevice.endpoints))
            assertEquals(firstRadioId, runtime.deviceStore.fetchDeviceByBluetoothAddress(expectedMac)?.radioID)
            assertEquals(firstRadioId, firstDevice.radioID)
            assertContentEquals(radioKey, firstDevice.publicKey)

            transport.disconnect()

            transport.connectBle(expectedMac)
            assertIs<RadioConnectionState.Ready>(transport.state.value)
            val secondRadioId = checkNotNull(transport.radioId)
            val devicesAfter = runtime.deviceStore.fetchDevices()
            assertEquals(1, devicesAfter.size, "Case-variant MAC must not create a ghost device row")
            val secondDevice = devicesAfter.single()
            assertEquals(expectedMac, DeviceSelectionFilter.bleMac(secondDevice.endpoints))
            assertEquals(firstRadioId, secondRadioId)
            assertEquals(firstRadioId, secondDevice.radioID)
            assertContentEquals(radioKey, secondDevice.publicKey)
            assertEquals(listOf("AA:BB:CC:DD:EE:FF", "AA:BB:CC:DD:EE:FF"), openedHandles)

            transport.disconnect()
        } finally {
            scope.cancel()
            runtime.close()
        }
    }

    @Test
    fun wifiReconnectTransitionsToBoundedSlowBackoffPast300sAndRecovers() = runBlocking {
        val runtime = TestRustRuntime("conn-wifi-backoff-")
        val actorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        var nowSeconds = 1_000.0
        val delays = mutableListOf<Duration>()
        val dialCount = AtomicInteger(0)
        val scheduler = object : WakefulScheduler {
            override suspend fun awaitDelay(duration: Duration) {
                delays += duration
                nowSeconds += duration.inWholeMilliseconds / 1_000.0
            }
        }
        try {
            val expectedFastBackoffs = listOf(15.seconds, 30.seconds, 60.seconds, 120.seconds)

            val transport = AndroidRadioTransport(
                scope = actorScope,
                links = meshLinkFactory(
                    ble = { TestMeshLink() },
                    wifi = { _, _, _ ->
                        val attempt = dialCount.incrementAndGet()
                        if (attempt <= 6) {
                            throw MeshLinkConnectException("radio unreachable")
                        }
                        TestMeshLink()
                    },
                ),
                nowEpochSeconds = { nowSeconds },
                wakefulScheduler = scheduler,
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )
            transport.setAppActive(false)
            transport.wantsConnection = true
            val endpoint = RadioEndpoint.Wifi("192.168.4.1", 5000)
            transport.currentEndpoint = endpoint
            transport.currentTransportType = TransportType.WIFI

            transport.startWifiReconnectLocked(endpoint)
            withTimeout(5_000L) {
                transport.reconnectJob?.join()
            }

            assertEquals(7, dialCount.get(), "Positive witness: loop retried past 300s and recovered on attempt 7")
            assertEquals(expectedFastBackoffs, delays.take(4))
            assertEquals(
                WIFI_SLOW_RETRY_BACKOFF,
                delays.last(),
                "Past 300s fast window, retries must transition to bounded 60s slow backoff",
            )
            assertIs<RadioConnectionState.Ready>(transport.state.value)
            transport.disconnect()
        } finally {
            actorScope.cancel()
            runtime.close()
        }
    }

    @Test
    fun wifiReconnectInsideCooldownSleepsRemainingCooldownInsteadOfDropping() = runBlocking {
        val runtime = TestRustRuntime("conn-wifi-cooldown-")
        val actorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        var nowSeconds = 2_010.0
        val delays = mutableListOf<Duration>()
        val dialCount = AtomicInteger(0)
        val scheduler = object : WakefulScheduler {
            override suspend fun awaitDelay(duration: Duration) {
                delays += duration
                nowSeconds += duration.inWholeMilliseconds / 1_000.0
            }
        }
        try {
            val transport = AndroidRadioTransport(
                scope = actorScope,
                links = meshLinkFactory(
                    ble = { TestMeshLink() },
                    wifi = { _, _, _ ->
                        dialCount.incrementAndGet()
                        TestMeshLink()
                    },
                ),
                nowEpochSeconds = { nowSeconds },
                wakefulScheduler = scheduler,
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )
            transport.wantsConnection = true
            val endpoint = RadioEndpoint.Wifi("192.168.4.1", 5000)
            transport.currentEndpoint = endpoint
            transport.currentTransportType = TransportType.WIFI
            transport.lastWifiReconnectStartSeconds = 2_000.0

            transport.startWifiReconnectLocked(endpoint)
            withTimeout(5_000L) {
                transport.reconnectJob?.join()
            }

            assertEquals(listOf(25.seconds), delays, "Must sleep exact remaining cooldown before dialing")
            assertEquals(1, dialCount.get(), "Must dial after remaining cooldown instead of exiting to Disconnected")
            assertIs<RadioConnectionState.Ready>(transport.state.value)
            transport.disconnect()
        } finally {
            actorScope.cancel()
            runtime.close()
        }
    }

    @Test
    fun bleReconnectDisconnectsImmediatelyOnCharacteristicNotFoundAndSleepsSingleBackoff() = runBlocking {
        val runtime = TestRustRuntime("conn-ble-no-hold-")
        val actorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val events = Collections.synchronizedList(mutableListOf<String>())
        val delays = mutableListOf<Duration>()
        val attempts = AtomicInteger(0)
        val scheduler = object : WakefulScheduler {
            override suspend fun awaitDelay(duration: Duration) {
                if (duration == BLE_MAX_CONNECTING_UI_WINDOW) awaitCancellation()
                events += "sleep:${duration.inWholeSeconds}s"
                delays += duration
            }
        }
        try {
            val transport = AndroidRadioTransport(
                scope = actorScope,
                links = meshLinkFactory(
                    ble = { TestMeshLink() },
                    reconnectBle = {
                        if (attempts.incrementAndGet() == 1) {
                            object : MeshLink {
                                override fun setListener(listener: MeshLinkListener?) = Unit

                                override suspend fun connect() {
                                    events += "connect:fail"
                                    throw CharacteristicNotFoundException()
                                }

                                override suspend fun disconnect() {
                                    events += "disconnect"
                                }

                                override suspend fun writeFrame(bytes: ByteArray): Boolean = false
                            }
                        } else {
                            events += "connect:ok"
                            TestMeshLink()
                        }
                    },
                    bluetoothAdapterEnabled = { true },
                    bluetoothConnectAuthorized = { true },
                ),
                nowEpochSeconds = { 2_500.0 },
                wakefulScheduler = scheduler,
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )
            transport.wantsConnection = true
            val endpoint = RadioEndpoint.Ble(BleMac.parse("AA:BB:CC:DD:EE:09"))
            transport.currentEndpoint = endpoint
            transport.currentTransportType = TransportType.BLUETOOTH

            transport.startBleReconnectLocked(endpoint)
            withTimeout(5_000L) {
                transport.reconnectJob?.join()
            }

            assertEquals(2, attempts.get())
            assertEquals(1, delays.size, "Must sleep exactly 1x backoff (not 2x hold+retry)")
            val firstDisconnect = events.indexOf("disconnect")
            val firstSleep = events.indexOfFirst { it.startsWith("sleep:") }
            assertTrue(firstDisconnect >= 0, "Positive witness: failed link disconnect() was called")
            assertTrue(firstDisconnect < firstSleep, "disconnect() must run before backoff sleep: $events")
            assertIs<RadioConnectionState.Ready>(transport.state.value)
            transport.disconnect()
        } finally {
            actorScope.cancel()
            runtime.close()
        }
    }

    @Test
    fun bleAutoReconnectBacksOffAndRecoversWithoutCircuitBreaker(): Unit = runBlocking {
        val runtime = TestRustRuntime("conn-ble-backoff-")
        val actorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val delays = mutableListOf<Duration>()
        val dialAttempts = AtomicInteger(0)
        val scheduler = object : WakefulScheduler {
            override suspend fun awaitDelay(duration: Duration) {
                delays += duration
            }
        }
        try {
            val transport = AndroidRadioTransport(
                scope = actorScope,
                links = meshLinkFactory(
                    ble = { TestMeshLink() },
                    reconnectBle = {
                        if (dialAttempts.incrementAndGet() <= 3) {
                            throw MeshLinkConnectException("transient gatt miss")
                        }
                        TestMeshLink()
                    },
                    bluetoothAdapterEnabled = { true },
                    bluetoothConnectAuthorized = { true },
                ),
                nowEpochSeconds = { 2_000.0 },
                wakefulScheduler = scheduler,
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )
            transport.wantsConnection = true
            val endpoint = RadioEndpoint.Ble(BleMac.parse("AA:BB:CC:DD:EE:01"))
            transport.currentEndpoint = endpoint
            transport.currentTransportType = TransportType.BLUETOOTH

            transport.startBleReconnectLocked(endpoint)
            withTimeout(5_000L) {
                transport.reconnectJob?.join()
            }

            assertEquals(4, dialAttempts.get(), "Loop must recover on attempt 4 after 3 transient misses")
            assertEquals(listOf(2.seconds, 5.seconds, 15.seconds), delays.take(3))
            assertIs<RadioConnectionState.Ready>(transport.state.value)
        } finally {
            actorScope.cancel()
            runtime.close()
        }
    }

    @Test
    fun wifiHeartbeatProbeSkipsWhileRustLinkIsBusy() = runBlocking {
        val runtime = TestRustRuntime("conn-wifi-probe-gate-")
        val actorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        try {
            val transport = AndroidRadioTransport(
                scope = actorScope,
                links = meshLinkFactory(ble = { TestMeshLink() }),
                nowEpochSeconds = { 3_000.0 },
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )
            val endpoint = RadioEndpoint.Wifi("192.168.4.1", 5000)
            assertTrue(shouldPauseWiFiHeartbeat(RadioConnectionState.Connecting(endpoint.handle)))
            assertTrue(shouldPauseWiFiHeartbeat(RadioConnectionState.Syncing(endpoint.handle)))
            transport.activeSession.mutableConnectionState.value = RadioConnectionState.Ready(endpoint.handle)
            assertFalse(shouldPauseWiFiHeartbeat(transport.state.value, rustLinkBusy = false))

            transport.rustSyncActivityActive = true
            assertTrue(transport.isRustLinkBusyForHealthProbe())
            assertEquals(TcpProbeResult.SKIPPED, transport.runWifiHeartbeatProbe(endpoint, transport.sessionGeneration))

            transport.rustSyncActivityActive = false
            assertFalse(transport.isRustLinkBusyForHealthProbe())
        } finally {
            actorScope.cancel()
            runtime.close()
        }
    }

    @Test
    fun wifiHeartbeatProbeDoesNotSkipWhenOutboundWriteIsWedged() = runBlocking {
        val runtime = TestRustRuntime("conn-wifi-wedged-probe-")
        val actorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val writeBlocked = kotlinx.coroutines.CompletableDeferred<Unit>()
        val allowWriteFinish = kotlinx.coroutines.CompletableDeferred<Unit>()
        val delegate = TestMeshLink(nodeName = "WedgedWifi")
        val blockNextWrite = java.util.concurrent.atomic.AtomicBoolean(false)
        val wedgedLink = object : MeshLink {
            override val isConnected: Boolean get() = delegate.isConnected

            override fun setListener(listener: MeshLinkListener?) = delegate.setListener(listener)

            override suspend fun connect() = delegate.connect()

            override suspend fun disconnect() {
                allowWriteFinish.complete(Unit)
                delegate.disconnect()
            }

            override suspend fun writeFrame(bytes: ByteArray): Boolean {
                if (blockNextWrite.get()) {
                    writeBlocked.complete(Unit)
                    allowWriteFinish.await()
                    return false
                }
                return delegate.writeFrame(bytes)
            }
        }
        try {
            val transport = AndroidRadioTransport(
                scope = actorScope,
                links = meshLinkFactory(
                    ble = { TestMeshLink() },
                    wifi = { _, _, _ -> wedgedLink },
                ),
                nowEpochSeconds = { 3_500.0 },
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )
            val endpoint = RadioEndpoint.Wifi("192.168.4.1", 5000)
            transport.connectWifi(endpoint.host, endpoint.port)
            assertIs<RadioConnectionState.Ready>(transport.state.value)

            blockNextWrite.set(true)
            val wedgedCall = async(Dispatchers.IO) {
                runCatching { transport.services?.getBattery() }
            }
            withTimeout(5_000L) { writeBlocked.await() }
            assertTrue(
                runtime.host.hasActiveOps,
                "Positive witness: wedged outbound op is active in RustRuntimeHost",
            )
            assertFalse(
                transport.isRustLinkBusyForHealthProbe(),
                "Wedged outbound write must not cause Wi-Fi heartbeat probe to be skipped",
            )

            allowWriteFinish.complete(Unit)
            wedgedCall.cancel()
            transport.disconnect()
        } finally {
            actorScope.cancel()
            runtime.close()
        }
    }

    @Test
    fun reconnectReusesSingletonRustHostServicesAndAdvancesSessionGeneration() = runBlocking {
        val runtime = TestRustRuntime("conn-shared-adapters-")
        val actorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        try {
            val transport = AndroidRadioTransport(
                scope = actorScope,
                links = meshLinkFactory(ble = { TestMeshLink() }),
                nowEpochSeconds = { 4_000.0 },
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )

            transport.connectBle(BleMac.parse("AA:BB:CC:DD:EE:02"))
            assertIs<RadioConnectionState.Ready>(transport.state.value)
            val first = checkNotNull(transport.services)
            val firstGen = transport.sessionGeneration
            val firstRadioId = checkNotNull(first.activeRadioId)

            transport.disconnect()
            assertIs<RadioConnectionState.Disconnected>(transport.state.value)
            assertNull(first.activeRadioId)

            transport.connectBle(BleMac.parse("AA:BB:CC:DD:EE:02"))
            assertIs<RadioConnectionState.Ready>(transport.state.value)
            val second = checkNotNull(transport.services)

            assertSame(first, second)
            assertTrue(transport.sessionGeneration > firstGen)
            assertEquals(firstRadioId, second.activeRadioId)
        } finally {
            actorScope.cancel()
            runtime.close()
        }
    }

    @Test
    fun linkDropDuringSyncingPreservesReconnectBackoffAndPreReadyBondLostPropagates() = runBlocking {
        val runtime = TestRustRuntime("conn-sync-drop-bond-")
        val actorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val delays = Collections.synchronizedList(mutableListOf<Duration>())
        val attempts = AtomicInteger(0)
        val sawSyncingBeforeDrop = AtomicBoolean(false)
        val scheduler = object : WakefulScheduler {
            override suspend fun awaitDelay(duration: Duration) {
                if (duration == BLE_MAX_CONNECTING_UI_WINDOW) awaitCancellation()
                delays += duration
            }
        }
        try {
            lateinit var transport: AndroidRadioTransport
            transport = AndroidRadioTransport(
                scope = actorScope,
                links = meshLinkFactory(
                    ble = {
                        TestMeshLink(
                            handshakeBehavior = HandshakeBehavior.DropOnFirstWrite(LinkDropReason.BOND_LOST),
                        )
                    },
                    reconnectBle = {
                        if (attempts.incrementAndGet() == 1) {
                            lateinit var dropLink: TestMeshLink
                            dropLink = TestMeshLink().apply {
                                commandInterceptor = { cmd, _ ->
                                    if (cmd == TestMeshLink.CMD_GET_CONTACTS) {
                                        withTimeout(3_000L) {
                                            while (transport.state.value !is RadioConnectionState.Syncing) delay(5)
                                        }
                                        sawSyncingBeforeDrop.set(true)
                                        dropLink.drop(LinkDropReason.CONNECTION_LOST)
                                        emptyList()
                                    } else {
                                        null
                                    }
                                }
                            }
                            dropLink
                        } else {
                            TestMeshLink()
                        }
                    },
                    bluetoothAdapterEnabled = { true },
                    bluetoothConnectAuthorized = { true },
                ),
                nowEpochSeconds = { 4_500.0 },
                wakefulScheduler = scheduler,
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )
            val endpoint = RadioEndpoint.Ble(BleMac.parse("AA:BB:CC:DD:EE:12"))
            transport.wantsConnection = true
            transport.currentEndpoint = endpoint
            transport.currentTransportType = TransportType.BLUETOOTH

            transport.startBleReconnectLocked(endpoint)
            withTimeout(5_000L) { transport.reconnectJob?.join() }

            assertTrue(sawSyncingBeforeDrop.get(), "Positive witness: drop fired after entering Syncing")
            assertEquals(2, attempts.get())
            assertEquals(listOf(2.seconds), delays.toList(), "Syncing drop must keep reconnect backoff instead of 0s")
            assertIs<RadioConnectionState.Ready>(transport.state.value)
            transport.disconnect()

            val bondLostMac = BleMac.parse("AA:BB:CC:DD:EE:13")
            assertFailsWith<BondLostException> { transport.connectBle(bondLostMac) }
            assertEquals(RadioConnectionState.BondLost(bondLostMac), transport.state.value)
        } finally {
            actorScope.cancel()
            runtime.close()
        }
    }

    @Test
    fun liveBondLostAndReconnectBondEscalationParkInBondLostWithZeroFurtherAttempts() = runBlocking {
        val runtime = TestRustRuntime("conn-bond-lost-terminal-")
        val actorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val reconnectAttempts = AtomicInteger(0)
        val liveLinkRef = java.util.concurrent.atomic.AtomicReference<TestMeshLink>()
        val scheduler = object : WakefulScheduler {
            override suspend fun awaitDelay(duration: Duration) {
                if (duration == BLE_MAX_CONNECTING_UI_WINDOW) awaitCancellation()
            }
        }
        try {
            val transport = AndroidRadioTransport(
                scope = actorScope,
                links = meshLinkFactory(
                    ble = { TestMeshLink().also(liveLinkRef::set) },
                    reconnectBle = {
                        reconnectAttempts.incrementAndGet()
                        TestMeshLink(
                            handshakeBehavior = HandshakeBehavior.DropOnFirstWrite(LinkDropReason.BOND_LOST),
                        )
                    },
                    bluetoothAdapterEnabled = { true },
                    bluetoothConnectAuthorized = { true },
                ),
                nowEpochSeconds = { 4_600.0 },
                wakefulScheduler = scheduler,
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )

            val liveMac = BleMac.parse("AA:BB:CC:DD:EE:41")
            transport.connectBle(liveMac)
            assertIs<RadioConnectionState.Ready>(transport.state.value)
            assertEquals(0, reconnectAttempts.get())

            liveLinkRef.get().drop(LinkDropReason.BOND_LOST)
            withTimeout(5_000L) {
                while (transport.state.value !is RadioConnectionState.BondLost) delay(5)
            }
            assertEquals(RadioConnectionState.BondLost(liveMac), transport.state.value)
            assertNull(transport.reconnectJob, "Live BOND_LOST must not launch background BLE reconnect")
            assertEquals(0, reconnectAttempts.get())

            val reconnectMac = BleMac.parse("AA:BB:CC:DD:EE:42")
            val reconnectEndpoint = RadioEndpoint.Ble(reconnectMac)
            transport.wantsConnection = true
            transport.currentEndpoint = reconnectEndpoint
            transport.currentTransportType = TransportType.BLUETOOTH
            transport.startBleReconnectLocked(reconnectEndpoint)
            withTimeout(5_000L) { transport.reconnectJob?.join() }

            assertEquals(1, reconnectAttempts.get(), "Positive witness: reconnect ran once before ESCALATE_BOND_LOST")
            assertEquals(RadioConnectionState.BondLost(reconnectMac), transport.state.value)
            assertNull(transport.reconnectJob, "ESCALATE_BOND_LOST must terminate background BLE reconnect loop")

            assertNull(transport.bleMacEligibleForAdapterPowerOn())
            assertFalse(transport.armBleReconnectIfWanted())
            transport.withPairingSuspended {}
            assertEquals(RadioConnectionState.BondLost(reconnectMac), transport.state.value)
            assertNull(transport.reconnectJob, "resumeConnectionAfterPairing must not arm reconnect while BondLost")
            assertEquals(1, reconnectAttempts.get(), "resumeConnectionAfterPairing must make zero connect attempts")

            transport.reconnectBleOnAdapterPowerOn(reconnectMac)
            assertEquals(2, reconnectAttempts.get(), "Positive witness: direct power-on ran a single attempt")
            assertEquals(RadioConnectionState.BondLost(reconnectMac), transport.state.value)
            assertNull(transport.reconnectJob, "reconnectBleOnAdapterPowerOn must not arm reconnect after BondLost")
            assertEquals(2, reconnectAttempts.get(), "No further attempts may follow BondLost")
        } finally {
            actorScope.cancel()
            runtime.close()
        }
    }

    @Test
    fun wifiOnlyFailedConnectRetainsWifiEndpointForReconnectAndNeverDialsBle() = runBlocking {
        val radioId = Uuid.normalized("B1000000-0000-4000-8000-000000000002")
        val bleHandle = "AA:BB:CC:DD:EE:19"
        val prefs = InMemoryPreferencesStore()
        prefs.persistLastConnection(radioId, "DualRadio", handle = bleHandle)
        val runtime = TestRustRuntime(
            "conn-wifi-only-ble-guard-",
            initialDevices = listOf(
                seedDevice(
                    radioId,
                    ByteArray(32) { 0x31 },
                    listOf(
                        RadioEndpoint.Wifi("192.168.4.1", 5000),
                        RadioEndpoint.Ble(BleMac.parse(bleHandle)),
                    ),
                ),
            ),
        )
        val actorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val bleCalls = AtomicInteger(0)
        val wifiCalls = AtomicInteger(0)
        val wifiOnline = AtomicBoolean(false)
        try {
            val transport = AndroidRadioTransport(
                scope = actorScope,
                links = meshLinkFactory(
                    ble = {
                        bleCalls.incrementAndGet()
                        TestMeshLink()
                    },
                    wifi = { _, _, _ ->
                        wifiCalls.incrementAndGet()
                        if (!wifiOnline.get()) throw MeshLinkConnectException("wifi offline")
                        TestMeshLink(publicKey = ByteArray(32) { 0x31 })
                    },
                ),
                nowEpochSeconds = { 5_000.0 },
                preferences = prefs,
                intentStore = ConnectionIntentStore(prefs),
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )

            assertFailsWith<MeshLinkConnectException> { transport.connectWifi("192.168.4.2", 5000) }
            assertEquals(1, wifiCalls.get(), "Positive witness: initial Wi-Fi connect attempted once")
            assertEquals(
                RadioEndpoint.Wifi("192.168.4.2", 5000),
                transport.currentEndpoint,
                "Failed Wi-Fi connect must retain the Wi-Fi endpoint for auto-reconnect",
            )
            assertEquals(TransportType.WIFI, transport.currentTransportType)
            assertTrue(transport.wantsConnection, "Precondition: failed connect keeps wantsConnection armed")
            assertTrue(
                transport.shouldMaintainConnectionService,
                "Service must remain alive for Wi-Fi-return reconnect",
            )
            assertFalse(transport.pairingInProgress, "Precondition: pairing is not in progress")
            assertFalse(transport.armBleReconnectIfWanted(), "Must not arm BLE reconnect after failed Wi-Fi connect")
            assertEquals(0, bleCalls.get(), "Failed Wi-Fi connect must never silently dial BLE")

            wifiOnline.set(true)
            assertTrue(
                transport.armWifiReconnectOnWifiAvailable(),
                "Wi-Fi-return auto-reconnect must arm from the retained Wi-Fi endpoint",
            )
            withTimeout(5_000L) { transport.reconnectJob?.join() }
            assertEquals(RadioConnectionState.Ready("192.168.4.2:5000"), transport.state.value)
            assertEquals(2, wifiCalls.get())
            assertEquals(0, bleCalls.get())

            transport.disconnect()
            assertNull(transport.currentEndpoint, "Explicit disconnect must clear retained endpoint")
            assertNull(transport.currentTransportType)
            assertFalse(transport.shouldMaintainConnectionService)
        } finally {
            actorScope.cancel()
            runtime.close()
        }
    }

    @Test
    fun earlySyncEventsAreNotDroppedAndCleanConnectFiresOnDeviceSyncedOnce() = runBlocking {
        val runtime = TestRustRuntime("conn-early-sync-events-")
        val actorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val syncCount = AtomicInteger(0)
        val occupantEvents = Collections.synchronizedList(mutableListOf<Set<Int>>())
        val radioKey = ByteArray(32) { 0x55 }
        val secretA = ByteArray(16) { 0x11 }
        val secretB = ByteArray(16) { 0x22 }
        var connectNum = 0
        try {
            val transport = AndroidRadioTransport(
                scope = actorScope,
                links = meshLinkFactory(
                    ble = {
                        connectNum += 1
                        val channels = if (connectNum == 1) {
                            mapOf(0 to ("Public" to TestMeshLink.PUBLIC_CHANNEL_SECRET), 1 to ("OpsA" to secretA))
                        } else {
                            mapOf(0 to ("Public" to TestMeshLink.PUBLIC_CHANNEL_SECRET), 1 to ("OpsB" to secretB))
                        }
                        TestMeshLink(publicKey = radioKey, nodeName = "SyncEventsNode", initialChannels = channels)
                    },
                ),
                nowEpochSeconds = { 5_500.0 },
                onDeviceSynced = { syncCount.incrementAndGet() },
                hostServicesFactory = { host, isInForeground, shouldNotifySyncCompleted ->
                    RustHostServices(
                        host = host,
                        runtime = HostServicesRuntime(
                            scope = actorScope,
                            nowEpochSeconds = { 5_500.0 },
                            isInForeground = isInForeground,
                        ),
                        slotOccupantChanged = ChannelSlotOccupantChanged { _, slots -> occupantEvents += slots },
                        onDeviceSynced = { syncCount.incrementAndGet() },
                        shouldNotifySyncCompleted = shouldNotifySyncCompleted,
                    )
                },
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )

            val syncMac = BleMac.parse("AA:BB:CC:DD:EE:20")
            transport.connectBle(syncMac)
            assertIs<RadioConnectionState.Ready>(transport.state.value)
            assertEquals(1, syncCount.get(), "Clean initial connect must fire onDeviceSynced exactly once")
            transport.disconnect()

            transport.connectBle(syncMac)
            assertIs<RadioConnectionState.Ready>(transport.state.value)
            assertEquals(2, syncCount.get(), "Second clean connect must fire onDeviceSynced once more")
            withTimeout(5_000L) {
                while (occupantEvents.none { 1 in it }) delay(5)
            }
            assertTrue(
                occupantEvents.any { 1 in it },
                "Early ChannelSlotOccupantsChanged emitted during sync must not be dropped: $occupantEvents",
            )
            transport.disconnect()
        } finally {
            actorScope.cancel()
            runtime.close()
        }
    }

    @Test
    fun disconnectAndDisconnectForPairingDoNotLeakServicesWhenPublishRadioSessionIsSuspended() = runBlocking {
        for (forPairing in listOf(false, true)) {
            val runtime = TestRustRuntime("conn-publish-race-$forPairing-")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val enteredPublish = CompletableDeferred<Unit>()
            val releasePublish = CompletableDeferred<Unit>()
            val backingPrefs = InMemoryPreferencesStore()
            val gatedPrefs = object : PreferencesStore by backingPrefs {
                override suspend fun putString(key: String, value: String) {
                    if (key == PersistenceKeys.LAST_CONNECTED_RADIO_ID && enteredPublish.complete(Unit)) {
                        releasePublish.await()
                    }
                    backingPrefs.putString(key, value)
                }
            }
            val activeSession = MutableActiveSessionProvider()
            try {
                val transport = AndroidRadioTransport(
                    scope = scope,
                    links = meshLinkFactory(
                        ble = { TestMeshLink(publicKey = ByteArray(32) { 0x51 }, nodeName = "RaceRadio") },
                    ),
                    nowEpochSeconds = { 1_700_000_000.0 },
                    preferences = gatedPrefs,
                    activeSession = activeSession,
                    rustHostProvider = runtime.hostProvider,
                    rustBridgeProvider = runtime.bridgeProvider,
                )

                val connectJob = async(Dispatchers.IO) {
                    runCatching { transport.connectBle(BleMac.parse("AA:BB:CC:DD:EE:51")) }
                }
                withTimeout(5_000L) { enteredPublish.await() }
                val genBeforeDisconnect = transport.sessionGeneration

                val disconnectJob = async(Dispatchers.IO) {
                    if (forPairing) transport.disconnectForPairing() else transport.disconnect()
                }
                withTimeout(5_000L) {
                    while (transport.sessionGeneration == genBeforeDisconnect) delay(5)
                }
                releasePublish.complete(Unit)

                withTimeout(5_000L) { disconnectJob.await() }
                withTimeout(5_000L) { connectJob.await() }

                assertIs<RadioConnectionState.Disconnected>(transport.state.value)
                assertNull(activeSession.services)
                assertNull(activeSession.activeRadioId.value)
                assertNull(transport.services)
                assertNull(transport.radioId)
            } finally {
                releasePublish.complete(Unit)
                scope.cancel()
                runtime.close()
            }
        }
    }

    @Test
    fun readyTransitionSurvivesOver512EventBurstWhilePublishRadioSessionIsSuspended(): Unit = runBlocking {
        val runtime = TestRustRuntime("conn-ready-burst-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val enteredPublish = CompletableDeferred<Unit>()
        val releasePublish = CompletableDeferred<Unit>()
        val backingPrefs = InMemoryPreferencesStore()
        val gatedPrefs = object : PreferencesStore by backingPrefs {
            override suspend fun putString(key: String, value: String) {
                if (key == PersistenceKeys.LAST_CONNECTED_RADIO_ID && enteredPublish.complete(Unit)) {
                    releasePublish.await()
                }
                backingPrefs.putString(key, value)
            }
        }
        try {
            val transport = AndroidRadioTransport(
                scope = scope,
                links = meshLinkFactory(
                    ble = { TestMeshLink(publicKey = ByteArray(32) { 0x62 }, nodeName = "BurstRadio") },
                ),
                nowEpochSeconds = { 1_700_000_000.0 },
                preferences = gatedPrefs,
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )

            val connectJob = async(Dispatchers.IO) {
                transport.connectBle(BleMac.parse("AA:BB:CC:DD:EE:62"))
            }
            withTimeout(5_000L) { enteredPublish.await() }
            withTimeout(5_000L) {
                runtime.host.connectionState.first { it is EngineConnectionState.Ready }
            }
            // Exceed the 512-event SubscriberHub queue capacity while publishRadioSession is suspended.
            runtime.host.eventObserver.onEvents(
                FfiEventBatch(
                    transportControl = emptyList(),
                    deadlineUpdate = FfiDeadlineUpdate.Unchanged,
                    events = List(600) { PushEvent.SyncActivityEnded },
                    rxPulses = emptyList(),
                    rxLogEntries = emptyList(),
                ),
            )
            releasePublish.complete(Unit)

            withTimeout(5_000L) { connectJob.await() }
            assertIs<RadioConnectionState.Ready>(transport.state.value)
        } finally {
            releasePublish.complete(Unit)
            scope.cancel()
            runtime.close()
        }
    }
}
