package one.meshcore.contact

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ui.ContactListScreenViewModel
import one.meshcore.contact.ui.deleteContact
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.DEFAULT_TEST_RADIO_ID
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ContactRemovalCompletionTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun confirmedRemovalCallsBackAfterTheRowAndMaskUpdate() = runBlocking {
        val contact = removalContact()
        connectedRemovalFixture(contact).use { fx ->
            lateinit var vm: ContactListScreenViewModel
            val removed = mutableListOf<ContactDto>()
            vm = removalModel(fx.service, fx.radioId) {
                assertTrue(contact.id in vm.listState.value.pendingRemovalIds)
                assertTrue(vm.listState.value.contacts.none { row -> row.id == contact.id })
                removed += it
            }
            vm.load()
            vm.deleteContact(vm.listState.value.contacts.single())
            assertEquals(listOf(contact.id), removed.map { it.id })
            assertNull(fx.runtime.contactStore.fetchContact(contact.id))
        }
    }

    @Test
    fun anAlreadyForgottenContactCallsBackAfterLocalCleanup() = runBlocking {
        val contact = removalContact()
        TestRustRuntime("mc1-removal-orphan-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = contact.radioID, isActive = true)),
                contacts = listOf(contact),
            )
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = null
            }
            val service = ContactService(store, now = { 0L }, engine = runtime.host)
            val removed = mutableListOf<ContactDto>()
            val vm = removalModel(service, contact.radioID, removed::add)
            vm.load()
            vm.deleteContact(vm.listState.value.contacts.single())
            assertEquals(listOf(contact.id), removed.map { it.id })
            assertNull(runtime.contactStore.fetchContact(contact.id))
        }
    }

    @Test
    fun aFailedDeleteDoesNotCallBackOrHideTheRow() = runBlocking {
        val contact = removalContact()
        connectedRemovalFixture(
            contact = contact,
            onRemoveContact = { listOf(byteArrayOf(TestMeshLink.RESP_ERR, 0x05)) },
        ).use { fx ->
            var callbacks = 0
            val vm = removalModel(fx.service, fx.radioId) { callbacks += 1 }
            vm.load()
            val loaded = vm.listState.value.contacts.single()
            vm.deleteContact(loaded)
            assertEquals(0, callbacks)
            assertEquals(listOf(loaded), vm.listState.value.contacts)
            assertTrue(vm.listState.value.pendingRemovalIds.isEmpty())
        }
    }

    @Test
    fun aPausedCompletionCannotClearAReplacementRadio() = runBlocking {
        verifyStaleCompletion { state -> state.radio = Uuid.random() }
    }

    @Test
    fun aPausedCompletionCannotClearAReplacementService() = runBlocking {
        TestRustRuntime("mc1-removal-replacement-").use { replacement ->
            val replacementService = ContactService(replacement.contactStore, now = { 0L }, engine = replacement.host)
            verifyStaleCompletion { state -> state.service = replacementService }
        }
    }

    @Test
    fun aPausedCompletionCannotPublishAfterTheModelCloses() = runBlocking {
        verifyStaleCompletion { state -> state.model.close() }
    }

    @Test
    fun aNoncooperativeCanceledStoreCannotPublishCompletion() = runBlocking {
        val contact = removalContact()
        TestRustRuntime("mc1-removal-cancel-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = contact.radioID, isActive = true)),
                contacts = listOf(contact),
            )
            val entered = CompletableDeferred<Unit>()
            lateinit var continuation: Continuation<Unit>
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = null
                override suspend fun deleteContact(id: Uuid) {
                    suspendCoroutine {
                        continuation = it
                        entered.complete(Unit)
                    }
                    runtime.contactStore.deleteContact(id)
                }
            }
            val service = ContactService(store, now = { 0L }, engine = runtime.host)
            var callbacks = 0
            val vm = removalModel(service, contact.radioID) { callbacks += 1 }
            vm.load()
            val deletion = launch { vm.deleteContact(vm.listState.value.contacts.single()) }
            withTimeout(WAIT_TIMEOUT_MS) { entered.await() }
            deletion.cancel()
            continuation.resume(Unit)
            deletion.join()
            assertTrue(deletion.isCancelled)
            assertEquals(0, callbacks)
            assertTrue(vm.listState.value.pendingRemovalIds.isEmpty())
        }
    }

    private suspend fun verifyStaleCompletion(replace: (RemovalOwner) -> Unit) = coroutineScope {
        val contact = removalContact()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val asyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        lateinit var linkRef: TestMeshLink
        connectedRemovalFixture(
            contact = contact,
            onRemoveContact = {
                entered.complete(Unit)
                asyncScope.launch {
                    release.await()
                    linkRef.pushFrame(byteArrayOf(TestMeshLink.RESP_OK))
                }
                emptyList()
            },
        ).use { fx ->
            linkRef = fx.link
            val owner = RemovalOwner(fx.service, fx.radioId)
            var callbacks = 0
            owner.model = ContactListScreenViewModel(
                contactServiceProvider = { owner.service },
                radioIdProvider = { owner.radio },
                isConnectedProvider = { true },
                errorText = { "Localized error" },
                onContactRemoved = { callbacks += 1 },
            )
            owner.model.load()
            val deletion = launch { owner.model.deleteContact(owner.model.listState.value.contacts.single()) }
            withTimeout(WAIT_TIMEOUT_MS) { entered.await() }
            yield()
            assertFalse(deletion.isCompleted)
            replace(owner)
            release.complete(Unit)
            deletion.join()
            assertEquals(0, callbacks)
            assertTrue(owner.model.listState.value.pendingRemovalIds.isEmpty())
            asyncScope.cancel()
        }
    }

    private companion object {
        const val WAIT_TIMEOUT_MS = 5_000L
    }
}

