@file:OptIn(ExperimentalUuidApi::class)

package one.meshcore.transport.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no.nordicsemi.kotlin.ble.client.RemoteServices
import no.nordicsemi.kotlin.ble.client.android.exception.BondingFailedException
import no.nordicsemi.kotlin.ble.client.exception.ConnectionFailedException
import no.nordicsemi.kotlin.ble.client.exception.OperationFailedException
import no.nordicsemi.kotlin.ble.client.mock.DisconnectionReason
import no.nordicsemi.kotlin.ble.client.mock.GattInterceptor
import no.nordicsemi.kotlin.ble.client.mock.MockPeripheral
import no.nordicsemi.kotlin.ble.client.mock.MockPeripheralServer
import no.nordicsemi.kotlin.ble.client.mock.PeripheralSpec
import no.nordicsemi.kotlin.ble.client.mock.PeripheralSpecEventHandler
import no.nordicsemi.kotlin.ble.client.mock.Proximity
import no.nordicsemi.kotlin.ble.core.ConnectionState
import no.nordicsemi.kotlin.ble.core.LegacyAdvertisingSetParameters
import no.nordicsemi.kotlin.ble.core.OperationStatus
import no.nordicsemi.kotlin.ble.core.WriteType
import no.nordicsemi.kotlin.ble.server.WriteResponse
import one.meshcore.connection.LinkPeripheralState
import one.meshcore.transport.BleLinkDefaults
import one.meshcore.transport.BluetoothUnauthorizedException
import one.meshcore.transport.BondLostException
import one.meshcore.transport.CharacteristicNotFoundException
import one.meshcore.transport.FrameTooLargeException
import one.meshcore.transport.LinkDropReason
import one.meshcore.transport.MeshLinkConnectException
import one.meshcore.transport.MeshLinkListener
import one.meshcore.transport.NotificationsNotEnabledException
import one.meshcore.transport.WakeLockGuard
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("MagicNumber")
class AndroidBlePeripheralAndroidHostTest {
    @Test
    fun deadBondStatusesMapToBondLostAndTransientGattStatusesMapToMeshLinkConnectException() {
        assertIs<BondLostException>(
            mapNordicConnectError(
                ConnectionFailedException(ConnectionState.Disconnected.Reason.InsufficientAuthentication),
            ) { null },
        )
        assertIs<BondLostException>(
            mapNordicConnectError(BondingFailedException()) { null },
        )
        assertIs<BondLostException>(
            mapNordicConnectError(
                OperationFailedException(OperationStatus.InsufficientEncryption),
            ) { null },
        )
        assertIs<BondLostException>(
            mapNordicConnectError(
                ConnectionFailedException(ConnectionState.Disconnected.Reason.Unknown(137)),
            ) { null },
        )
        assertIs<MeshLinkConnectException>(
            mapNordicConnectError(
                ConnectionFailedException(ConnectionState.Disconnected.Reason.LinkLoss),
            ) { null },
        )
        assertIs<MeshLinkConnectException>(
            mapNordicConnectError(
                ConnectionFailedException(ConnectionState.Disconnected.Reason.TerminateLocalHost),
            ) { null },
        )
        assertIs<MeshLinkConnectException>(
            mapNordicConnectError(
                ConnectionFailedException(ConnectionState.Disconnected.Reason.Unknown(133)),
            ) { null },
        )
    }

    @Test
    fun rxFailureClassificationPreservesDeadBondAndUnauthorized() {
        assertIs<BondLostException>(
            classifyNordicError(
                OperationFailedException(OperationStatus.InsufficientAuthentication),
                lastReason = { null },
                rxSubscribe = true,
            ),
        )
        assertIs<BluetoothUnauthorizedException>(
            classifyNordicError(
                SecurityException("denied"),
                lastReason = { ConnectionState.Disconnected.Reason.InsufficientAuthentication },
                rxSubscribe = true,
            ),
        )
        assertIs<NotificationsNotEnabledException>(
            classifyNordicError(
                OperationFailedException(OperationStatus.SubscribeNotPermitted),
                lastReason = { null },
                rxSubscribe = true,
            ),
        )
        val cancelled = CancellationException("cancelled")
        assertEquals(
            cancelled,
            classifyNordicError(cancelled, lastReason = { null }, rxSubscribe = true),
        )
    }

