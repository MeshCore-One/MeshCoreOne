package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import uniffi.mc1_app.ContactMutationAction
import uniffi.mc1_ffi.FfiRadioWrite
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import uniffi.mc1_ffi.PathInfo as RustPathInfo

class AddContactControllerTest {
    private val key = ByteArray(32) { 0x01 }
    private val keyHex = key.toUppercaseHex().lowercase()

    private data class ControllerOptions(
        val isRadioConnected: Boolean? = null,
        val maxContacts: Int? = MAX_CONTACTS,
        val errorText: (Throwable) -> String = { LOCALIZED_ERROR },
    )

    private fun controller(
        service: ContactService? = null,
        contactStore: ContactStore? = service?.store,
        radioId: Uuid? = RADIO_ID,
        options: ControllerOptions = ControllerOptions(),
    ): AddContactController {
        val connected = options.isRadioConnected ?: (service != null && radioId != null)
        return AddContactController(
            AddContactController.Dependencies(
                contactService = { service },
                contactStore = { contactStore },
                radioId = { radioId },
                isRadioConnected = { connected },
                maxContacts = { options.maxContacts },
                now = { NOW_SECONDS },
                errorText = options.errorText,
            ),
        )
    }

    @Test
    fun name_is_truncated_to_the_usable_byte_budget_as_it_is_typed() {
        val controller = controller()
        controller.setName("A".repeat(MAX_USABLE_NAME_BYTES + 9))
        assertEquals(MAX_USABLE_NAME_BYTES, controller.state.value.name.length)
    }

    @Test
    fun localDraftEditsKeepRadioQuiet() {
        var reads = 0
        val uri = ContactService.exportContactURI("Node A", key, ContactType.ROOM)
        val controller = AddContactController(
            AddContactController.Dependencies(
                contactService = { error("service".also { reads += 1 }) },
                radioId = { error("radio".also { reads += 1 }) },
                isRadioConnected = { error("connected".also { reads += 1 }) },
                now = { error("clock".also { reads += 1 }) },
                errorText = { LOCALIZED_ERROR },
            ),
        )
        controller.setName("Node A")
        controller.setPublicKeyHex("ab")
        controller.pasteUrl(uri)
        controller.setType(ContactType.REPEATER)

        assertEquals(0, reads)
        assertEquals("Node A", controller.state.value.name)
        assertEquals(keyHex, controller.state.value.publicKeyHex)
        assertEquals(ContactType.REPEATER, controller.state.value.type)
    }

    @Test
    fun public_key_field_strips_grouped_and_unicode_digits() {
        val controller = controller()
        val grouped = keyHex.chunked(2).joinToString(":")
        controller.setPublicKeyHex(grouped)
        assertEquals(keyHex, controller.state.value.publicKeyHex)
        assertTrue(controller.state.value.isValidPublicKey)

        controller.setPublicKeyHex("A\u0661")
        assertEquals("a", controller.state.value.publicKeyHex)
        assertFalse(controller.state.value.isValidPublicKey)
    }

    @Test
    fun public_key_validity_tracks_the_normalized_hex_length() {
        val controller = controller()
        controller.setPublicKeyHex("00 11 gg")
        assertFalse(controller.state.value.isValidPublicKey)
        controller.setPublicKeyHex(keyHex)
        assertTrue(controller.state.value.isValidPublicKey)
        assertEquals(PUBLIC_KEY_HEX_LENGTH, controller.state.value.normalizedPublicKeyHex.length)
    }

    @Test
    fun can_add_requires_a_name_a_full_key_and_no_submit_in_flight() {
        val controller = controller()
        assertFalse(controller.state.value.canAdd)
        controller.setName("Node A")
        controller.setPublicKeyHex(keyHex)
        assertTrue(controller.state.value.canAdd)
    }

    @Test
    fun pasting_a_valid_uri_prefills_the_form() {
        val controller = controller()
        val uri = ContactService.exportContactURI("Node A", key, ContactType.ROOM)
        controller.pasteUrl(uri)
        val state = controller.state.value
        assertEquals("Node A", state.name)
        assertEquals(keyHex, state.publicKeyHex)
        assertEquals(ContactType.ROOM, state.type)
        assertFalse(state.pasteFailed)
    }