private const val CMD_REMOVE_CONTACT = 0x0F

private class ConnectedRemovalFixture(
    val runtime: TestRustRuntime,
    val link: TestMeshLink,
    val radioId: Uuid,
    val service: ContactService,
) : AutoCloseable {
    override fun close() = runtime.close()
}

private suspend fun connectedRemovalFixture(
    contact: ContactDto,
    onRemoveContact: (suspend () -> List<ByteArray>?)? = null,
): ConnectedRemovalFixture {
    val radioPk = ByteArray(32) { 0x55 }
    val runtime = TestRustRuntime(
        prefix = "mc1-removal-",
        initialDevices = listOf(
            testDeviceDto(radioID = contact.radioID, publicKey = radioPk, nodeName = "TestRadio", isActive = true),
        ),
    )
    runtime.seedBackup(
        devices = listOf(
            testDeviceDto(radioID = contact.radioID, publicKey = radioPk, nodeName = "TestRadio", isActive = true),
        ),
        contacts = listOf(contact),
    )
    val link = TestMeshLink(publicKey = radioPk, initialContacts = listOf(contact)).apply {
        if (onRemoveContact != null) {
            commandInterceptor = { cmd, _ -> if (cmd == CMD_REMOVE_CONTACT) onRemoveContact() else null }
        }
    }
    val radioId = runtime.connectLink(link)
    val service = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)
    return ConnectedRemovalFixture(runtime, link, radioId, service)
}

private class RemovalOwner(var service: ContactService, var radio: Uuid) {
    lateinit var model: ContactListScreenViewModel
}

private fun removalContact() = testContactDto(
    id = Uuid.random(),
    radioID = DEFAULT_TEST_RADIO_ID,
    publicKey = ByteArray(32) { 0x01 },
    name = "Removed node",
)

private fun removalModel(service: ContactService, radio: Uuid, onRemoved: (ContactDto) -> Unit) =
    ContactListScreenViewModel(
        contactServiceProvider = { service },
        radioIdProvider = { radio },
        isConnectedProvider = { true },
        errorText = { "Localized error" },
        onContactRemoved = onRemoved,
    )