    @Test
    fun missingNotifyAndMissingNusAlwaysDisconnectImmediatelyRegardlessOfAutoConnect() = runTest {
        for (autoConnect in listOf(true, false)) {
            val noNotifyDisconnects = AtomicInteger(0)
            val noNotifyRadio = simulateMeshCoreRadio(
                rxNotify = false,
                rxIndicate = false,
                eventHandler = object : PeripheralSpecEventHandler {
                    override fun onConnectionLost(peripheral: MockPeripheral, reason: DisconnectionReason) {
                        noNotifyDisconnects.incrementAndGet()
                    }
                },
            )
            val noNotifyLink = AndroidBleMeshLink(
                scope = backgroundScope,
                context = null,
                rawDeviceId = TEST_RADIO_ADDRESS,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                options = AndroidBleMeshLink.Options(
                    autoConnect = autoConnect,
                ),
                customOpenCentralManager = { _, _, managerScope ->
                    createMockCentralManager(managerScope, noNotifyRadio.spec)
                },
            )
            assertFailsWith<NotificationsNotEnabledException> { noNotifyLink.connect() }
            assertEquals(LinkPeripheralState.DISCONNECTED, noNotifyLink.linkState.value)
            assertFalse(noNotifyLink.isConnected)
            assertTrue(noNotifyDisconnects.get() >= 1, "Positive witness: peripheral disconnect ran on RX failure")
            noNotifyLink.disconnect()

            val emptyDisconnects = AtomicInteger(0)
            val emptyRadio = simulateMeshCoreRadio(
                includeNordicUart = false,
                eventHandler = object : PeripheralSpecEventHandler {
                    override fun onConnectionLost(peripheral: MockPeripheral, reason: DisconnectionReason) {
                        emptyDisconnects.incrementAndGet()
                    }
                },
            )
            val emptyLink = AndroidBleMeshLink(
                scope = backgroundScope,
                context = null,
                rawDeviceId = TEST_RADIO_ADDRESS,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                options = AndroidBleMeshLink.Options(
                    autoConnect = autoConnect,
                ),
                customOpenCentralManager = { _, _, managerScope ->
                    createMockCentralManager(managerScope, emptyRadio.spec)
                },
            )
            assertFailsWith<CharacteristicNotFoundException> { emptyLink.connect() }
            assertEquals(LinkPeripheralState.DISCONNECTED, emptyLink.linkState.value)
            assertFalse(emptyLink.isConnected)
            assertTrue(emptyDisconnects.get() >= 1, "Positive witness: peripheral disconnect ran on missing NUS")
            emptyLink.disconnect()
        }
    }

    @Test
    fun sharedCentralManagerIsReusedAcrossRetriesWithoutClosing() = runTest {
        val radio = simulateMeshCoreRadio()
        val sharedManager = createMockCentralManager(backgroundScope, radio.spec)
        var providerCalls = 0
        repeat(3) {
            val link = AndroidBleMeshLink(
                scope = backgroundScope,
                context = null,
                rawDeviceId = TEST_RADIO_ADDRESS,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                options = AndroidBleMeshLink.Options(),
                sharedCentralManager = {
                    providerCalls++
                    sharedManager
                },
            )
            link.connect()
            assertTrue(link.isConnected)
            assertTrue(link.writeFrame(byteArrayOf(0x01, 0x02)))
            link.disconnect()
            assertFalse(link.isConnected)
        }
        assertEquals(3, providerCalls)
        sharedManager.close()
    }

