package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.settings.DebugLogEntryDto
import one.meshcore.settings.DebugLogLevel
import one.meshcore.settings.PersistentLogger
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ContactServiceVContactTest {
    private val radioID = Uuid.normalized("A0000000-0000-0000-0000-000000000099")
    private val selfKey = ByteArray(32) { 0x11 }
    private val vKey = VContactIdentity.publicKey(selfKey)!!

    private fun vContactDto() = testContactDto(
        id = Uuid.normalized("B0000000-0000-0000-0000-000000000001"),
        radioID = radioID,
        publicKey = vKey,
        name = "V-Contact",
        typeRawValue = ContactType.CHAT.raw,
    )

    @Test
    fun removeContactIsBlockedForTheVContact() = runBlocking {
        val vContact = vContactDto()
        val link = TestMeshLink(publicKey = selfKey, initialContacts = listOf(vContact))
        TestRustRuntime("mc1-vcontact-remove-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioID, publicKey = selfKey)),
                contacts = listOf(vContact),
            )
            val activeRadio = runtime.connectLink(link)
            val recorded = mutableListOf<DebugLogEntryDto>()
            val service = ContactService(
                store = runtime.contactStore,
                now = { 1_700_000_000L },
                engine = runtime.host,
                edges = ContactServiceEdges(
                    selfPublicKey = { selfKey },
                    logger = PersistentLogger(
                        scope = kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher()),
                        category = "ContactService",
                        record = { recorded += it },
                    ),
                ),
            )
            service.removeContact(activeRadio, vKey)

            assertTrue(
                link.sentFrames.none { it.firstOrNull() == CMD_REMOVE_CONTACT },
                "no CMD_REMOVE is sent for the V-contact",
            )
            assertNotNull(runtime.contactStore.fetchContact(activeRadio, vKey), "the V-contact local row is preserved")
            val line = recorded.single { it.message == REMOVE_CONTACT_IGNORED_V_CONTACT }
            assertEquals(DebugLogLevel.INFO, line.level)
            assertEquals("ContactService", line.category)
        }
    }

    @Test
    fun removeLocalContactIsBlockedForTheVContact() = runTest(UnconfinedTestDispatcher()) {
        val vContact = vContactDto()
        TestRustRuntime("mc1-vcontact-local-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioID, publicKey = selfKey)),
                contacts = listOf(vContact),
            )
            var cleanupCalls = 0
            val cleanup = ContactCleanupHandling { _, _, _ -> cleanupCalls += 1 }
            val recorded = mutableListOf<DebugLogEntryDto>()
            val service = ContactService(
                store = runtime.contactStore,
                now = { 1_700_000_000L },
                engine = runtime.host,
                collaborators = ContactServiceCollaborators(cleanupCoordinator = cleanup),
                edges = ContactServiceEdges(
                    selfPublicKey = { selfKey },
                    logger = PersistentLogger(
                        scope = this,
                        category = "ContactService",
                        record = { recorded += it },
                    ),
                ),
            )
            service.removeLocalContact(vContact.id, vKey)

            assertNotNull(runtime.contactStore.fetchContact(radioID, vKey), "the V-contact local row is preserved")
            assertEquals(0, cleanupCalls, "no cleanup runs for the V-contact")
            val line = recorded.single { it.message == REMOVE_LOCAL_CONTACT_IGNORED_V_CONTACT }
            assertEquals(DebugLogLevel.INFO, line.level)
            assertEquals("ContactService", line.category)
        }
    }

    @Test
    fun removeContactStillWorksForAnOrdinaryContact() = runBlocking {
        val carolKey = ByteArray(32) { 0xCC.toByte() }
        val carol = testContactDto(
            id = Uuid.normalized("B0000000-0000-0000-0000-000000000002"),
            radioID = radioID,
            publicKey = carolKey,
            name = "Carol",
            typeRawValue = ContactType.CHAT.raw,
        )
        val link = TestMeshLink(publicKey = selfKey, initialContacts = listOf(carol))
        TestRustRuntime("mc1-vcontact-ordinary-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioID, publicKey = selfKey)),
                contacts = listOf(carol),
            )
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(
                store = runtime.contactStore,
                now = { 1_700_000_000L },
                engine = runtime.host,
                edges = ContactServiceEdges(selfPublicKey = { selfKey }),
            )
            service.removeContact(activeRadio, carolKey)

            assertTrue(
                link.sentFrames.any {
                    it.firstOrNull() == CMD_REMOVE_CONTACT && it.copyOfRange(1, 33).contentEquals(carolKey)
                },
                "ordinary remove sends CMD_REMOVE",
            )
            assertNull(runtime.contactStore.fetchContact(activeRadio, carolKey), "ordinary contact row is deleted")
        }
    }

    private companion object {
        const val CMD_REMOVE_CONTACT: Byte = 0x0F
    }
}

