@file:OptIn(ExperimentalUuidApi::class)

package one.meshcore.transport.android

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import androidx.test.core.app.ApplicationProvider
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
import no.nordicsemi.kotlin.ble.client.mock.ConnectionResult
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
import no.nordicsemi.kotlin.ble.core.PrimaryPhy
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
import one.meshcore.transport.classifyGattConnectFailure
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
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

    @Test
    fun directConnectOpensGattDirectlyWithoutPreBondingEvenWhenUnbonded() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = mutableListOf<String>()
        val handle = "AA:BB:CC:DD:EE:01"
        val radio = simulateMeshCoreRadio(address = handle, isBonded = false)
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = handle,
            ioDispatcher = dispatcher,
            options = AndroidBleMeshLink.Options(
                autoConnect = false,
                isBonded = {
                    events += "isBonded:false"
                    false
                },
            ),
            customOpenCentralManager = { _, _, managerScope ->
                events += "openCentralManager"
                createMockCentralManager(managerScope, radio.spec)
            },
        )

        link.connect()
        assertEquals(listOf("isBonded:false", "openCentralManager"), events)
        assertTrue(link.isConnected)
        link.disconnect()
    }

    @Test
    fun disconnectCancelsInFlightGattConnectImmediately() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val handle = "AA:BB:CC:DD:EE:01"
        val radio = simulateMeshCoreRadio(
            address = handle,
            isBonded = true,
            proximity = Proximity.OUT_OF_RANGE,
        )
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = handle,
            ioDispatcher = dispatcher,
            options = AndroidBleMeshLink.Options(
                autoConnect = true,
            ),
            customOpenCentralManager = { _, _, managerScope ->
                createMockCentralManager(managerScope, radio.spec)
            },
        )

        val connectJob = async { link.connect() }
        advanceTimeBy(1.seconds)
        runCurrent()
        assertFalse(connectJob.isCompleted)

        link.disconnect()
        runCurrent()
        assertFailsWith<CancellationException> { connectJob.await() }
        assertFalse(link.isConnected)
    }

    @Test
    fun autoConnectFlagForwardsAndDisconnectsImmediatelyOnMissingNordicUart() = runTest {
        val observedAutoConnect = mutableListOf<Boolean>()
        for (autoConnect in listOf(true, false)) {
            val emptyRadio = simulateMeshCoreRadio(
                address = TEST_RADIO_ADDRESS,
                includeNordicUart = false,
            )
            val link = AndroidBleMeshLink(
                scope = backgroundScope,
                context = null,
                rawDeviceId = TEST_RADIO_ADDRESS,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                options = AndroidBleMeshLink.Options(autoConnect = autoConnect),
                customOpenCentralManager = { _, auto, managerScope ->
                    observedAutoConnect += auto
                    createMockCentralManager(managerScope, emptyRadio.spec)
                },
            )
            assertFailsWith<CharacteristicNotFoundException> { link.connect() }
            assertFalse(link.isConnected, "failed discovery must disconnect immediately (autoConnect=$autoConnect)")
            link.disconnect()
        }
        assertEquals(listOf(true, false), observedAutoConnect)
    }

    @Test
    fun initialHandshakeNegotiatesFullAttMtu517() = runTest {
        val radio = simulateMeshCoreRadio(address = TEST_RADIO_ADDRESS, maxAttMtu = 517)
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_RADIO_ADDRESS,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, radio.spec) },
        )

        link.connect()
        assertEquals(517, link.negotiatedMtu)
        link.disconnect()
    }

    @Test
    fun bothAutoConnectAndDirectConnectDisconnectImmediatelyOnNotificationsNotEnabled() = runTest {
        for (autoConnect in listOf(true, false)) {
            val noNotifyRadio = simulateMeshCoreRadio(
                address = TEST_RADIO_ADDRESS,
                rxNotify = false,
                rxIndicate = false,
            )
            val link = AndroidBleMeshLink(
                scope = backgroundScope,
                context = null,
                rawDeviceId = TEST_RADIO_ADDRESS,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                options = AndroidBleMeshLink.Options(autoConnect = autoConnect),
                customOpenCentralManager = { _, _, managerScope ->
                    createMockCentralManager(managerScope, noNotifyRadio.spec)
                },
            )
            assertFailsWith<NotificationsNotEnabledException> { link.connect() }
            assertFalse(link.isConnected, "must tear down GATT immediately on NotificationsNotEnabledException")
            link.disconnect()
            assertFalse(link.isConnected)
        }
    }

    @Test
    fun nordicConnectionStatesMapToLinkPeripheralState() {
        assertEquals(LinkPeripheralState.CONNECTING, ConnectionState.Connecting.toLinkPeripheralState())
        assertEquals(LinkPeripheralState.CONNECTED, ConnectionState.Connected.toLinkPeripheralState())
        assertEquals(LinkPeripheralState.DISCONNECTING, ConnectionState.Disconnecting.toLinkPeripheralState())
        assertEquals(LinkPeripheralState.DISCONNECTED, ConnectionState.Disconnected().toLinkPeripheralState())
    }

    @Test
    fun transientGattStatusesReturnNullAndDefinitiveBondStatusesMapToBondLost() {
        assertNull(classifyGattConnectFailure(8))
        assertNull(classifyGattConnectFailure(22))
        assertNull(classifyGattConnectFailure(133))
        assertNull(classifyGattConnectFailure(19))
        assertIs<BondLostException>(classifyGattConnectFailure(5))
        assertIs<BondLostException>(classifyGattConnectFailure(15))
        assertIs<BondLostException>(classifyGattConnectFailure(137))

        assertEquals(
            LinkDropReason.BOND_LOST,
            ConnectionState.Disconnected.Reason.InsufficientAuthentication.toDropReason(),
        )
        assertEquals(LinkDropReason.BOND_LOST, ConnectionState.Disconnected.Reason.Unknown(15).toDropReason())
        assertEquals(LinkDropReason.BOND_LOST, ConnectionState.Disconnected.Reason.Unknown(137).toDropReason())
        assertEquals(LinkDropReason.CONNECTION_LOST, ConnectionState.Disconnected.Reason.LinkLoss.toDropReason())
        assertEquals(
            LinkDropReason.CONNECTION_LOST,
            ConnectionState.Disconnected.Reason.TerminatePeerUser.toDropReason(),
        )
        assertEquals("status=8", ConnectionState.Disconnected.Reason.LinkLoss.toDiagnosticString())
        assertEquals("status=133", ConnectionState.Disconnected.Reason.Unknown(133).toDiagnosticString())
        assertNull(ConnectionState.Disconnected.Reason.Success.toDiagnosticString())
    }

    @Test
    fun bleMeshLinkEmitsStateTransitionsAcrossConnectAndSimulatedDrop() = runTest {
        val radio = simulateMeshCoreRadio()
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_RADIO_ADDRESS,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, radio.spec) },
        )
        val seen = mutableListOf<LinkPeripheralState>()
        val job = launch { link.linkState.collect { seen += it } }
        runCurrent()

        link.connect()
        assertEquals(LinkPeripheralState.CONNECTED, link.linkState.value)

        radio.spec.simulateDisconnection()
        runCurrent()
        assertEquals(LinkPeripheralState.DISCONNECTED, link.linkState.value)
        assertTrue(seen.contains(LinkPeripheralState.CONNECTED))
        assertEquals(LinkPeripheralState.DISCONNECTED, seen.last())

        job.cancel()
        link.disconnect()
    }

    @Test
    fun busyOperationStatusMapsToGattStatusFailureException() {
        val mapped = mapNordicWriteError(OperationFailedException(OperationStatus.Busy))
        val statusError = assertIs<GattStatusFailureException>(mapped)
        assertEquals(OperationStatus.Busy.code, statusError.status)
    }

    @Test
    fun rejectedOperationStatusMapsToGattStatusFailureException() {
        val mapped = mapNordicWriteError(OperationFailedException(OperationStatus.WriteNotPermitted))
        val statusError = assertIs<GattStatusFailureException>(mapped)
        assertEquals(OperationStatus.WriteNotPermitted.code, statusError.status)
    }

    @Test
    fun writesOverConnectedBleMeshLinkSucceedAndReturnFalseAfterDisconnect() = runTest {
        val radio = simulateMeshCoreRadio(txWriteWithoutResponse = true)
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_RADIO_ADDRESS,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, radio.spec) },
        )
        link.connect()
        assertTrue(link.writeFrame(byteArrayOf(0x01, 0x02)))
        assertTrue(link.writeFrame(byteArrayOf(0x03, 0x04)))

        link.disconnect()
        assertFalse(link.writeFrame(byteArrayOf(0x05)))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidBleHandleAndConnectWrapAndroidHostTest {
    @Test
    fun lowercaseMacHandleResolvesForOpenCentralManagerAndBondCheckWithoutError() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        val remote = adapter.getRemoteDevice(UPPERCASE_MAC)
        shadowOf(remote).setBondState(BluetoothDevice.BOND_BONDED)

        assertTrue(app.isBleDeviceBonded(LOWERCASE_MAC))

        val radio = simulateMeshCoreRadio(address = UPPERCASE_MAC)
        var openedAddress: String? = null
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = app,
            rawDeviceId = LOWERCASE_MAC,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            customOpenCentralManager = { address, _, managerScope ->
                openedAddress = address
                createMockCentralManager(managerScope, radio.spec)
            },
        )

        link.connect()
        assertEquals(UPPERCASE_MAC, openedAddress)
        assertTrue(link.isConnected)
        link.disconnect()
    }

    @Test
    fun connectPhaseDeniedConnectionWrapsIntoMeshLinkConnectException() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val radio = simulateMeshCoreRadio(
            address = UPPERCASE_MAC,
            isBonded = false,
            eventHandler = object : PeripheralSpecEventHandler {
                override fun onConnectionRequest(peripheral: MockPeripheral, phy: PrimaryPhy): ConnectionResult =
                    ConnectionResult.Deny
            },
        )
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = app,
            rawDeviceId = LOWERCASE_MAC,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            customOpenCentralManager = { _, _, managerScope ->
                createMockCentralManager(managerScope, radio.spec)
            },
        )

        val thrown = runCatching { link.connect() }.exceptionOrNull()
        assertIs<MeshLinkConnectException>(thrown)
    }

    private companion object {
        const val LOWERCASE_MAC = "aa:bb:cc:dd:ee:ff"
        const val UPPERCASE_MAC = "AA:BB:CC:DD:EE:FF"
    }
}