    @Test
    fun inboundNotificationsDeliverFramesToListenerAndAcquireWakeLockLease() = runTest {
        val leases = mutableListOf<String>()
        val guard = object : WakeLockGuard {
            override suspend fun <T> withWakeLock(tag: String, timeout: Duration, block: suspend () -> T): T = block()
            override fun acquireLease(tag: String, timeout: Duration) {
                leases += tag
            }
        }
        val radio = simulateMeshCoreRadio()
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_RADIO_ADDRESS,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            options = AndroidBleMeshLink.Options(
                wakeLockGuard = guard,
            ),
            customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, radio.spec) },
        )
        val seen = mutableListOf<ByteArray>()
        link.setListener(
            object : MeshLinkListener {
                override fun onReceived(frame: ByteArray) {
                    seen += frame
                }

                override fun onDisconnected(reason: LinkDropReason) = Unit
            },
        )
        link.connect()

        val rxHandle = requireNotNull(radio.rxHandle)
        radio.spec.simulateValueUpdate(rxHandle, byteArrayOf(1))
        radio.spec.simulateValueUpdate(rxHandle, byteArrayOf(2))
        radio.spec.simulateValueUpdate(rxHandle, byteArrayOf(3))
        advanceTimeBy(1.seconds)
        runCurrent()

        assertEquals(3, leases.size)
        assertTrue(leases.all { it == BleLinkDefaults.BLE_RX_WAKE_LOCK_TAG })
        assertEquals(3, seen.size)
        assertContentEquals(byteArrayOf(1), seen[0])
        assertContentEquals(byteArrayOf(2), seen[1])
        assertContentEquals(byteArrayOf(3), seen[2])
        link.disconnect()
    }

    @Test
    fun bondingFailureDuringConnectCancelsConnectAndThrowsBondLost() = runTest {
        val bondEvents = MutableSharedFlow<BleBondStateEvent>(extraBufferCapacity = 4)
        val stalledSpec = simulateStalledSubscribeRadio(backgroundScope)
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_RADIO_ADDRESS,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            options = AndroidBleMeshLink.Options(
                autoConnect = true,
                bondEvents = bondEvents,
            ),
            customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, stalledSpec) },
        )
        val connectResult = backgroundScope.launchCatching { link.connect() }
        advanceTimeBy(1.seconds)
        runCurrent()
        assertFalse(connectResult.isCompleted)

        bondEvents.emit(BleBondStateEvent.BONDING)
        bondEvents.emit(BleBondStateEvent.FAILED)
        advanceTimeBy(1.seconds)
        runCurrent()

        assertIs<BondLostException>(connectResult.await().exceptionOrNull())
        assertEquals(LinkPeripheralState.DISCONNECTED, link.linkState.value)
        link.disconnect()
    }

    @Test
    fun stuckDiscoveryCancelsAfterSingleDiscoveryWindowAndThrowsTransientConnectException() = runTest {
        val stalledSpec = simulateStalledSubscribeRadio(backgroundScope)
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_RADIO_ADDRESS,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            options = AndroidBleMeshLink.Options(
                autoConnect = true,
                gattConnectTimeoutOverride = 10.seconds,
                discoveryWindow = 10.seconds,
            ),
            customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, stalledSpec) },
        )

        val connectResult = backgroundScope.launchCatching { link.connect() }
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(LinkPeripheralState.CONNECTED, link.linkState.value)
        assertFalse(connectResult.isCompleted, "Positive witness: discovery/subscribe is stalled while connected")

        advanceTimeBy(6.seconds)
        runCurrent()
        val thrown = connectResult.await().exceptionOrNull()
        assertIs<MeshLinkConnectException>(thrown)
        assertFalse(thrown is BondLostException)
        assertEquals(LinkPeripheralState.DISCONNECTED, link.linkState.value)
        link.disconnect()
    }

    @Test
    fun liveTxAndRxDefinitiveBondStatusesEmitBondLostWhileTransientStatusesEmitConnectionLost() = runTest {
        val txCases = listOf(
            OperationStatus.InsufficientAuthentication to LinkDropReason.BOND_LOST,
            OperationStatus.InsufficientEncryption to LinkDropReason.BOND_LOST,
            OperationStatus.UnknownError(137) to LinkDropReason.BOND_LOST,
            OperationStatus.GattError to LinkDropReason.CONNECTION_LOST,
        )
        for ((status, expectedReason) in txCases) {
            val spec = simulateInterceptedTxRadio(
                serverScope = backgroundScope,
                onDisconnect = {},
                onTxWrite = { WriteResponse.Failure(status) },
            )
            val link = AndroidBleMeshLink(
                scope = backgroundScope,
                context = null,
                rawDeviceId = TEST_RADIO_ADDRESS,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, spec) },
            )
            val dropped = CompletableDeferred<LinkDropReason>()
            link.setListener(
                object : MeshLinkListener {
                    override fun onReceived(frame: ByteArray) = Unit
                    override fun onDisconnected(reason: LinkDropReason) {
                        dropped.complete(reason)
                    }
                },
            )
            link.connect()
            assertEquals(LinkPeripheralState.CONNECTED, link.linkState.value)
            assertFalse(link.writeFrame(byteArrayOf(0x01, 0x02)))
            advanceTimeBy(100.milliseconds)
            runCurrent()
            assertEquals(expectedReason, dropped.await(), "TX status $status must emit $expectedReason")
            link.disconnect()
        }

        for (status in listOf(
            OperationStatus.InsufficientAuthentication,
            OperationStatus.InsufficientEncryption,
            OperationStatus.UnknownError(137),
        )) {
            val radio = simulateMeshCoreRadio()
            val triggerFailure = CompletableDeferred<Unit>()
            val link = AndroidBleMeshLink(
                scope = backgroundScope,
                context = null,
                rawDeviceId = TEST_RADIO_ADDRESS,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, radio.spec) },
                subscribeRx = { _, onReady ->
                    flow {
                        onReady()
                        triggerFailure.await()
                        throw OperationFailedException(status)
                    }
                },
            )
            val dropped = CompletableDeferred<LinkDropReason>()
            link.setListener(
                object : MeshLinkListener {
                    override fun onReceived(frame: ByteArray) = Unit
                    override fun onDisconnected(reason: LinkDropReason) {
                        dropped.complete(reason)
                    }
                },
            )
            link.connect()
            assertEquals(LinkPeripheralState.CONNECTED, link.linkState.value)
            triggerFailure.complete(Unit)
            runCurrent()
            assertEquals(LinkDropReason.BOND_LOST, dropped.await(), "RX status $status must emit BOND_LOST")
            link.disconnect()
        }
    }

    @Test
    fun directConnectRefreshesStaleEmptyCacheAndConnects() = runTest {
        val staleRadio = PeripheralSpec.simulatePeripheral(
            identifier = TEST_RADIO_ADDRESS,
            proximity = Proximity.IMMEDIATE,
        ) {
            advertising(
                parameters = LegacyAdvertisingSetParameters(
                    connectable = true,
                    interval = 100.milliseconds,
                ),
            ) {
                CompleteLocalName("MeshCore-Stale")
                ServiceUuid(NORDIC_UART_SERVICE)
            }
            allowForRetrieval()
            connectable(
                name = "MeshCore-Stale",
                maxAttMtu = 517,
                isBonded = true,
                actualServices = {
                    GenericAttributeService(true)
                    addNordicUartService(txWriteWithoutResponse = true)
                },
                cachedServices = {
                    GenericAttributeService(true)
                },
            )
        }
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_RADIO_ADDRESS,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, staleRadio) },
        )

        link.connect()
        assertEquals(LinkPeripheralState.CONNECTED, link.linkState.value)
        assertEquals(LinkDropReason.CONNECTION_LOST, link.lastDropReason())
        link.disconnect()
    }

    @Test
    fun writeLimitUsesWithResponseAndAllowsFull176ByteFramesEvenAtMtu23And176() = runTest {
        assertTrue(
            BleLinkDefaults.DEFAULT_GATT_CONNECT_TIMEOUT > AndroidBleMeshLink.DIRECT_CONNECT_RETRY_BUDGET,
            "Outer GATT timeout (${BleLinkDefaults.DEFAULT_GATT_CONNECT_TIMEOUT}) must exceed internal retry budget " +
                "(${AndroidBleMeshLink.DIRECT_CONNECT_RETRY_BUDGET})",
        )
        val cases = listOf(
            Pair(false, 176),
            Pair(true, 247),
            Pair(true, 176),
            Pair(true, 23),
        )
        for ((supportsWithoutResponse, mtu) in cases) {
            val radio = simulateMeshCoreRadio(
                address = TEST_RADIO_ADDRESS,
                txWriteWithoutResponse = supportsWithoutResponse,
                maxAttMtu = mtu,
            )
            val link = AndroidBleMeshLink(
                scope = backgroundScope,
                context = null,
                rawDeviceId = TEST_RADIO_ADDRESS,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, radio.spec) },
            )
            link.connect()
            assertEquals(mtu, link.negotiatedMtu)

            val maxPayload = AndroidBleMeshLink.MAX_FRAME_SIZE
            if (mtu < maxPayload + 3) {
                val wwrLimit = requireNotNull(link.maximumWriteValueLength(WriteType.WITHOUT_RESPONSE))
                assertTrue(wwrLimit < maxPayload, "Positive witness: WITHOUT_RESPONSE ($wwrLimit) < $maxPayload")
            }
            assertTrue(link.writeFrame(ByteArray(maxPayload) { 0x11 }))
            val error = assertFailsWith<FrameTooLargeException> {
                link.writeFrame(ByteArray(maxPayload + 1) { 0x22 })
            }
            assertEquals(maxPayload + 1, error.frameBytes)
            assertEquals(maxPayload, error.maxPayloadBytes)
            assertEquals(LinkPeripheralState.CONNECTED, link.linkState.value)

            assertTrue(link.writeFrame(ByteArray(maxPayload) { 0x33 }))
            assertEquals(LinkPeripheralState.CONNECTED, link.linkState.value)
            link.disconnect()
        }
    }

    @Test
    fun postRefreshDiscoveryWaitsForDiscoveringTransitionInsteadOfReadingStaleDiscovered() = runTest {
        val radio = simulateMeshCoreRadio()
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_RADIO_ADDRESS,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, radio.spec) },
        )
        val stale = RemoteServices.Discovered(emptyList())
        val servicesFlow = MutableStateFlow<RemoteServices>(stale)
        val linkState = MutableStateFlow(LinkPeripheralState.CONNECTED)

        val waiter = async {
            link.awaitFreshDiscoverySnapshot(servicesFlow, prior = stale, linkStateFlow = linkState)
        }
        runCurrent()
        assertFalse(waiter.isCompleted, "Must not return stale pre-refresh Discovered snapshot")

        servicesFlow.value = RemoteServices.Discovering
        runCurrent()
        assertFalse(waiter.isCompleted, "Must wait while services are Discovering")

        val refreshed = RemoteServices.Discovered(emptyList())
        servicesFlow.value = refreshed
        runCurrent()
        assertEquals(refreshed, waiter.await())
        link.disconnect()
    }

    @Test
    fun involuntaryWriteErrorTimeoutAndQueueOverflowNotifyListenerExactlyOnce() = runTest {
        run {
            val peripheralDisconnects = AtomicInteger(0)
            val spec = simulateInterceptedTxRadio(
                serverScope = backgroundScope,
                onDisconnect = { peripheralDisconnects.incrementAndGet() },
                onTxWrite = { WriteResponse.Failure(OperationStatus.InsufficientEncryption) },
            )
            val link = AndroidBleMeshLink(
                scope = backgroundScope,
                context = null,
                rawDeviceId = TEST_RADIO_ADDRESS,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, spec) },
            )
            val listenerDrops = AtomicInteger(0)
            link.setListener(
                object : MeshLinkListener {
                    override fun onReceived(frame: ByteArray) = Unit
                    override fun onDisconnected(reason: LinkDropReason) {
                        listenerDrops.incrementAndGet()
                    }
                },
            )
            link.connect()
            assertFalse(link.writeFrame(byteArrayOf(0x01, 0x02)))
            advanceTimeBy(100.milliseconds)
            runCurrent()
            assertEquals(LinkPeripheralState.DISCONNECTED, link.linkState.value)
            assertEquals(1, listenerDrops.get(), "ATT write error must notify onDisconnected exactly once")
            assertTrue(peripheralDisconnects.get() >= 1, "Positive witness: peripheral.disconnect() ran")
            link.disconnect()
            assertEquals(1, listenerDrops.get())
        }

        run {
            val peripheralDisconnects = AtomicInteger(0)
            val spec = simulateInterceptedTxRadio(
                serverScope = backgroundScope,
                onDisconnect = { peripheralDisconnects.incrementAndGet() },
                onTxWrite = { awaitCancellation() },
            )
            val link = AndroidBleMeshLink(
                scope = backgroundScope,
                context = null,
                rawDeviceId = TEST_RADIO_ADDRESS,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                options = AndroidBleMeshLink.Options(
                    writeTimeout = 500.milliseconds,
                ),
                customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, spec) },
            )
            val listenerDrops = AtomicInteger(0)
            link.setListener(
                object : MeshLinkListener {
                    override fun onReceived(frame: ByteArray) = Unit
                    override fun onDisconnected(reason: LinkDropReason) {
                        listenerDrops.incrementAndGet()
                    }
                },
            )
            link.connect()
            val writeDeferred = async { link.writeFrame(byteArrayOf(0x03)) }
            advanceTimeBy(600.milliseconds)
            runCurrent()
            assertFalse(writeDeferred.await())
            advanceTimeBy(100.milliseconds)
            runCurrent()
            assertEquals(LinkPeripheralState.DISCONNECTED, link.linkState.value)
            assertEquals(1, listenerDrops.get(), "Write timeout must notify onDisconnected exactly once")
            assertTrue(peripheralDisconnects.get() >= 1, "Positive witness: peripheral.disconnect() ran on timeout")
            link.disconnect()
            assertEquals(1, listenerDrops.get())
        }

        run {
            val peripheralDisconnects = AtomicInteger(0)
            val txGate = CompletableDeferred<Unit>()
            val spec = simulateInterceptedTxRadio(
                serverScope = backgroundScope,
                onDisconnect = {
                    peripheralDisconnects.incrementAndGet()
                    txGate.complete(Unit)
                },
                onTxWrite = {
                    txGate.await()
                    WriteResponse.Failure(OperationStatus.InsufficientEncryption)
                },
            )
            val link = AndroidBleMeshLink(
                scope = backgroundScope,
                context = null,
                rawDeviceId = TEST_RADIO_ADDRESS,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                options = AndroidBleMeshLink.Options(
                    writeTimeout = 30.seconds,
                ),
                customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, spec) },
            )
            val listenerDrops = AtomicInteger(0)
            link.setListener(
                object : MeshLinkListener {
                    override fun onReceived(frame: ByteArray) = Unit
                    override fun onDisconnected(reason: LinkDropReason) {
                        listenerDrops.incrementAndGet()
                    }
                },
            )
            link.connect()
            val writes = (0 until BleLinkDefaults.MAX_OUTBOUND_QUEUE + 2).map { i ->
                async { link.writeFrame(byteArrayOf(i.toByte())) }
            }
            runCurrent()
            val results = writes.map { it.await() }
            advanceTimeBy(100.milliseconds)
            runCurrent()
            assertTrue(results.all { !it }, "All overflowed and drained writes must complete false")
            assertEquals(LinkPeripheralState.DISCONNECTED, link.linkState.value)
            assertEquals(1, listenerDrops.get(), "Queue overflow must notify onDisconnected exactly once")
            assertTrue(peripheralDisconnects.get() >= 1, "Positive witness: peripheral.disconnect() ran on overflow")
            link.disconnect()
            assertEquals(1, listenerDrops.get())
        }
    }

    @Test
    fun rxStreamEndingBeforeOrAfterReadyAwaitTearsDownSession() = runTest {
        val radioA = simulateMeshCoreRadio()
        val linkA = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_RADIO_ADDRESS,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, radioA.spec) },
            subscribeRx = { _, onReady ->
                flow {
                    onReady()
                }
            },
        )
        assertFailsWith<MeshLinkConnectException> { linkA.connect() }
        runCurrent()
        assertEquals(LinkPeripheralState.DISCONNECTED, linkA.linkState.value)
        assertFalse(linkA.isConnected)
        linkA.disconnect()

        val radioB = simulateMeshCoreRadio()
        val closeRx = CompletableDeferred<Unit>()
        val linkB = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_RADIO_ADDRESS,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, radioB.spec) },
            subscribeRx = { _, onReady ->
                flow {
                    onReady()
                    closeRx.await()
                }
            },
        )
        val disconnectedReason = CompletableDeferred<LinkDropReason>()
        linkB.setListener(
            object : MeshLinkListener {
                override fun onReceived(frame: ByteArray) = Unit

                override fun onDisconnected(reason: LinkDropReason) {
                    disconnectedReason.complete(reason)
                }
            },
        )
        linkB.connect()
        assertEquals(LinkPeripheralState.CONNECTED, linkB.linkState.value)

        closeRx.complete(Unit)
        runCurrent()
        assertEquals(LinkDropReason.CONNECTION_LOST, disconnectedReason.await())
        assertEquals(LinkPeripheralState.DISCONNECTED, linkB.linkState.value)
        assertFalse(linkB.isConnected)
        linkB.disconnect()
    }

    private fun simulateInterceptedTxRadio(
        serverScope: CoroutineScope,
        onDisconnect: () -> Unit,
        onTxWrite: suspend () -> WriteResponse,
    ): PeripheralSpec<String> {
        var txHandle: Int? = null
        val mockServer = MockPeripheralServer(serverScope) {
            GenericAttributeService(true)
            addNordicUartService(onHandles = { tx, _ -> txHandle = tx })
        }
        mockServer.interceptor = object : GattInterceptor {
            override suspend fun onWrite(handle: Int, value: ByteArray): WriteResponse =
                if (handle == txHandle) onTxWrite() else WriteResponse.Success
        }
        return PeripheralSpec.simulatePeripheral(
            identifier = TEST_RADIO_ADDRESS,
            proximity = Proximity.IMMEDIATE,
        ) {
            advertising(
                parameters = LegacyAdvertisingSetParameters(
                    connectable = true,
                    interval = 100.milliseconds,
                ),
            ) {
                CompleteLocalName("MeshCore-TxIntercept")
                ServiceUuid(NORDIC_UART_SERVICE)
            }
            allowForRetrieval()
            connectable(
                name = "MeshCore-TxIntercept",
                maxAttMtu = 517,
                isBonded = true,
                eventHandler = object : PeripheralSpecEventHandler {
                    override fun onConnectionLost(peripheral: MockPeripheral, reason: DisconnectionReason) {
                        onDisconnect()
                    }
                },
                server = mockServer,
            )
        }
    }

    private fun simulateStalledSubscribeRadio(serverScope: CoroutineScope): PeripheralSpec<String> {
        val mockServer = MockPeripheralServer(serverScope) {
            GenericAttributeService(true)
            addNordicUartService()
        }
        mockServer.interceptor = object : GattInterceptor {
            override suspend fun onWrite(handle: Int, value: ByteArray): WriteResponse = awaitCancellation()
        }
        return PeripheralSpec.simulatePeripheral(
            identifier = TEST_RADIO_ADDRESS,
            proximity = Proximity.IMMEDIATE,
        ) {
            advertising(
                parameters = LegacyAdvertisingSetParameters(
                    connectable = true,
                    interval = 100.milliseconds,
                ),
            ) {
                CompleteLocalName("MeshCore-Stalled")
                ServiceUuid(NORDIC_UART_SERVICE)
            }
            allowForRetrieval()
            connectable(
                name = "MeshCore-Stalled",
                maxAttMtu = 517,
                isBonded = true,
                server = mockServer,
            )
        }
    }

    private fun CoroutineScope.launchCatching(block: suspend () -> Unit): CompletableDeferred<Result<Unit>> {
        val deferred = CompletableDeferred<Result<Unit>>()
        launch {
            deferred.complete(
                try {
                    block()
                    Result.success(Unit)
                } catch (error: Throwable) {
                    Result.failure(error)
                },
            )
        }
        return deferred
    }
}
