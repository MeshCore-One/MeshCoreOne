package one.meshcore.contact.ui

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.ContactDto
import one.meshcore.contact.CONTACT_FLOOD_PATH_SENTINEL
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoverSegment
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.contact.NodeSortOrder
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.DEFAULT_TEST_RADIO_ID
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testDiscoveredNodeDto
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoveryViewModelStateTest {
    private val radio = DEFAULT_TEST_RADIO_ID

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(
        store: DiscoveredNodeStore? = null,
        contactService: ContactService? = null,
        sortOrderStore: InMemoryPreferencesStore? = null,
        listInvalidations: Flow<Unit> = emptyFlow(),
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
    ) = DiscoveryViewModel(
        savedStateHandle = savedStateHandle,
        storeProvider = { store },
        contactServiceProvider = { contactService },
        radioIdProvider = { radio },
        sortOrderStore = sortOrderStore,
        listInvalidations = listInvalidations,
    )

    private suspend fun TestRustRuntime.seedNode(keyByte: Int, name: String) {
        seedBackup(
            devices = listOf(testDeviceDto(radioID = radio)),
            discoveredNodes = listOf(
                testDiscoveredNodeDto(
                    radioID = radio,
                    publicKey = ByteArray(32) { keyByte.toByte() },
                    name = name,
                    typeRawValue = ContactType.CHAT.raw,
                    lastHeard = 1.0,
                ),
            ),
        )
    }

    @Test
    fun setSortOrderPersistsUnderDiscoversOwnKey() = runTest {
        val prefs = InMemoryPreferencesStore()
        val vm = viewModel(sortOrderStore = prefs)

        vm.setSortOrder(NodeSortOrder.HOPS)
        runCurrent()

        assertEquals(NodeSortOrder.HOPS, vm.state.value.sortOrder)
        assertEquals(NodeSortOrder.HOPS.raw, prefs.snapshot()[NodeSortOrder.DISCOVERY_SORT_ORDER_PREFERENCE_KEY])
        assertFalse(NodeSortOrder.SORT_ORDER_PREFERENCE_KEY in prefs.snapshot())
    }

    @Test
    fun localSortSegmentSearchAndErrorClearKeepRadioQuiet() = runTest {
        val prefs = InMemoryPreferencesStore()
        var reads = 0
        val vm = DiscoveryViewModel(
            storeProvider = { null.also { reads += 1 } },
            contactServiceProvider = { null.also { reads += 1 } },
            radioIdProvider = { radio },
            sortOrderStore = prefs,
        )
        vm.setSortOrder(NodeSortOrder.HOPS)
        vm.setSegment(DiscoverSegment.ALL)
        vm.setSegment(DiscoverSegment.REPEATERS)
        vm.setSearchText("")
        vm.setSearchText("pond")
        vm.clearError()
        runCurrent()

        assertEquals(0, reads)
        assertEquals(NodeSortOrder.HOPS, vm.state.value.sortOrder)
        assertEquals(DiscoverSegment.REPEATERS, vm.state.value.segment)
        assertEquals("pond", vm.state.value.searchText)
        assertEquals(
            mapOf(NodeSortOrder.DISCOVERY_SORT_ORDER_PREFERENCE_KEY to NodeSortOrder.HOPS.raw),
            prefs.snapshot(),
        )
    }

    @Test
    fun sortOrderRestoredFromPreferenceStoreOnConstruction() = runTest {
        val prefs = InMemoryPreferencesStore(
            mapOf(NodeSortOrder.DISCOVERY_SORT_ORDER_PREFERENCE_KEY to NodeSortOrder.NAME.raw),
        )
        val vm = viewModel(sortOrderStore = prefs)
        runCurrent()

        assertEquals(NodeSortOrder.NAME, vm.state.value.sortOrder)
    }

    @Test
    fun theNodesListSortOrderDoesNotRestoreIntoDiscover() = runTest {
        val prefs = InMemoryPreferencesStore(
            mapOf(NodeSortOrder.SORT_ORDER_PREFERENCE_KEY to NodeSortOrder.NAME.raw),
        )
        val vm = viewModel(sortOrderStore = prefs)
        runCurrent()

        assertEquals(NodeSortOrder.LAST_HEARD, vm.state.value.sortOrder)
    }

    @Test
    fun listInvalidationsRefreshTheAddedKeySet() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        runBlocking {
            TestRustRuntime("mc1-disc-added-").use { runtime ->
                runtime.seedNode(0x01, "Alpha")
                val service = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)
                val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                val vm = viewModel(
                    store = runtime.discoveredNodeStore,
                    contactService = service,
                    listInvalidations = invalidations,
                )
                try {
                    vm.load()
                    val node = vm.state.value.nodes.single()
                    assertFalse(vm.state.value.isAdded(node))

                    vm.bindListInvalidations()
                    runtime.seedBackup(
                        devices = listOf(testDeviceDto(radioID = radio)),
                        contacts = listOf(
                            testContactDto(radioID = radio, publicKey = ByteArray(32) { 0x01 }, name = "Alpha"),
                        ),
                    )
                    assertFalse(vm.state.value.isAdded(node))

                    invalidations.emit(Unit)
                    withTimeout(WAIT_TIMEOUT_MS) {
                        vm.state.first { it.isAdded(node) }
                    }
                    assertTrue(vm.state.value.isAdded(node))
                } finally {
                    vm.close()
                }
            }
        }
    }

    @Test
    fun listInvalidationsMoveToTheReplacementFlow() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        runBlocking {
            TestRustRuntime("mc1-disc-replace-").use { runtime ->
                runtime.seedNode(0x01, "Alpha")
                val original = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                val replacement = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                val vm = viewModel(store = runtime.discoveredNodeStore, listInvalidations = original)
                try {
                    vm.load()
                    vm.bindListInvalidations()
                    vm.bindListInvalidations(replacement)
                    runtime.seedNode(0x02, "Bravo")

                    original.emit(Unit)
                    assertEquals(listOf("Alpha"), vm.state.value.nodes.map { it.name })

                    replacement.emit(Unit)
                    withTimeout(WAIT_TIMEOUT_MS) {
                        vm.state.first { it.nodes.size == 2 }
                    }
                    assertEquals(listOf("Alpha", "Bravo"), vm.state.value.nodes.map { it.name }.sorted())
                } finally {
                    vm.close()
                }
            }
        }
    }

    @Test
    fun listInvalidationsRefreshTheNodeRows() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        runBlocking {
            TestRustRuntime("mc1-disc-rows-").use { runtime ->
                runtime.seedNode(0x01, "Alpha")
                val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                val vm = viewModel(store = runtime.discoveredNodeStore, listInvalidations = invalidations)
                try {
                    vm.load()
                    vm.bindListInvalidations()
                    assertEquals(1, vm.state.value.nodes.size)

                    runtime.seedNode(0x02, "Bravo")
                    invalidations.emit(Unit)
                    withTimeout(WAIT_TIMEOUT_MS) {
                        vm.state.first { it.nodes.size == 2 }
                    }
                    assertEquals(2, vm.state.value.nodes.size)
                } finally {
                    vm.close()
                }
            }
        }
    }

    @Test
    fun closeStopsStoreAndInvalidationCollectors() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        runBlocking {
            TestRustRuntime("mc1-disc-close-").use { runtime ->
                runtime.seedNode(0x01, "Alpha")
                val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                val vm = viewModel(store = runtime.discoveredNodeStore, listInvalidations = invalidations)
                vm.load()
                vm.startObserving()
                vm.bindListInvalidations()
                assertEquals(1, vm.state.value.nodes.size)

                vm.close()
                runtime.seedNode(0x02, "Bravo")
                invalidations.emit(Unit)

                assertEquals(1, vm.state.value.nodes.size)
            }
        }
    }

    @Test
    fun persistFaultOnClearKeepsRowsAndSetsError() = runBlocking {
        TestRustRuntime("mc1-disc-clear-fault-").use { runtime ->
            runtime.seedNode(0x01, "Alpha")
            val store = object : DiscoveredNodeStore by runtime.discoveredNodeStore {
                override suspend fun clear(radioID: Uuid) {
                    error("room down")
                }
            }
            val vm = viewModel(store = store)
            vm.load()
            assertEquals(1, vm.state.value.nodes.size)

            vm.clearAll()

            assertEquals(1, vm.state.value.nodes.size)
            assertTrue(vm.state.value.loadFailed)
        }
    }

    @Test
    fun persistFaultOnDeleteKeepsRowAndSetsError() = runBlocking {
        TestRustRuntime("mc1-disc-delete-fault-").use { runtime ->
            runtime.seedNode(0x01, "Alpha")
            val store = object : DiscoveredNodeStore by runtime.discoveredNodeStore {
                override suspend fun remove(radioID: Uuid, publicKey: ByteArray) {
                    error("room down")
                }
            }
            val vm = viewModel(store = store)
            vm.load()
            val node = vm.state.value.nodes.single()

            vm.deleteNode(node)

            assertEquals(1, vm.state.value.nodes.size)
            assertTrue(vm.state.value.loadFailed)
        }
    }

    @Test
    fun aLoadFailureMarksLoadFailedAndLoaded() = runBlocking {
        TestRustRuntime("mc1-disc-load-fault-").use { runtime ->
            val store = object : DiscoveredNodeStore by runtime.discoveredNodeStore {
                override suspend fun list(radioID: Uuid) = error("radio down")
            }
            val vm = viewModel(store = store)
            vm.load()
            assertTrue(vm.state.value.loadFailed)
            assertTrue(vm.state.value.hasLoadedOnce)
        }
    }

    @Test
    fun searchSegmentSortAndClearConfirmRestoreAcrossSavedStateHandle() = runTest {
        val handle = SavedStateHandle()
        val firstVm = viewModel(savedStateHandle = handle)
        firstVm.setSearchText("valley")
        firstVm.setSegment(DiscoverSegment.SENSORS)
        firstVm.setSortOrder(NodeSortOrder.HOPS)
        firstVm.setShowClearConfirm(true)

        val restoredVm = viewModel(savedStateHandle = handle)
        runCurrent()

        assertEquals("valley", restoredVm.state.value.searchText)
        assertEquals(DiscoverSegment.SENSORS, restoredVm.state.value.segment)
        assertEquals(NodeSortOrder.HOPS, restoredVm.state.value.sortOrder)
        assertTrue(restoredVm.showClearConfirm.value)
    }

    @Test
    fun startObservingKeepsAddedPublicKeyHexesInSyncWithContactStore() = runTest {
        val keyA = ByteArray(32) { 0x0A }
        val keyB = ByteArray(32) { 0x0B }
        TestRustRuntime("mc1-disc-added-keys-").use { runtime ->
            runtime.seedNode(0x0A, "A")
            runtime.seedNode(0x0B, "B")
            val seededNodes = runtime.discoveredNodeStore.list(radio)
            val nodes = MutableStateFlow(seededNodes)
            val contacts = MutableStateFlow(listOf(testContactDto(radioID = radio, publicKey = keyA, name = "A")))
            val nodeStore = object : DiscoveredNodeStore by runtime.discoveredNodeStore {
                override fun observeByRadio(radioID: Uuid): Flow<List<DiscoveredNodeRecord>> = nodes
                override suspend fun list(radioID: Uuid): List<DiscoveredNodeRecord> = nodes.value
            }
            val contactStore = object : ContactStore by runtime.contactStore {
                override fun observeContacts(radioID: Uuid): Flow<List<ContactDto>> = contacts
                override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> = contacts.value
            }
            val vm = DiscoveryViewModel(
                storeProvider = { nodeStore },
                contactStoreProvider = { contactStore },
                radioIdProvider = { radio },
            )
            vm.startObserving()
            runCurrent()
            assertEquals(setOf(keyA.toUppercaseHex()), vm.state.value.addedPublicKeyHexes)

            contacts.value = listOf(testContactDto(radioID = radio, publicKey = keyB, name = "B"))
            runCurrent()
            assertEquals(setOf(keyB.toUppercaseHex()), vm.state.value.addedPublicKeyHexes)

            contacts.value = emptyList()
            runCurrent()
            assertEquals(emptySet(), vm.state.value.addedPublicKeyHexes)
            vm.close()
        }
    }

    private companion object {
        const val WAIT_TIMEOUT_MS = 5_000L
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ContactDiscoveryListFixtureTest {
    private lateinit var runtime: TestRustRuntime
    private val store: DiscoveredNodeStore get() = runtime.discoveredNodeStore
    private var contactServiceReads: Int = 0

    @OptIn(ExperimentalCoroutinesApi::class)
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        runtime = TestRustRuntime("mc1-discovery-list-")
        contactServiceReads = 0
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @AfterTest
    fun tearDown() {
        runtime.close()
        Dispatchers.resetMain()
    }

    @Test
    fun radioAAdvertStaysOffRadioBAndDoesNotPromote() = runBlocking {
        seedNode(RADIO_A, HILLTOP, SHARED_KEY)
        val onA = listView(RADIO_A)
        try {
            onA.load()
            assertEquals(listOf(HILLTOP), onA.state.value.nodes.map { it.name })
            assertRadioBShowsOnly(null)

            val readsBeforeAdd = contactServiceReads
            onA.addNode(onA.state.value.nodes.single())
            assertEquals(readsBeforeAdd, contactServiceReads)
            assertNull(onA.state.value.addError)
            assertTrue(onA.state.value.addedPublicKeyHexes.isEmpty())

            onA.startObserving()
            seedNode(RADIO_B, OTHER_RIDGE, SHARED_KEY)
            assertEquals(listOf(HILLTOP), onA.state.value.nodes.map { it.name })
            assertEquals(listOf(HILLTOP), store.list(RADIO_A).map { it.name })
            assertEquals(listOf(OTHER_RIDGE), store.list(RADIO_B).map { it.name })
            assertRadioBShowsOnly(OTHER_RIDGE)
        } finally {
            onA.close()
        }
    }

    @Test
    fun cancelledRadioObserverDoesNotPublishOrCrossRadios() = runBlocking {
        seedNode(RADIO_A, HILLTOP, SHARED_KEY)
        assertEquals(setOf(HILLTOP), radioNames(RADIO_A))
        seedNode(RADIO_A, IMPORTED_RIDGE, IMPORTED_KEY)
        assertEquals(setOf(HILLTOP, IMPORTED_RIDGE), radioNames(RADIO_A))

        val onB = listView(RADIO_B)
        onB.startObserving()
        assertTrue(onB.state.value.nodes.isEmpty())
        onB.close()
        assertEquals(setOf(HILLTOP, IMPORTED_RIDGE), store.list(RADIO_A).map { it.name }.toSet())
        assertTrue(store.list(RADIO_B).isEmpty())
        assertTrue(onB.state.value.nodes.isEmpty())

        val onA = listView(RADIO_A)
        try {
            onA.startObserving()
            val observedOnA = withTimeout(PUBLISH_WAIT_MS) {
                store.observeByRadio(RADIO_A).first { rows -> rows.size == 2 }
            }
            assertEquals(setOf(HILLTOP, IMPORTED_RIDGE), observedOnA.map { it.name }.toSet())
            withTimeout(PUBLISH_WAIT_MS) {
                onA.state.first { it.nodes.size == 2 }
            }
            assertEquals(setOf(HILLTOP, IMPORTED_RIDGE), onA.state.value.nodes.map { it.name }.toSet())
            assertTrue(onB.state.value.nodes.isEmpty())
        } finally {
            onA.close()
        }
    }

    private suspend fun seedNode(radio: Uuid, name: String, key: ByteArray) {
        val devicePk = ByteArray(PUBLIC_KEY_SIZE) { if (radio == RADIO_A) 0xA1.toByte() else 0xB2.toByte() }
        runtime.seedBackup(
            devices = listOf(testDeviceDto(radioID = radio, publicKey = devicePk)),
            discoveredNodes = listOf(
                testDiscoveredNodeDto(
                    radioID = radio,
                    publicKey = key,
                    name = name,
                    typeRawValue = ContactType.REPEATER.raw,
                    lastHeard = HEARD_AT.toDouble(),
                    lastAdvertTimestamp = HEARD_AT,
                    outPathLength = CONTACT_FLOOD_PATH_SENTINEL,
                ),
            ),
        )
        withTimeout(PUBLISH_WAIT_MS) {
            store.observeByRadio(radio).first { rows -> rows.any { it.name == name } }
        }
    }

    private fun listView(radio: Uuid): DiscoveryViewModel = DiscoveryViewModel(
        storeProvider = { store },
        contactServiceProvider = {
            contactServiceReads += 1
            null
        },
        radioIdProvider = { radio },
        isRadioConnectedProvider = { false },
        nowEpochSeconds = { HEARD_AT },
    )

    private suspend fun assertRadioBShowsOnly(name: String?) {
        val onB = listView(RADIO_B)
        try {
            onB.load()
            assertEquals(listOfNotNull(name), onB.state.value.nodes.map { it.name })
            onB.startObserving()
            if (name != null) {
                withTimeout(PUBLISH_WAIT_MS) {
                    onB.state.first { it.nodes.any { node -> node.name == name } }
                }
            }
            assertEquals(listOfNotNull(name), onB.state.value.nodes.map { it.name })
        } finally {
            onB.close()
        }
    }

    private suspend fun radioNames(radio: Uuid): Set<String> = store.list(radio).map { it.name }.toSet()

    private companion object {
        const val PUBLIC_KEY_SIZE = 32
        const val HEARD_AT = 1_720_000_000L
        const val PUBLISH_WAIT_MS = 5_000L
        const val HILLTOP = "Hilltop"
        const val OTHER_RIDGE = "Other Ridge"
        const val IMPORTED_RIDGE = "Imported Ridge"
        val RADIO_A: Uuid = Uuid.normalized("A0000000-0000-0000-0000-0000000000A1")
        val RADIO_B: Uuid = Uuid.normalized("B0000000-0000-0000-0000-0000000000B2")
        val SHARED_KEY: ByteArray = ByteArray(PUBLIC_KEY_SIZE) { 0x11 }
        val IMPORTED_KEY: ByteArray = ByteArray(PUBLIC_KEY_SIZE) { 0x22 }
    }
}
