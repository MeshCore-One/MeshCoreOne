package one.meshcore.chat.pathdetail

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RepeaterContactsLoadTest {
    private val radioId = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")

    @Test
    fun loadContactsReturnsSavedRows() = runTest {
        val chat = testContactDto(
            id = Uuid.random(),
            radioID = radioId,
            publicKey = ByteArray(32) { 0x01 },
            name = "Alice",
        )
        val repeater = testContactDto(
            id = Uuid.random(),
            radioID = radioId,
            publicKey = ByteArray(32) { 0x02 },
            name = "R1",
            typeRawValue = ContactType.REPEATER.raw,
        )
        TestRustRuntime("mc1-rpt-load-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x10 })),
                contacts = listOf(chat, repeater),
            )
            val service = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)

            val contacts = loadContacts(service, radioId)
            val repeaters = loadRepeaterContacts(service, radioId)

            assertEquals(setOf("Alice", "R1"), contacts.map { it.name }.toSet())
            assertEquals(listOf("R1"), repeaters.map { it.name })
        }
    }

    @Test
    fun persistFaultReturnsEmptyListAndCancellationPropagates() = runTest {
        TestRustRuntime("mc1-rpt-fault-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            val failingStore = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContacts(radioID: Uuid) = error("db locked")
            }
            val failingService = ContactService(failingStore, now = { 0L }, engine = runtime.host)
            assertTrue(loadContacts(failingService, radioId).isEmpty())
            assertTrue(loadRepeaterContacts(failingService, radioId).isEmpty())

            val cancelled = CancellationException("stopped")
            val cancelStore = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> = throw cancelled
            }
            val cancelService = ContactService(cancelStore, now = { 0L }, engine = runtime.host)
            assertSame(cancelled, assertFailsWith<CancellationException> { loadContacts(cancelService, radioId) })
        }
    }

    @Test
    fun disconnectedReturnsEmptyList() = runTest {
        assertTrue(loadContacts(null as ContactService?, null).isEmpty())
        assertTrue(loadContacts(null as ContactStore?, null).isEmpty())
    }

    @Test
    fun loadDiscoveredRepeatersKeepsRepeatersOnly() = runTest {
        val repeater = DiscoveredNodeRecord(
            id = Uuid.random(),
            radioID = radioId,
            publicKey = ByteArray(32) { 0x11 },
            name = "R1",
            typeRawValue = ContactType.REPEATER.raw,
            lastHeardEpochSeconds = 1L,
        )
        val chat = repeater.copy(
            id = Uuid.random(),
            publicKey = ByteArray(32) { 0x22 },
            name = "Chat",
            typeRawValue = ContactType.CHAT.raw,
        )
        val loaded = loadDiscoveredRepeaters(radioId) { listOf(repeater, chat) }
        assertEquals(listOf("R1"), loaded.map { it.name })
    }

    @Test
    fun discoveredPersistFaultReturnsEmptyList() = runTest {
        val loaded = loadDiscoveredRepeaters(radioId) {
            error("db locked")
        }
        assertTrue(loaded.isEmpty())
    }

    @Test
    fun loadDiscoveredNodesKeepsAllTypes() = runTest {
        val chat = DiscoveredNodeRecord(
            id = Uuid.random(),
            radioID = radioId,
            publicKey = ByteArray(32) { 0x33 },
            name = "Chat",
            typeRawValue = ContactType.CHAT.raw,
            lastHeardEpochSeconds = 1L,
        )
        val loaded = loadDiscoveredNodes(radioId) { listOf(chat) }
        assertEquals(listOf("Chat"), loaded.map { it.name })
    }

    @Test
    fun discoveredNodesPersistFaultReturnsEmptyList() = runTest {
        val loaded = loadDiscoveredNodes(radioId) {
            error("db locked")
        }
        assertTrue(loaded.isEmpty())
    }

    @Test
    fun aCancelledDiscoveredNodeLoadPropagates() = runTest {
        val cancelled = CancellationException("stopped")
        val thrown = assertFailsWith<CancellationException> {
            loadDiscoveredNodes(radioId) { throw cancelled }
        }
        assertSame(cancelled, thrown)
    }

    @Test
    fun pathMessagePersistFaultReturnsNull() = runTest {
        val dto = loadMessageForPath { error("db locked") }
        assertNull(dto)
    }

    @Test
    fun aCancelledPathMessageLoadPropagates() = runTest {
        val cancelled = CancellationException("stopped")
        val thrown = assertFailsWith<CancellationException> {
            loadMessageForPath { throw cancelled }
        }
        assertSame(cancelled, thrown)
    }
}