    @Test
    fun pasting_an_invalid_uri_flags_the_inline_error() {
        val controller = controller()
        controller.pasteUrl("not a meshcore url")
        assertTrue(controller.state.value.pasteFailed)
    }

    @Test
    fun add_builds_a_flood_frame_from_the_callers_radio_and_now() = runBlocking {
        val radioPk = ByteArray(32) { 0x51 }
        val link = TestMeshLink(publicKey = radioPk)
        TestRustRuntime("mc1-add-ctrl-").use { runtime ->
            runtime.seedBackup(devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = radioPk)))
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)
            val controller = controller(service = service, radioId = activeRadio)
            controller.setName("Node A")
            controller.setPublicKeyHex(keyHex)

            var addedId: Uuid? = null
            controller.add { addedId = it }

            assertTrue(addedId != null)
            assertTrue(link.sentFrames.any { it.firstOrNull()?.toInt() == CMD_ADD_UPDATE_CONTACT })
            val saved = runtime.contactStore.fetchContact(activeRadio, key)!!
            assertEquals("Node A", saved.name)
            assertEquals(ContactType.CHAT.raw, saved.typeRawValue)
            assertEquals(CONTACT_FLOOD_PATH_SENTINEL, saved.outPathLength)
            assertEquals(0, saved.flags)
            assertNull(controller.state.value.error)
        }
    }

    @Test
    fun add_without_a_connection_or_offline_reports_not_connected_and_clearError_stays_quiet() = runTest {
        val controller = controller(service = null, radioId = null)
        controller.setName("Node A")
        controller.setPublicKeyHex(keyHex)
        controller.add { }
        assertEquals(AddContactError.NotConnected, controller.state.value.error)

        controller.clearError()
        assertNull(controller.state.value.error)

        TestRustRuntime("mc1-add-offline-").use { runtime ->
            val service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)
            val offline = controller(
                service = service,
                radioId = RADIO_ID,
                options = ControllerOptions(isRadioConnected = false),
            )
            offline.setName("Node A")
            offline.setPublicKeyHex(keyHex)
            offline.add { }
            assertEquals(AddContactError.NotConnected, offline.state.value.error)
        }
    }

    @Test
    fun add_rejects_odd_and_short_keys() = runTest {
        TestRustRuntime("mc1-add-invalid-").use { runtime ->
            val service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)
            val controller = controller(service = service, radioId = RADIO_ID)
            controller.setName("Node A")

            controller.setPublicKeyHex("abc")
            var added = false
            controller.add { added = true }
            assertEquals(AddContactError.InvalidFormat, controller.state.value.error)
            assertFalse(added)
            assertFalse(controller.state.value.isSubmitting)

            controller.setPublicKeyHex("aa")
            controller.add { added = true }
            assertEquals(AddContactError.InvalidSize, controller.state.value.error)
            assertFalse(added)
            assertFalse(controller.state.value.isSubmitting)
        }
    }

    @Test
    fun add_maps_a_full_table_to_node_list_full_with_the_device_cap() = runBlocking {
        val radioPk = ByteArray(32) { 0x52 }
        val link = TestMeshLink(publicKey = radioPk).apply {
            commandInterceptor = { cmd, _ ->
                if (cmd == CMD_ADD_UPDATE_CONTACT) listOf(byteArrayOf(TestMeshLink.RESP_ERR, ERR_TABLE_FULL)) else null
            }
        }
        TestRustRuntime("mc1-add-full-").use { runtime ->
            runtime.seedBackup(devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = radioPk)))
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)
            val controller = controller(service = service, radioId = activeRadio)
            controller.setName("Node A")
            controller.setPublicKeyHex(keyHex)

            controller.add { }

            assertEquals(AddContactError.NodeListFull(MAX_CONTACTS), controller.state.value.error)
            assertFalse(controller.state.value.isSubmitting)
        }
    }

    @Test
    fun add_surfaces_a_transport_failure_with_localized_fallback_and_reenables_the_form() = runBlocking {
        val radioPk = ByteArray(32) { 0x53 }
        val link = TestMeshLink(publicKey = radioPk).apply {
            commandInterceptor = { cmd, _ ->
                if (cmd == CMD_ADD_UPDATE_CONTACT) listOf(byteArrayOf(TestMeshLink.RESP_ERR, 0x01)) else null
            }
        }
        TestRustRuntime("mc1-add-fail-").use { runtime ->
            runtime.seedBackup(devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = radioPk)))
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)
            val controller = controller(
                service = service,
                radioId = activeRadio,
                options = ControllerOptions(errorText = { "Ein Fehler ist aufgetreten" }),
            )
            controller.setName("Node A")
            controller.setPublicKeyHex(keyHex)

            controller.add { }

            assertEquals(AddContactError.ServiceMessage("Ein Fehler ist aufgetreten"), controller.state.value.error)
            assertFalse(controller.state.value.isSubmitting)
            assertTrue(controller.state.value.canAdd, "the form must be usable again after a failed submit")
        }
    }

    @Test
    fun aCancelledAddPropagatesWithoutReenablingTheForm() = runTest {
        val cancelled = CancellationException("superseded")
        TestRustRuntime("mc1-add-cancel-").use { runtime ->
            val service = ContactService(
                store = runtime.contactStore,
                now = { NOW_SECONDS },
                backend = object : ContactRadioBackend {
                    override suspend fun activeRadioId(): Uuid = RADIO_ID
                    override suspend fun applyRadioWrite(write: FfiRadioWrite): Unit = throw cancelled
                    override suspend fun mutateContactReturning(
                        contactId: ByteArray,
                        action: ContactMutationAction,
                    ): ContactDto? = null
                    override suspend fun discoverContactPath(
                        contactId: ByteArray,
                        isBackground: Boolean,
                    ): RustPathInfo = error("unused")
                    override suspend fun triggerFullSync(forceFullSync: Boolean) = Unit
                },
            )
            val controller = controller(service = service, radioId = RADIO_ID)
            controller.setName("Node A")
            controller.setPublicKeyHex(keyHex)
            var added = false

            val thrown = assertFailsWith<CancellationException> {
                controller.add { added = true }
            }

            assertEquals(cancelled.message, thrown.message)
            assertFalse(added)
            assertTrue(controller.state.value.isSubmitting)
            assertNull(controller.state.value.error)
        }
    }

    @Test
    fun resolvingExistingPublicKeySurfacesMatchAndAddGuardSkipsOverwrite() = runBlocking {
        val radioPk = ByteArray(32) { 0x54 }
        val existingId = Uuid.random()
        val existingKey = ByteArray(32) { 0x21 }
        val existingDto = testContactDto(
            id = existingId,
            radioID = RADIO_ID,
            publicKey = existingKey,
            name = "Saved Node",
            typeRawValue = ContactType.CHAT.raw,
        )
        val link = TestMeshLink(publicKey = radioPk, initialContacts = listOf(existingDto))
        TestRustRuntime("mc1-add-dup-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = radioPk)),
                contacts = listOf(existingDto),
            )
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)
            val controller = controller(service = service, contactStore = runtime.contactStore, radioId = activeRadio)

            val existingHex = existingKey.toUppercaseHex().lowercase()
            controller.setName("Duplicate Attempt")
            controller.setPublicKeyHex(existingHex)
            assertNull(controller.state.value.existingContact)

            controller.resolveExistingContact()
            assertEquals(existingId, controller.state.value.existingContact?.id)

            controller.setPublicKeyHex(keyHex)
            assertNull(controller.state.value.existingContact)

            controller.setPublicKeyHex(existingHex)
            var callbackId: Uuid? = null
            controller.add { callbackId = it }

            assertEquals(existingId, callbackId)
            assertEquals(existingId, controller.state.value.existingContact?.id)
            assertTrue(link.sentFrames.none { it.firstOrNull()?.toInt() == CMD_ADD_UPDATE_CONTACT })
            assertEquals("Saved Node", runtime.contactStore.fetchContact(existingId)?.name)
        }
    }

    private companion object {
        val RADIO_ID: Uuid = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
        const val NOW_SECONDS: Long = 1_700_000_000L
        const val MAX_CONTACTS = 100
        const val LOCALIZED_ERROR = "Localized error"
        const val CMD_ADD_UPDATE_CONTACT = 0x09
        const val ERR_TABLE_FULL: Byte = 0x03
    }
}
