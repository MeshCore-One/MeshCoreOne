package one.meshcore.contact.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import one.meshcore.contact.CONTACT_FLOOD_PATH_SENTINEL
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testDiscoveredNodeDto
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
            devices = listOf(testDeviceDto(radioID = radio, publicKey = devicePk, isActive = radio == RADIO_A)),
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
