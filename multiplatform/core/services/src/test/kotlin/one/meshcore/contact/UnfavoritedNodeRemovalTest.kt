package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import uniffi.mc1_app.ContactMutationAction
import uniffi.mc1_app.OpError
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiRadioWrite
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import uniffi.mc1_ffi.PathInfo as RustPathInfo

class UnfavoritedNodeRemovalTest {
    private val selfKey = ByteArray(32) { 0x11 }

    private suspend fun removeNonFavorites(
        radioID: Uuid,
        service: ContactService,
        stillCurrent: suspend () -> Boolean = { true },
    ): StaleNodeRemovalResult = ContactStaleNodeRemover(
        radioID = radioID,
        contactStore = service.store,
        contactService = service,
        nowSeconds = { 0L },
        stillCurrent = stillCurrent,
    ).removeAllNonFavorites()

    private fun removedKeys(link: TestMeshLink): List<ByteArray> =
        link.sentFrames.filter { it.firstOrNull()?.toInt() == CMD_REMOVE_CONTACT }.map { it.copyOfRange(1, 33) }

    @Test
    fun countAndRemovePersistFaultsRethrow() = runTest {
        TestRustRuntime("mc1-unfav-fault-").use { runtime ->
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContacts(radioID: Uuid) = error("db locked")
            }
            val service = ContactService(store, now = { 0L }, engine = runtime.host)
            assertFailsWith<IllegalStateException> { unfavoritedNodeCount(RADIO_ID, service) }
            assertFailsWith<IllegalStateException> { removeNonFavorites(RADIO_ID, service) }
        }
    }

    @Test
    fun countAndRemoveBothExcludeVirtualLocalCliAndBlockRejectsIt() = runBlocking {
        val vKey = requireNotNull(VContactIdentity.publicKey(selfKey))
        val vNode = testContactDto(id = Uuid.random(), radioID = RADIO_ID, publicKey = vKey, name = "V")
        val alice = testContactDto(
            id = Uuid.random(),
            radioID = RADIO_ID,
            publicKey = ByteArray(32) { 0x22 },
            name = "Alice",
        )
        val link = TestMeshLink(publicKey = selfKey, initialContacts = listOf(vNode, alice))
        TestRustRuntime("mc1-unfav-v-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = selfKey)),
                contacts = listOf(vNode, alice),
            )
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(
                store = runtime.contactStore,
                now = { 0L },
                engine = runtime.host,
                edges = ContactServiceEdges(selfPublicKey = { selfKey }),
            )

            val fetchedV = assertNotNull(runtime.contactStore.fetchContact(activeRadio, vKey))
            assertTrue(fetchedV.isVirtualLocalCli)
            assertFailsWith<ContactServiceError.VirtualLocalCliNotAllowed> {
                service.updateContactPreferences(fetchedV.id, isBlocked = true)
            }

            assertEquals(1, unfavoritedNodeCount(activeRadio, service))
            val result = removeNonFavorites(activeRadio, service)

            assertEquals(StaleNodeRemovalResult(removed = 1, total = 1), result)
            assertTrue(removedKeys(link).single().contentEquals(alice.publicKey))
            assertNotNull(runtime.contactStore.fetchContact(activeRadio, vKey))
            assertEquals("V", runtime.contactStore.fetchContacts(activeRadio).single().name)
        }
    }

    @Test
    fun nodeFavoritedOrReplacedConnectionDuringRemovalStopsOrSkips() = runBlocking {
        val ada = testContactDto(
            id = Uuid.random(),
            radioID = RADIO_ID,
            publicKey = ByteArray(32) { 0x21 },
            name = "Ada",
        )
        val bea = testContactDto(
            id = Uuid.random(),
            radioID = RADIO_ID,
            publicKey = ByteArray(32) { 0x22 },
            name = "Bea",
        )
        val link = TestMeshLink(publicKey = selfKey, initialContacts = listOf(ada, bea))
        TestRustRuntime("mc1-unfav-mid-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = selfKey)),
                contacts = listOf(ada, bea),
            )
            val activeRadio = runtime.connectLink(link)
            link.commandInterceptor = { cmd, _ ->
                if (cmd == CMD_REMOVE_CONTACT) {
                    runtime.contactStore.updateContactLocalFields(
                        bea.id,
                        ContactLocalFieldsPatch(isFavorite = true),
                    )
                    listOf(byteArrayOf(TestMeshLink.RESP_OK))
                } else {
                    null
                }
            }
            val service = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)

            val result = removeNonFavorites(activeRadio, service)
            assertEquals(StaleNodeRemovalResult(removed = 1, total = 1), result)
            assertEquals(1, removedKeys(link).size)
            val kept = runtime.contactStore.fetchContacts(activeRadio).single()
            assertEquals("Bea", kept.name)
            assertTrue(kept.isFavorite)
        }

        val link2 = TestMeshLink(publicKey = selfKey, initialContacts = listOf(ada, bea))
        var current = true
        link2.commandInterceptor = { cmd, _ ->
            if (cmd == CMD_REMOVE_CONTACT) {
                current = false
                listOf(byteArrayOf(TestMeshLink.RESP_OK))
            } else {
                null
            }
        }
        TestRustRuntime("mc1-unfav-replaced-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = selfKey)),
                contacts = listOf(ada, bea),
            )
            val activeRadio = runtime.connectLink(link2)
            val service = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)
            val result = removeNonFavorites(activeRadio, service) { current }

            assertEquals(StaleNodeRemovalResult(removed = 1, total = 2, finished = false), result)
            assertEquals(1, runtime.contactStore.fetchContacts(activeRadio).size)
        }
    }

    @Test
    fun forgottenContactRemovedLocallyRadioFailureStopsAndCancellationPropagates() = runBlocking {
        val alice = testContactDto(
            id = Uuid.random(),
            radioID = RADIO_ID,
            publicKey = ByteArray(32) { 0x22 },
            name = "Alice",
        )
        val bob = testContactDto(
            id = Uuid.random(),
            radioID = RADIO_ID,
            publicKey = ByteArray(32) { 0x23 },
            name = "Bob",
        )
        var errorCode: Byte = ERR_NOT_FOUND
        val link = TestMeshLink(publicKey = selfKey, initialContacts = listOf(alice, bob)).apply {
            commandInterceptor = { cmd, _ ->
                if (cmd == CMD_REMOVE_CONTACT) listOf(byteArrayOf(TestMeshLink.RESP_ERR, errorCode)) else null
            }
        }
        TestRustRuntime("mc1-unfav-err-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = selfKey)),
                contacts = listOf(alice, bob),
            )
            val activeRadio = runtime.connectLink(link)
            var deletes = 0
            val flakyStore = object : ContactStore by runtime.contactStore {
                override suspend fun deleteContact(id: Uuid) {
                    deletes += 1
                    if (deletes == 1) error("disk full")
                    runtime.contactStore.deleteContact(id)
                }
            }
            val notFoundBackend = object : ContactRadioBackend {
                override suspend fun activeRadioId(): Uuid = activeRadio
                override suspend fun applyRadioWrite(write: FfiRadioWrite) = Unit
                override suspend fun mutateContactReturning(
                    contactId: ByteArray,
                    action: ContactMutationAction,
                ): ContactDto? = throw FfiException.Op(OpError.ContactNotFound)
                override suspend fun discoverContactPath(contactId: ByteArray, isBackground: Boolean): RustPathInfo =
                    error("unused")
                override suspend fun triggerFullSync(forceFullSync: Boolean) = Unit
            }
            val service = ContactService(flakyStore, now = { 0L }, backend = notFoundBackend)

            val localFallback = removeNonFavorites(activeRadio, service)
            assertEquals(StaleNodeRemovalResult(removed = 1, total = 2), localFallback)
            assertEquals(2, deletes)
            assertEquals(1, runtime.contactStore.fetchContacts(activeRadio).size)

            errorCode = 0x01
            val liveService = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)
            val stopped = removeNonFavorites(activeRadio, liveService)
            assertEquals(StaleNodeRemovalResult(removed = 0, total = 1, finished = false), stopped)
            assertEquals(1, runtime.contactStore.fetchContacts(activeRadio).size)

            errorCode = ERR_NOT_FOUND
            val cancelled = CancellationException("stopped")
            val cancelLocalStore = object : ContactStore by runtime.contactStore {
                override suspend fun deleteContact(id: Uuid): Unit = throw cancelled
            }
            assertEquals(
                cancelled.message,
                assertFailsWith<CancellationException> {
                    val cancelSvc = ContactService(cancelLocalStore, now = { 0L }, backend = notFoundBackend)
                    removeNonFavorites(activeRadio, cancelSvc)
                }.message,
            )

            val cancelRadioService = ContactService(
                store = runtime.contactStore,
                now = { 0L },
                backend = object : ContactRadioBackend {
                    override suspend fun activeRadioId(): Uuid = activeRadio
                    override suspend fun applyRadioWrite(write: FfiRadioWrite) = Unit
                    override suspend fun mutateContactReturning(
                        contactId: ByteArray,
                        action: ContactMutationAction,
                    ): ContactDto? = throw cancelled
                    override suspend fun discoverContactPath(
                        contactId: ByteArray,
                        isBackground: Boolean,
                    ): RustPathInfo = error("unused")
                    override suspend fun triggerFullSync(forceFullSync: Boolean) = Unit
                },
            )
            assertEquals(
                cancelled.message,
                assertFailsWith<CancellationException> { removeNonFavorites(activeRadio, cancelRadioService) }.message,
            )
        }
    }

    private companion object {
        val RADIO_ID: Uuid = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
        const val CMD_REMOVE_CONTACT = 0x0F
        const val ERR_NOT_FOUND: Byte = 0x02
    }
}
