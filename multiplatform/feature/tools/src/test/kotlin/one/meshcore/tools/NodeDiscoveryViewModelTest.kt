package one.meshcore.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.meshLinkFactory
import one.meshcore.contact.AddContactError
import one.meshcore.contact.ContactProtocolErrorCode
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.meshcore.DiscoverResponse
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testDeviceDto
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NodeDiscoveryViewModelTest {

    @Test
    fun tagToLittleEndianBytesMatchesKnownVector() {
        val bytes = NodeDiscoveryViewModel.tagToLittleEndianBytes(0x4433_2211L)
        assertEquals(listOf(0x11, 0x22, 0x33, 0x44), bytes.map { it.toInt() and 0xFF })
    }

    @Test
    fun scanCollectsTaggedDiscoverResponsesAndStopsAfterWindow() = runTest {
        val events = MutableSharedFlow<DiscoverResponse>(extraBufferCapacity = 8)
        val tag = 0x1122_3344L
        val tagBytes = NodeDiscoveryViewModel.tagToLittleEndianBytes(tag)
        var unknownNodeLabel = NODE_DISCOVERY_UNKNOWN_NODE
        val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000099")
        TestRustRuntime(
            prefix = "mc1-node-disc-scan-",
            ioDispatcher = StandardTestDispatcher(testScheduler),
        ).use { runtime ->
            val service = ContactService(
                store = runtime.contactStore,
                now = { NOW },
                engine = runtime.host,
            )
            val vm = NodeDiscoveryViewModel(
                dependencies = NodeDiscoveryViewModel.Dependencies(
                    sendDiscover = { _, _ -> tag },
                    events = { events },
                    contactService = { service },
                    discoveredNodeStore = { runtime.discoveredNodeStore },
                    radioId = { radio },
                    errorText = { NODE_DISCOVERY_LOCALIZED_ERROR },
                    notConnectedMessage = { NODE_DISCOVERY_NOT_CONNECTED },
                    scanFailedMessage = { NODE_DISCOVERY_SCAN_FAILED },
                    unknownNodeLabel = { unknownNodeLabel },
                ),
                scanDurationMs = 1_000L,
                nowEpochSeconds = { NOW },
            )
            vm.scan(this)
            runCurrent()
            events.emit(discoverEvent(tagBytes, snr = 8.5, keyByte = 0xAB))
            events.emit(discoverEvent(ByteArray(4) { 0 }, snr = 1.0, keyByte = 0xCD))
            runCurrent()
            assertEquals(1, vm.state.value.sortedResults.size)
            assertEquals(8.5, vm.state.value.sortedResults.first().snr)
            assertEquals("$NODE_DISCOVERY_UNKNOWN_NODE (ABABABAB)", vm.state.value.sortedResults.first().name)

            unknownNodeLabel = "Nœud inconnu"
            events.emit(discoverEvent(tagBytes, snr = 7.5, keyByte = 0xCD))
            runCurrent()
            assertEquals(
                "Nœud inconnu (CDCDCDCD)",
                vm.state.value.results.single { it.publicKey.first() == 0xCD.toByte() }.name,
            )
            assertTrue(vm.state.value.isScanning)
            advanceTimeBy(1_100L)
            runCurrent()
            assertFalse(vm.state.value.isScanning)
            assertTrue(vm.state.value.hasScannedOnce)
        }
    }

    @Test
    fun ownerReplacementCancelsRetiredScanAndClearsRadioOwnedState() = runTest {
        val tag = 0x1122_3344L
        val releaseRetiredCollector = CompletableDeferred<Unit>()
        val retiredEvents = retiringEventFlow(tag, releaseRetiredCollector)
        val vm = scanningViewModel(events = { retiredEvents }, tag = tag)
        vm.setSortOrder(NodeDiscoverySortOrder.NAME)
        vm.scan(this)
        runCurrent()
        assertTrue(vm.state.value.isScanning)
        assertEquals(1, vm.state.value.results.size)

        vm.stopScan(clearOwnedState = true)
        runCurrent()
        releaseRetiredCollector.complete(Unit)
        runCurrent()

        assertFalse(vm.state.value.isScanning)
        assertFalse(vm.state.value.hasScannedOnce)
        assertTrue(vm.state.value.results.isEmpty())
        assertTrue(vm.state.value.addedPublicKeyHexes.isEmpty())
        assertNull(vm.state.value.errorMessage)
        assertEquals(NodeDiscoverySortOrder.NAME, vm.state.value.sortOrder)
    }

    @Test
    fun retiredScanCompletionCannotStopReplacementScan() = runTest {
        val tag = 0x1122_3344L
        val releaseRetiredCollector = CompletableDeferred<Unit>()
        val replacementEvents = MutableSharedFlow<DiscoverResponse>()
        var events: Flow<DiscoverResponse> = retiringEventFlow(tag, releaseRetiredCollector)
        val vm = scanningViewModel(events = { events }, tag = tag)
        vm.scan(this)
        runCurrent()
        assertTrue(vm.state.value.isScanning)

        events = replacementEvents
        vm.scan(this)
        runCurrent()
        assertTrue(vm.state.value.isScanning)

        releaseRetiredCollector.complete(Unit)
        runCurrent()

        assertTrue(vm.state.value.isScanning)
        assertFalse(vm.state.value.hasScannedOnce)
        vm.stopScan()
    }

    @Test
    fun scanWithoutEventsShowsNotConnectedAndDoesNotScan() = runTest {
        var sent = 0
        val vm = NodeDiscoveryViewModel(
            dependencies = NodeDiscoveryViewModel.Dependencies(
                sendDiscover = { _, _ ->
                    sent += 1
                    1L
                },
                events = { null },
                contactService = { null },
                discoveredNodeStore = { null },
                radioId = { null },
                notConnectedMessage = { filter -> "no radio for ${filter.name}" },
                errorText = { NODE_DISCOVERY_LOCALIZED_ERROR },
                scanFailedMessage = { NODE_DISCOVERY_SCAN_FAILED },
                unknownNodeLabel = { NODE_DISCOVERY_UNKNOWN_NODE },
            ),
        )
        vm.setFilter(NodeDiscoveryFilter.SENSORS)
        vm.scan(this)
        runCurrent()
        assertEquals(0, sent)
        assertEquals("no radio for SENSORS", vm.state.value.errorMessage)
        assertFalse(vm.state.value.isScanning)
        assertFalse(vm.state.value.hasScannedOnce)
    }

    @Test
    fun stoppingAScanDoesNotSendAnotherDiscover() = runTest {
        var sent = 0
        val events = MutableSharedFlow<DiscoverResponse>(extraBufferCapacity = 1)
        val vm = NodeDiscoveryViewModel(
            dependencies = NodeDiscoveryViewModel.Dependencies(
                sendDiscover = { _, _ ->
                    sent += 1
                    1L
                },
                events = { events },
                contactService = { null },
                discoveredNodeStore = { null },
                radioId = { null },
                errorText = { NODE_DISCOVERY_LOCALIZED_ERROR },
                notConnectedMessage = { NODE_DISCOVERY_NOT_CONNECTED },
                scanFailedMessage = { NODE_DISCOVERY_SCAN_FAILED },
                unknownNodeLabel = { NODE_DISCOVERY_UNKNOWN_NODE },
            ),
            scanDurationMs = 60_000L,
        )
        vm.scan(this)
        runCurrent()
        assertEquals(1, sent)
        assertTrue(vm.state.value.isScanning)

        vm.stopScan()
        runCurrent()

        assertEquals(1, sent)
        assertFalse(vm.state.value.isScanning)
        assertTrue(vm.state.value.hasScannedOnce)
        assertNull(vm.state.value.errorMessage)
    }

    @Test
    fun localFilterSortErrorClearAndIdleStopKeepRadioQuiet() = runTest {
        var radioReads = 0
        val vm = NodeDiscoveryViewModel(
            dependencies = NodeDiscoveryViewModel.Dependencies(
                { _, _ -> 0L.also { radioReads += 1 } },
                { null.also { radioReads += 1 } },
                { null.also { radioReads += 1 } },
                { null.also { radioReads += 1 } },
                { null.also { radioReads += 1 } },
                errorText = { NODE_DISCOVERY_LOCALIZED_ERROR },
                notConnectedMessage = { NODE_DISCOVERY_NOT_CONNECTED },
                scanFailedMessage = { NODE_DISCOVERY_SCAN_FAILED },
                unknownNodeLabel = { NODE_DISCOVERY_UNKNOWN_NODE },
            ),
        )
        vm.setSortOrder(NodeDiscoverySortOrder.NAME)
        vm.setFilter(NodeDiscoveryFilter.SENSORS)
        vm.clearError()
        vm.stopScan()
        runCurrent()

        assertEquals(0, radioReads)
        assertEquals(NodeDiscoverySortOrder.NAME, vm.state.value.sortOrder)
        assertEquals(NodeDiscoveryFilter.SENSORS, vm.state.value.filter)
        assertFalse(vm.state.value.isScanning)
        assertFalse(vm.state.value.hasScannedOnce)
        assertNull(vm.state.value.errorMessage)
    }

    @Test
    fun aSendFailureShowsScanFailedNotEnglish() = runTest {
        val events = MutableSharedFlow<DiscoverResponse>(extraBufferCapacity = 1)
        val vm = NodeDiscoveryViewModel(
            dependencies = NodeDiscoveryViewModel.Dependencies(
                sendDiscover = { _, _ -> error("radio down") },
                events = { events },
                contactService = { null },
                discoveredNodeStore = { null },
                radioId = { null },
                scanFailedMessage = { "scan fail" },
                errorText = { NODE_DISCOVERY_LOCALIZED_ERROR },
                notConnectedMessage = { NODE_DISCOVERY_NOT_CONNECTED },
                unknownNodeLabel = { NODE_DISCOVERY_UNKNOWN_NODE },
            ),
            scanDurationMs = 1_000L,
        )
        vm.scan(this)
        runCurrent()
        assertEquals("scan fail", vm.state.value.errorMessage)
        assertFalse(vm.state.value.isScanning)
        assertTrue(vm.state.value.hasScannedOnce)
    }

    @Test
    fun persistFaultOnNamePreloadStillScans() = runTest {
        var sent = 0
        val events = MutableSharedFlow<DiscoverResponse>(extraBufferCapacity = 1)
        val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000099")
        TestRustRuntime(
            prefix = "mc1-node-disc-preload-",
        ).use { runtime ->
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContacts(radioID: Uuid) = error("db locked")
            }
            val service = ContactService(
                store = store,
                now = { NOW },
                engine = runtime.host,
            )
            val vm = NodeDiscoveryViewModel(
                dependencies = NodeDiscoveryViewModel.Dependencies(
                    sendDiscover = { _, _ ->
                        sent += 1
                        1L
                    },
                    events = { events },
                    contactService = { service },
                    discoveredNodeStore = { runtime.discoveredNodeStore },
                    radioId = { radio },
                    errorText = { NODE_DISCOVERY_LOCALIZED_ERROR },
                    notConnectedMessage = { NODE_DISCOVERY_NOT_CONNECTED },
                    scanFailedMessage = { NODE_DISCOVERY_SCAN_FAILED },
                    unknownNodeLabel = { NODE_DISCOVERY_UNKNOWN_NODE },
                ),
                scanDurationMs = 1_000L,
                nowEpochSeconds = { NOW },
            )

            vm.scan(this)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (sent == 0 && System.nanoTime() < deadline) {
                runCurrent()
                Thread.sleep(2L)
            }

            assertEquals(1, sent)
            assertNull(vm.state.value.errorMessage)
            assertTrue(vm.state.value.isScanning)
        }
    }

    private fun discoverEvent(tag: ByteArray, snr: Double, keyByte: Int): DiscoverResponse = DiscoverResponse(
        nodeType = ContactType.REPEATER.raw,
        snrIn = 5.0,
        snr = snr,
        rssi = -90,
        pathLength = 1,
        tag = tag,
        publicKey = ByteArray(32) { keyByte.toByte() },
    )

    @Test
    fun addNodeMarksPublicKeyAsAdded() = runTest {
        val publicKey = ByteArray(32) { 0x11 }
        NodeDiscoveryRadioFixture().use { radio ->
            val vm = NodeDiscoveryViewModel(
                dependencies = NodeDiscoveryViewModel.Dependencies(
                    sendDiscover = { _, _ -> 1L },
                    events = { null },
                    contactService = { radio.contactService },
                    discoveredNodeStore = { radio.discoveredNodeStore },
                    radioId = { radio.radioId },
                    isRadioConnected = { true },
                    errorText = { NODE_DISCOVERY_LOCALIZED_ERROR },
                    notConnectedMessage = { NODE_DISCOVERY_NOT_CONNECTED },
                    scanFailedMessage = { NODE_DISCOVERY_SCAN_FAILED },
                    unknownNodeLabel = { NODE_DISCOVERY_UNKNOWN_NODE },
                ),
                nowEpochSeconds = { NOW },
            )
            val result = NodeDiscoveryResult(
                name = "Hilltop",
                publicKey = publicKey,
                nodeType = ContactType.REPEATER.raw,
                snr = 9.0,
                snrIn = 4.0,
                rssi = -80,
                scanFilter = NodeDiscoveryFilter.REPEATERS,
                receivedAtEpochSeconds = NOW,
            )
            vm.addNode(result)
            assertTrue(vm.state.value.isAdded(result))
            assertEquals(1, radio.addedContacts.size)
            val stored = radio.contactStore.fetchContacts(radio.radioId).single()
            assertEquals(publicKey.toUppercaseHex(), stored.publicKey.toUppercaseHex())
            assertEquals(0L, stored.lastModified)
        }
    }

    @Test
    fun addNodeFallsBackUnknownTypeToRepeater() = runTest {
        NodeDiscoveryRadioFixture().use { radio ->
            val vm = NodeDiscoveryViewModel(
                dependencies = NodeDiscoveryViewModel.Dependencies(
                    sendDiscover = { _, _ -> 1L },
                    events = { null },
                    contactService = { radio.contactService },
                    discoveredNodeStore = { radio.discoveredNodeStore },
                    radioId = { radio.radioId },
                    isRadioConnected = { true },
                    errorText = { NODE_DISCOVERY_LOCALIZED_ERROR },
                    notConnectedMessage = { NODE_DISCOVERY_NOT_CONNECTED },
                    scanFailedMessage = { NODE_DISCOVERY_SCAN_FAILED },
                    unknownNodeLabel = { NODE_DISCOVERY_UNKNOWN_NODE },
                ),
                nowEpochSeconds = { NOW },
            )
            val result = NodeDiscoveryResult(
                name = "Mystery",
                publicKey = ByteArray(32) { 0x22 },
                nodeType = 0xFF,
                snr = 1.0,
                snrIn = 1.0,
                rssi = -90,
                scanFilter = NodeDiscoveryFilter.REPEATERS,
                receivedAtEpochSeconds = NOW,
            )
            vm.addNode(result)
            assertEquals(ContactType.REPEATER.raw, radio.addedContacts.single().typeRawValue)
            assertEquals(
                ContactType.REPEATER.raw,
                radio.contactStore.fetchContacts(radio.radioId).single().typeRawValue,
            )
            assertTrue(vm.state.value.isAdded(result))
        }
    }

    @Test
    fun addNodeTableFullMapsToNodeListFull() = runTest {
        NodeDiscoveryRadioFixture(
            onAddContact = { ContactProtocolErrorCode.TABLE_FULL.toByte() },
        ).use { radio ->
            val vm = NodeDiscoveryViewModel(
                dependencies = NodeDiscoveryViewModel.Dependencies(
                    sendDiscover = { _, _ -> 1L },
                    events = { null },
                    contactService = { radio.contactService },
                    discoveredNodeStore = { radio.discoveredNodeStore },
                    radioId = { radio.radioId },
                    isRadioConnected = { true },
                    maxContacts = { 200 },
                    errorText = { NODE_DISCOVERY_LOCALIZED_ERROR },
                    notConnectedMessage = { NODE_DISCOVERY_NOT_CONNECTED },
                    scanFailedMessage = { NODE_DISCOVERY_SCAN_FAILED },
                    unknownNodeLabel = { NODE_DISCOVERY_UNKNOWN_NODE },
                ),
            )
            vm.addNode(
                NodeDiscoveryResult(
                    name = "Hilltop",
                    publicKey = ByteArray(32) { 0x11 },
                    nodeType = ContactType.REPEATER.raw,
                    snr = 9.0,
                    snrIn = 4.0,
                    rssi = -80,
                    scanFilter = NodeDiscoveryFilter.REPEATERS,
                    receivedAtEpochSeconds = NOW,
                ),
            )
            val error = vm.state.value.addError
            assertEquals(AddContactError.NodeListFull(200), error)
            vm.clearError()
            assertNull(vm.state.value.addError)
            assertNull(vm.state.value.errorMessage)
        }
    }

    @Test
    fun addWhileDisconnectedDoesNotReachTheRadio() = runTest {
        NodeDiscoveryRadioFixture().use { radio ->
            val vm = NodeDiscoveryViewModel(
                dependencies = NodeDiscoveryViewModel.Dependencies(
                    sendDiscover = { _, _ -> 1L },
                    events = { null },
                    contactService = { radio.contactService },
                    discoveredNodeStore = { radio.discoveredNodeStore },
                    radioId = { radio.radioId },
                    isRadioConnected = { false },
                    errorText = { NODE_DISCOVERY_LOCALIZED_ERROR },
                    notConnectedMessage = { NODE_DISCOVERY_NOT_CONNECTED },
                    scanFailedMessage = { NODE_DISCOVERY_SCAN_FAILED },
                    unknownNodeLabel = { NODE_DISCOVERY_UNKNOWN_NODE },
                ),
            )
            vm.addNode(
                NodeDiscoveryResult(
                    name = "Hilltop",
                    publicKey = ByteArray(32) { 0x11 },
                    nodeType = ContactType.REPEATER.raw,
                    snr = 9.0,
                    snrIn = 4.0,
                    rssi = -80,
                    scanFilter = NodeDiscoveryFilter.REPEATERS,
                    receivedAtEpochSeconds = NOW,
                ),
            )
            assertTrue(radio.addedContacts.isEmpty())
            assertTrue(radio.contactStore.fetchContacts(radio.radioId).isEmpty())
            assertNull(vm.state.value.addError)
            assertNull(vm.state.value.addingPublicKeyHex)
            assertTrue(vm.state.value.addedPublicKeyHexes.isEmpty())
        }
    }

    private fun retiringEventFlow(tag: Long, release: CompletableDeferred<Unit>): Flow<DiscoverResponse> = flow {
        emit(discoverEvent(NodeDiscoveryViewModel.tagToLittleEndianBytes(tag), snr = 8.5, keyByte = 0xAB))
        try {
            awaitCancellation()
        } finally {
            withContext(NonCancellable) { release.await() }
        }
    }

    private fun scanningViewModel(events: () -> Flow<DiscoverResponse>?, tag: Long): NodeDiscoveryViewModel =
        NodeDiscoveryViewModel(
            dependencies = NodeDiscoveryViewModel.Dependencies(
                sendDiscover = { _, _ -> tag },
                events = events,
                contactService = { null },
                discoveredNodeStore = { null },
                radioId = { null },
                errorText = { NODE_DISCOVERY_LOCALIZED_ERROR },
                notConnectedMessage = { NODE_DISCOVERY_NOT_CONNECTED },
                scanFailedMessage = { NODE_DISCOVERY_SCAN_FAILED },
                unknownNodeLabel = { NODE_DISCOVERY_UNKNOWN_NODE },
            ),
            scanDurationMs = 60_000L,
            nowEpochSeconds = { NOW },
        )

    private companion object {
        const val NOW = 1_700_000_000L
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class NodeDiscoveryFaultTest {
    @Test
    fun closeRejectsLaterScanAndAddWork() = runTest {
        var dependencyReads = 0
        val vm = NodeDiscoveryViewModel(
            dependencies = NodeDiscoveryViewModel.Dependencies(
                sendDiscover = { _, _ -> error("send") },
                events = {
                    dependencyReads += 1
                    error("events")
                },
                contactService = {
                    dependencyReads += 1
                    error("contacts")
                },
                discoveredNodeStore = { null },
                radioId = { error("radio") },
                isRadioConnected = {
                    dependencyReads += 1
                    error("connected")
                },
                errorText = { NODE_DISCOVERY_LOCALIZED_ERROR },
                notConnectedMessage = { NODE_DISCOVERY_NOT_CONNECTED },
                scanFailedMessage = { NODE_DISCOVERY_SCAN_FAILED },
                unknownNodeLabel = { NODE_DISCOVERY_UNKNOWN_NODE },
            ),
        )

        vm.close()
        vm.scan(this)
        vm.addNode(hilltop())

        assertEquals(0, dependencyReads)
        assertFalse(vm.state.value.isScanning)
    }

    @Test
    fun aCancelledScanStopsWithoutAScanError() = runTest {
        val vm = scanningViewModel { _, _ -> throw CancellationException("superseded") }
        vm.scan(this)
        runCurrent()
        assertNull(vm.state.value.errorMessage)
        assertFalse(vm.state.value.isScanning)
        assertTrue(vm.state.value.hasScannedOnce)
    }

    @Test
    fun aSaveExceptionReportsTheAddFaultAndClearsTheSpinner() = runTest {
        NodeDiscoveryRadioFixture(
            onAddContact = { 0x05.toByte() },
        ).use { radio ->
            val vm = addingViewModel(radio)
            vm.addNode(hilltop())
            val error = vm.state.value.addError
            assertIs<AddContactError.ServiceMessage>(error)
            assertEquals(NODE_DISCOVERY_LOCALIZED_ERROR, error.message)
            assertNull(vm.state.value.addingPublicKeyHex)
            assertFalse(vm.state.value.isAdded(hilltop()))
            assertEquals(1, radio.addedContacts.size)
        }
    }

    @Test
    fun aCancelledSavePropagatesAndClearsTheSpinner() = runTest {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        NodeDiscoveryRadioFixture(
            onAddContact = {
                entered.complete(Unit)
                gate.await()
                null
            },
        ).use { radio ->
            val vm = addingViewModel(radio)
            var thrown: Throwable? = null
            val job = launch {
                try {
                    vm.addNode(hilltop())
                } catch (e: CancellationException) {
                    thrown = e
                    throw e
                }
            }
            runCurrent()
            withContext(Dispatchers.Default) {
                withTimeout(WAIT_TIMEOUT_MS) { entered.await() }
            }
            job.cancel(CancellationException("superseded"))
            job.join()
            val cancelled = assertIs<CancellationException>(thrown)
            assertEquals("superseded", cancelled.message)
            assertNull(vm.state.value.addError)
            assertNull(vm.state.value.addingPublicKeyHex)
            assertFalse(vm.state.value.isAdded(hilltop()))
        }
    }

    private fun scanningViewModel(sendDiscover: suspend (Int, Boolean) -> Long) = NodeDiscoveryViewModel(
        dependencies = NodeDiscoveryViewModel.Dependencies(
            sendDiscover = sendDiscover,
            events = { MutableSharedFlow<DiscoverResponse>().asSharedFlow() },
            contactService = { null },
            discoveredNodeStore = { null },
            radioId = { null },
            scanFailedMessage = { "scan fail" },
            errorText = { NODE_DISCOVERY_LOCALIZED_ERROR },
            notConnectedMessage = { NODE_DISCOVERY_NOT_CONNECTED },
            unknownNodeLabel = { NODE_DISCOVERY_UNKNOWN_NODE },
        ),
        scanDurationMs = 1_000L,
    )

    private fun addingViewModel(radio: NodeDiscoveryRadioFixture): NodeDiscoveryViewModel = NodeDiscoveryViewModel(
        dependencies = NodeDiscoveryViewModel.Dependencies(
            sendDiscover = { _, _ -> 1L },
            events = { null },
            contactService = { radio.contactService },
            discoveredNodeStore = { radio.discoveredNodeStore },
            radioId = { radio.radioId },
            isRadioConnected = { true },
            errorText = { NODE_DISCOVERY_LOCALIZED_ERROR },
            notConnectedMessage = { NODE_DISCOVERY_NOT_CONNECTED },
            scanFailedMessage = { NODE_DISCOVERY_SCAN_FAILED },
            unknownNodeLabel = { NODE_DISCOVERY_UNKNOWN_NODE },
        ),
        nowEpochSeconds = { NOW },
    )

    private fun hilltop() = NodeDiscoveryResult(
        name = "Hilltop",
        publicKey = ByteArray(32) { 0x11 },
        nodeType = ContactType.REPEATER.raw,
        snr = 9.0,
        snrIn = 4.0,
        rssi = -80,
        scanFilter = NodeDiscoveryFilter.REPEATERS,
        receivedAtEpochSeconds = NOW,
    )

    private companion object {
        const val NOW = 1_700_000_000L
        const val WAIT_TIMEOUT_MS = 5_000L
    }
}

private data class AddedContactWireFrame(val publicKey: ByteArray, val typeRawValue: Int)

private class NodeDiscoveryRadioFixture(onAddContact: suspend () -> Byte? = { null }) : AutoCloseable {
    private val linkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val addedContacts = CopyOnWriteArrayList<AddedContactWireFrame>()
    private val link = TestMeshLink(
        publicKey = RADIO_PK,
        nodeName = "DiscoveryRadio",
        manufacturerName = "DiscoveryRadio",
        firmwareVersionString = "1.10.0",
        maxChannels = 2,
    ).apply {
        commandInterceptor = { cmd, frame ->
            if (cmd == CMD_UPDATE_CONTACT) {
                val pk = frame.copyOfRange(1, 33)
                val typeRaw = frame[33].toInt() and 0xFF
                addedContacts += AddedContactWireFrame(publicKey = pk, typeRawValue = typeRaw)
                linkScope.launch {
                    val errorCode = onAddContact()
                    val reply = if (errorCode != null) {
                        byteArrayOf(TestMeshLink.RESP_ERR, errorCode)
                    } else {
                        byteArrayOf(TestMeshLink.RESP_OK)
                    }
                    pushFrame(reply)
                }
                emptyList()
            } else {
                null
            }
        }
    }
    private val runtime = TestRustRuntime(
        prefix = "mc1-node-discovery-",
        initialDevices = listOf(
            testDeviceDto(
                id = DEVICE_ID,
                radioID = RADIO_ID,
                publicKey = RADIO_PK,
                nodeName = "DiscoveryRadio",
                isActive = true,
            ),
        ),
    )
    private val manager = AndroidRadioTransport(
        scope = managerScope,
        links = meshLinkFactory(
            ble = { error("unexpected BLE") },
            wifi = { _, _, _ -> link },
        ),
        nowEpochSeconds = { 1_700_000_000.0 },
        rustHostProvider = runtime.hostProvider,
        rustBridgeProvider = runtime.bridgeProvider,
    )

    val radioId: Uuid = RADIO_ID
    val contactStore: ContactStore get() = runtime.contactStore
    val discoveredNodeStore: DiscoveredNodeStore get() = runtime.discoveredNodeStore
    val contactService: ContactService

    init {
        runBlocking { manager.connectWifi("127.0.0.1", 5000) }
        contactService = checkNotNull(manager.services?.contactService)
    }

    override fun close() {
        linkScope.cancel()
        managerScope.cancel()
        runtime.close()
    }

    private companion object {
        const val CMD_UPDATE_CONTACT = 0x09
        val RADIO_ID = Uuid.normalized("A0000000-0000-0000-0000-000000000099")
        val DEVICE_ID = Uuid.normalized("A0000000-0000-0000-0000-000000000098")
        val RADIO_PK = ByteArray(32) { 0x55 }
    }
}