class RunContactSessionTest {
    @Test
    fun aCancelledContactCommandPropagates() = runTest {
        val cancelled = CancellationException("stopped")
        val thrown = assertFailsWith<CancellationException> {
            runContactSession(mapDeviceCode = null) { throw cancelled }
        }
        assertSame(cancelled, thrown)
    }

    @Test
    fun aContactCommandSuccessReturnsTheValue() = runTest {
        assertEquals("loaded", runContactSession(mapDeviceCode = null) { "loaded" })
    }

    @Test
    fun aTypedContactErrorIsRethrown() = runTest {
        val failure = ContactServiceError.NotConnected()
        val thrown = assertFailsWith<ContactServiceError.NotConnected> {
            runContactSession(mapDeviceCode = null) { throw failure }
        }
        assertSame(failure, thrown)
    }

    @Test
    fun aSessionFailureBecomesSessionError() = runTest {
        val failure = IllegalStateException("radio down")
        val thrown = assertFailsWith<ContactServiceError.SessionError> {
            runContactSession(mapDeviceCode = null) { throw failure }
        }
        assertSame(failure, thrown.cause)
    }

    @Test
    fun aMappedFirmwareCodeBecomesThatContactError() = runTest {
        val thrown = assertFailsWith<ContactServiceError.ContactNotFound> {
            runContactSession(
                mapDeviceCode = { code ->
                    if (code == FIRMWARE_NOT_FOUND) ContactServiceError.ContactNotFound() else null
                },
            ) { throw ContactDeviceException(FIRMWARE_NOT_FOUND) }
        }
        assertEquals("Contact not found on device", thrown.message)
    }

    @Test
    fun anUnmappedFirmwareCodeBecomesSessionError() = runTest {
        val failure = ContactDeviceException(FIRMWARE_NOT_FOUND)
        val thrown = assertFailsWith<ContactServiceError.SessionError> {
            runContactSession(mapDeviceCode = { null }) { throw failure }
        }
        assertSame(failure, thrown.cause)
    }

    @Test
    fun aSessionCommandLeavesAFirmwareCodeAsSessionError() = runTest {
        val failure = ContactDeviceException(FIRMWARE_NOT_FOUND)
        val thrown = assertFailsWith<ContactServiceError.SessionError> {
            runContactSession(mapDeviceCode = null) { throw failure }
        }
        assertSame(failure, thrown.cause)
    }
}

private const val FIRMWARE_NOT_FOUND = 2

class Utf8BytePrefixTest {
    @Test
    fun returns_the_whole_string_when_it_fits() {
        assertEquals("café", "café".utf8BytePrefix(5))
        assertEquals("abc", "abc".utf8BytePrefix(3))
    }

    @Test
    fun cap_inside_a_two_byte_character_truncates_to_the_previous_full_character() {
        assertEquals("caf", "café".utf8BytePrefix(4))
    }

    @Test
    fun cap_inside_a_three_byte_character_truncates_to_the_previous_full_character() {
        assertEquals("a", "a你".utf8BytePrefix(3))
        assertEquals("a", "a你".utf8BytePrefix(2))
        assertEquals("a", "a你".utf8BytePrefix(1))
    }

    @Test
    fun cap_on_a_character_boundary_keeps_the_completed_character() {
        assertEquals("café", "caféX".utf8BytePrefix(5))
    }

    @Test
    fun a_cap_that_splits_the_first_character_yields_empty() {
        assertEquals("", "你".utf8BytePrefix(2))
    }

    @Test
    fun zero_or_negative_caps_return_empty() {
        assertEquals("", "Hello".utf8BytePrefix(0))
        assertEquals("", "Hello".utf8BytePrefix(-1))
        assertEquals("", "".utf8BytePrefix(10))
    }

    @Test
    fun a_decomposed_accent_is_kept_or_dropped_as_one_character() {
        val acute = "e\u0301"
        assertEquals("", acute.utf8BytePrefix(1))
        assertEquals("", acute.utf8BytePrefix(2))
        assertEquals(acute, acute.utf8BytePrefix(3))
    }

    @Test
    fun a_flag_or_joined_family_is_not_split() {
        val flag = scalar(0x1F1FA) + scalar(0x1F1F8)
        val family = scalar(0x1F468) + "\u200D" + scalar(0x1F469) + "\u200D" + scalar(0x1F467)
        val fire = scalar(0x1F525)
        assertEquals("", flag.utf8BytePrefix(4))
        assertEquals(flag, flag.utf8BytePrefix(8))
        assertEquals("", family.utf8BytePrefix(4))
        assertEquals(family, family.utf8BytePrefix(family.encodeToByteArray().size))
        assertEquals(fire, (fire + fire).utf8BytePrefix(5))
    }

    private fun scalar(codePoint: Int): String {
        val value = codePoint - 0x10000
        val high = ((value shr 10) + 0xD800).toChar()
        val low = ((value and 0x3FF) + 0xDC00).toChar()
        return "$high$low"
    }
}
