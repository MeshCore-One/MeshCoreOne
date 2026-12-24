package one.meshcore.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.clearLastConnection
import one.meshcore.connection.persistLastConnection
import one.meshcore.contact.ui.ContactListScreenViewModel
import one.meshcore.contact.ui.toggleWatchlist
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.remotenode.testContact
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.rust.stores.RustRoomReadStore
import one.meshcore.testing.fixtures.cancelAndJoinBlocking
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testRoomSessionDto
import one.meshcore.ui.shouldAnnounceCachedData
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ActivePartitionTrackerTest {
    private val radio = Uuid.normalized("A0000000-0000-0000-0000-0000000000AA")
    private val otherRadio = Uuid.normalized("B0000000-0000-0000-0000-0000000000BB")
    private val deviceRow = Uuid.normalized("C0000000-0000-0000-0000-0000000000CC")

    private lateinit var runtime: TestRustRuntime
    private lateinit var scope: CoroutineScope
    private lateinit var prefs: InMemoryPreferencesStore

    private var liveRadio: Uuid? = null

    @BeforeTest
    fun setUp() {
        runtime = TestRustRuntime("active-partition-tracker-")
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        prefs = InMemoryPreferencesStore()
        liveRadio = null
    }

    @AfterTest
    fun tearDown() {
        scope.cancelAndJoinBlocking()
        runtime.close()
    }

    private fun tracker(
        fixtureRadioId: () -> Uuid? = { null },
        activeRadioIdFlow: MutableStateFlow<Uuid?>? = null,
    ): ActivePartitionTracker = ActivePartitionTracker(
        rustHostProvider = runtime.hostProvider,
        scope = scope,
        preferences = prefs,
        liveRadioId = { liveRadio },
        fixtureRadioId = fixtureRadioId,
        activeRadioIdFlow = activeRadioIdFlow,
    )

    private suspend fun seedStoredRows(radioId: Uuid) {
        runtime.seedBackup(
            devices = listOf(
                testDeviceDto(
                    id = deviceRow,
                    radioID = radioId,
                    publicKey = ByteArray(PUBLIC_KEY_BYTES) { 0x01 },
                    nodeName = "Radio",
                ),
            ),
            contacts = listOf(
                testContact(
                    radioID = radioId,
                    publicKey = ByteArray(PUBLIC_KEY_BYTES) { 0x0A },
                    type = ContactType.CHAT,
                    name = CHAT_CONTACT_NAME,
                ).copy(id = Uuid.normalized("D0000000-0000-0000-0000-000000000001")),
                testContact(
                    radioID = radioId,
                    publicKey = ByteArray(PUBLIC_KEY_BYTES) { 0x0B },
                    type = ContactType.REPEATER,
                    name = MAPPED_CONTACT_NAME,
                    latitude = MAPPED_LATITUDE,
                    longitude = MAPPED_LONGITUDE,
                ).copy(
                    id = Uuid.normalized("D0000000-0000-0000-0000-000000000002"),
                    lastMessageDate = NOW_EPOCH_SECONDS,
                    isMyNode = true,
                ),
                testContact(
                    radioID = radioId,
                    publicKey = ByteArray(PUBLIC_KEY_BYTES) { 0x0C },
                    type = ContactType.CHAT,
                    name = BLOCKED_CONTACT_NAME,
                ).copy(
                    id = Uuid.normalized("D0000000-0000-0000-0000-000000000003"),
                    isBlocked = true,
                ),
            ),
        )
    }

    private suspend fun persistLastConnection(radioId: Uuid) {
        prefs.persistLastConnection(deviceId = deviceRow, radioId = radioId, deviceName = "Radio", handle = "handle")
    }

    @Test
    fun disconnectedStatelessStoresReadTheLastConnectedRadiosRows() = runBlocking<Unit> {
        seedStoredRows(radio)
        persistLastConnection(radio)

        val partition = tracker()
        partition.refresh()

        assertEquals(radio, partition.currentRadioId())
        assertEquals(radio, partition.currentRadioId.value)

        val contactStore = runtime.contactStore
        val contacts = contactStore.fetchContacts(radio)
        assertEquals(3, contacts.size)
        assertTrue(contacts.any { it.name == CHAT_CONTACT_NAME })

        val mapped = assertNotNull(contacts.firstOrNull { it.name == MAPPED_CONTACT_NAME })
        assertEquals(MAPPED_LATITUDE, mapped.latitude)
        assertEquals(MAPPED_LONGITUDE, mapped.longitude)

        val listStore = RustConversationListStore(runtime.hostProvider)
        val conversations = listStore.fetchConversationContacts(radio)
        assertEquals(1, conversations.size)
        assertEquals(MAPPED_CONTACT_NAME, conversations.single().name)

        assertNotNull(partition.threadChatStore(radio))
        assertNotNull(partition.threadCoordinatorRegistry(radio))
        assertTrue(shouldAnnounceCachedData(RadioConnectionState.Disconnected.Idle, partition.currentRadioId() != null))
    }

    @Test
    fun firstRunWithNoPairedRadioStaysEmptyAndSilent() = runBlocking<Unit> {
        val partition = tracker()
        partition.refresh()

        assertNull(partition.currentRadioId())
        assertNull(partition.currentRadioId.value)
        assertFalse(
            shouldAnnounceCachedData(RadioConnectionState.Disconnected.Idle, partition.currentRadioId() != null),
        )
    }

    @Test
    fun resetAfterDataRestoreDropsThreadPartitionAndIncrementsGeneration() = runBlocking<Unit> {
        persistLastConnection(radio)
        val partition = tracker()
        partition.refresh()
        val first = partition.threadCoordinatorRegistry(radio)
        assertSame(first, partition.threadCoordinatorRegistry(radio))

        assertEquals(0, partition.dataRestoredGeneration.value)
        partition.resetAfterDataRestore()
        val afterRestore = partition.threadCoordinatorRegistry(radio)
        assertNotSame(first, afterRestore)
        assertEquals(radio, partition.currentRadioId())
        assertEquals(1, partition.dataRestoredGeneration.value)
    }

    @Test
    fun dropOfflinePartitionClearsCachedRadioAndRegistry() = runBlocking<Unit> {
        persistLastConnection(radio)
        val partition = tracker()
        partition.refresh()
        assertEquals(radio, partition.currentRadioId())
        val first = partition.threadCoordinatorRegistry(radio)

        prefs.clearLastConnection()
        partition.dropOfflinePartition()
        assertNull(partition.currentRadioId())
        assertNull(partition.currentRadioId.value)
        assertNotSame(first, partition.threadCoordinatorRegistry(radio))

        partition.refresh()
        assertNull(partition.currentRadioId())
    }

    @Test
    fun statelessStoresReadPartitionEvenAfterLastRadioIsForgotten() = runBlocking<Unit> {
        val roomSession = testRoomSessionDto(
            radioID = radio,
            publicKey = ByteArray(PUBLIC_KEY_BYTES) { 0x0D },
            name = "Ops Room",
        )
        seedStoredRows(radio)
        runtime.seedBackup(remoteNodeSessions = listOf(roomSession))
        persistLastConnection(radio)

        val partition = tracker()
        prefs.clearLastConnection()
        partition.refresh()
        assertNull(partition.currentRadioId())

        val contacts = runtime.contactStore.fetchContacts(radio)
        assertEquals(3, contacts.size)
        val roomStore = RustRoomReadStore(runtime.hostProvider)
        assertEquals(roomSession.id, roomStore.fetchSessionById(roomSession.id)?.id)
        assertEquals(roomSession.id, roomStore.fetchSessions(radio).single().id)
    }

    @Test
    fun threadCoordinatorRegistrySurvivesLiveReconnectAndRemintsOnRadioSwitch() = runBlocking<Unit> {
        persistLastConnection(radio)
        val partition = tracker()
        partition.refresh()
        val first = partition.threadCoordinatorRegistry(radio)
        assertSame(first, partition.threadCoordinatorRegistry(radio))

        liveRadio = radio
        assertEquals(radio, partition.currentRadioId())
        assertSame(first, partition.threadCoordinatorRegistry(radio))

        liveRadio = null
        assertSame(first, partition.threadCoordinatorRegistry(radio))

        persistLastConnection(otherRadio)
        partition.refresh()
        assertEquals(otherRadio, partition.currentRadioId())
        assertNotSame(first, partition.threadCoordinatorRegistry(otherRadio))
    }

    @Test
    fun demoFixturePartitionStillWinsOverPersistedRadio() = runBlocking<Unit> {
        seedStoredRows(radio)
        persistLastConnection(radio)

        var fixturesActive = false
        val partition = tracker(fixtureRadioId = { ScreenshotChatFixtures.RADIO_ID.takeIf { fixturesActive } })
        partition.refresh()
        assertEquals(radio, partition.currentRadioId())

        fixturesActive = true
        assertEquals(ScreenshotChatFixtures.RADIO_ID, partition.currentRadioId())
    }

    @Test
    fun offlineMyNodesRemovalWorksInContactListViewModelWithoutContactService() = runBlocking<Unit> {
        seedStoredRows(radio)
        val contactStore = runtime.contactStore
        val target = assertNotNull(contactStore.fetchContacts(radio).firstOrNull { it.isMyNode })
        val listVm = ContactListScreenViewModel(
            contactServiceProvider = { null },
            radioIdProvider = { radio },
            isConnectedProvider = { false },
            contactStoreProvider = { contactStore },
        )

        listVm.load()
        assertTrue(assertNotNull(listVm.listState.value.contacts.firstOrNull { it.id == target.id }).isMyNode)

        listVm.toggleWatchlist(target)
        val refreshed = assertNotNull(contactStore.fetchContact(target.id))
        assertFalse(refreshed.isMyNode)
    }

    private companion object {
        const val NOW_EPOCH_SECONDS: Double = 1_000.0
        const val PUBLIC_KEY_BYTES: Int = 32
        const val CHAT_CONTACT_NAME: String = "Alpha"
        const val MAPPED_CONTACT_NAME: String = "Bravo Ridge"
        const val BLOCKED_CONTACT_NAME: String = "Blocked Charlie"
        const val MAPPED_LATITUDE: Double = 47.6205
        const val MAPPED_LONGITUDE: Double = -122.3493
    }
}
