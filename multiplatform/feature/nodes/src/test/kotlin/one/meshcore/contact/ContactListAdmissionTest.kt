package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ui.ContactListScreenViewModel
import one.meshcore.contact.ui.admitIfAbsent
import one.meshcore.contact.ui.admitSelectedContact
import one.meshcore.contact.ui.deleteContact
import one.meshcore.contact.ui.toggleBlocked
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.DEFAULT_TEST_RADIO_ID
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import uniffi.mc1_app.ContactMutationAction
import uniffi.mc1_ffi.FfiRadioWrite
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import uniffi.mc1_ffi.PathInfo as RustPathInfo

@OptIn(ExperimentalCoroutinesApi::class)
class ContactListAdmissionTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun aSlowerLoadCannotDropAContactTheNewerLoadAlreadyShowed() = runBlocking {
        val alex = admissionContact(keyByte = 0x11, name = "Alex")
        val sam = admissionContact(keyByte = 0x22, name = "Sam")
        val firstFetch = CompletableDeferred<List<ContactDto>>()
        val firstEntered = CompletableDeferred<Unit>()
        var fetches = 0
        TestRustRuntime("mc1-admission-order-").use { runtime ->
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> {
                    fetches += 1
                    if (fetches == 1) {
                        firstEntered.complete(Unit)
                        return firstFetch.await()
                    }
                    return listOf(alex, sam)
                }
            }
            val vm = listViewModel(ContactService(store, now = { 0L }, engine = runtime.host))
            val slow = async { vm.load() }
            firstEntered.await()

            vm.load()
            assertEquals(setOf(alex.id, sam.id), vm.listState.value.contacts.map { it.id }.toSet())

            firstFetch.complete(listOf(alex))
            slow.await()
            assertEquals(setOf(alex.id, sam.id), vm.listState.value.contacts.map { it.id }.toSet())
        }
    }

    @Test
    fun admitIfAbsentKeepsAContactTheFetchDoesNotIncludeYet() = runBlocking {
        val alex = admissionContact(keyByte = 0x11, name = "Alex")
        val sam = admissionContact(keyByte = 0x22, name = "Sam")
        TestRustRuntime("mc1-admission-keep-").use { runtime ->
            runtime.seedContacts(alex)
            val vm = listViewModel(ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host))
            vm.load()
            vm.admitIfAbsent(sam)

            vm.load()
            assertEquals(setOf(alex.id, sam.id), vm.listState.value.contacts.map { it.id }.toSet())

            runtime.seedContacts(sam)
            vm.load()
            assertEquals(1, vm.listState.value.contacts.count { it.id == sam.id })
        }
    }

    @Test
    fun admitIfAbsentDoesNotPinAContactTheListAlreadyShows() = runBlocking {
        val alex = admissionContact(keyByte = 0x11, name = "Alex")
        TestRustRuntime("mc1-admission-nopin-").use { runtime ->
            runtime.seedContacts(alex)
            val vm = listViewModel(ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host))
            vm.load()
            vm.admitIfAbsent(alex)

            runtime.contactStore.deleteContact(alex.id)
            vm.load()
            assertTrue(vm.listState.value.contacts.isEmpty())
        }
    }

    @Test
    fun admitIfAbsentDoesNotPinANewIdForAListedPublicKey() = runBlocking {
        val alex = admissionContact(keyByte = 0x11, name = "Alex")
        val sameNode = admissionContact(keyByte = 0x11, name = "Sam")
        TestRustRuntime("mc1-admission-samekey-").use { runtime ->
            runtime.seedContacts(alex)
            val vm = listViewModel(ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host))
            vm.load()
            vm.admitIfAbsent(sameNode)

            assertEquals(listOf(alex.id), vm.listState.value.contacts.map { it.id })
            runtime.contactStore.deleteContact(alex.id)
            vm.load()
            assertTrue(vm.listState.value.contacts.isEmpty())
        }
    }

    @Test
    fun anAdmissionForOneRadioStaysOutOfAnotherRadioLoad() = runBlocking {
        val radioA = admissionRadio
        val radioB = Uuid.normalized("BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB")
        val pin = admissionContact(keyByte = 0x11, name = "Pin", radioID = radioA)
        var current = radioB
        TestRustRuntime("mc1-admission-radio-").use { runtime ->
            val service = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)
            val vm = listViewModel(service) { current }
            vm.admitIfAbsent(pin)

            vm.load()
            assertTrue(vm.listState.value.contacts.isEmpty())

            current = radioA
            vm.load()
            assertEquals(listOf(pin.id), vm.listState.value.contacts.map { it.id })
        }
    }

    @Test
    fun deleteDropsAnAdmissionSoTheNextLoadDoesNotRestoreIt() = runBlocking {
        val alex = admissionContact(keyByte = 0x11, name = "Alex")
        val sam = admissionContact(keyByte = 0x22, name = "Sam")
        TestRustRuntime("mc1-admission-del-").use { runtime ->
            runtime.seedContacts(alex)
            val vm = listViewModel(ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host))
            vm.load()
            vm.admitIfAbsent(sam)

            vm.deleteContact(sam)
            vm.load()
            assertEquals(listOf(alex.id), vm.listState.value.contacts.map { it.id })
        }
    }

    @Test
    fun admitSelectedContactLooksUpOnlyWhenAbsent() = runTest {
        val sam = admissionContact(keyByte = 0x22, name = "Sam")
        var admitted: ContactDto? = null
        admitSelectedContact(
            selectedId = sam.id.value.lowercase(),
            contacts = emptyList(),
            lookup = { id -> if (id == sam.id) sam else null },
            admit = { admitted = it },
        )
        assertEquals(sam.id, admitted?.id)

        var lookups = 0
        admitSelectedContact(
            selectedId = sam.id.value,
            contacts = listOf(sam),
            lookup = {
                lookups += 1
                sam
            },
            admit = { error("listed row") },
        )
        assertEquals(0, lookups)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ContactListBlockFaultTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun aCancelledBlockPropagates() = runBlocking {
        val cancelled = CancellationException("superseded")
        val contact = admissionContact(keyByte = 0x01, name = "Alice")
        val selfKey = ByteArray(32) { 0x55 }
        TestRustRuntime("mc1-block-cancel-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = admissionRadio, publicKey = selfKey)),
                contacts = listOf(contact),
            )
            runtime.connectLink(TestMeshLink(publicKey = selfKey, initialContacts = listOf(contact)))
            val failingBackend = object : ContactRadioBackend {
                override suspend fun activeRadioId(): Uuid? = admissionRadio
                override suspend fun applyRadioWrite(write: FfiRadioWrite) = error("unexpected")
                override suspend fun mutateContactReturning(
                    contactId: ByteArray,
                    action: ContactMutationAction,
                ): ContactDto? {
                    if (action is ContactMutationAction.SetBlocked && action.isBlocked) throw cancelled
                    return null
                }
                override suspend fun discoverContactPath(contactId: ByteArray, isBackground: Boolean): RustPathInfo =
                    error("unexpected")
                override suspend fun triggerFullSync(forceFullSync: Boolean) = Unit
            }
            val vm = listViewModel(ContactService(runtime.contactStore, now = { 0L }, backend = failingBackend))
            vm.load()

            val thrown = assertFailsWith<CancellationException> {
                vm.toggleBlocked(vm.listState.value.contacts.first())
            }

            assertEquals(cancelled.message, thrown.message)
            assertNull(vm.listState.value.error)
            assertFalse(vm.listState.value.contacts.first().isBlocked)
        }
    }

    @Test
    fun aBlockSaveExceptionReportsTheListError() = runBlocking {
        val contact = admissionContact(keyByte = 0x01, name = "Alice")
        val selfKey = ByteArray(32) { 0x55 }
        TestRustRuntime("mc1-block-err-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = admissionRadio, publicKey = selfKey)),
                contacts = listOf(contact),
            )
            runtime.connectLink(TestMeshLink(publicKey = selfKey, initialContacts = listOf(contact)))
            val failingBackend = object : ContactRadioBackend {
                override suspend fun activeRadioId(): Uuid? = admissionRadio
                override suspend fun applyRadioWrite(write: FfiRadioWrite) = error("unexpected")
                override suspend fun mutateContactReturning(
                    contactId: ByteArray,
                    action: ContactMutationAction,
                ): ContactDto? {
                    if (action is ContactMutationAction.SetBlocked && action.isBlocked) error("room down")
                    return null
                }
                override suspend fun discoverContactPath(contactId: ByteArray, isBackground: Boolean): RustPathInfo =
                    error("unexpected")
                override suspend fun triggerFullSync(forceFullSync: Boolean) = Unit
            }
            val vm = listViewModel(ContactService(runtime.contactStore, now = { 0L }, backend = failingBackend))
            vm.load()

            vm.toggleBlocked(vm.listState.value.contacts.first())

            assertIs<ContactListError.ServiceMessage>(vm.listState.value.error)
            assertFalse(vm.listState.value.contacts.first().isBlocked)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ContactListOrphanFaultTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun aCancelledOrphanDeletePropagatesAndKeepsTheRow() = runBlocking {
        val cancelled = CancellationException("superseded")
        val contact = admissionContact(keyByte = 0x01, name = "Alice")
        TestRustRuntime("mc1-orphan-cancel-").use { runtime ->
            runtime.seedContacts(contact)
            val failing = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = null
                override suspend fun deleteContact(id: Uuid) = throw cancelled
            }
            val vm = listViewModel(ContactService(failing, now = { 0L }, engine = runtime.host))
            vm.load()

            val thrown = assertFailsWith<CancellationException> {
                vm.deleteContact(vm.listState.value.contacts.first())
            }

            assertEquals(cancelled.message, thrown.message)
            assertNull(vm.listState.value.error)
            assertEquals(listOf("Alice"), vm.listState.value.contacts.map { it.name })
            assertTrue(contact.id !in vm.listState.value.deletingIds)
            assertTrue(contact.id !in vm.listState.value.pendingRemovalIds)
        }
    }
}

private val admissionRadio = DEFAULT_TEST_RADIO_ID

private fun admissionContact(keyByte: Int, name: String, radioID: Uuid = admissionRadio) = testContactDto(
    id = Uuid.random(),
    radioID = radioID,
    publicKey = ByteArray(32) { keyByte.toByte() },
    name = name,
    typeRawValue = ContactType.CHAT.raw,
)

private suspend fun TestRustRuntime.seedContacts(vararg contacts: ContactDto) {
    seedBackup(
        devices = listOf(testDeviceDto(radioID = admissionRadio)),
        contacts = contacts.toList(),
    )
}

private fun listViewModel(
    service: ContactService,
    radioId: () -> Uuid? = { admissionRadio },
): ContactListScreenViewModel = ContactListScreenViewModel(
    contactServiceProvider = { service },
    radioIdProvider = radioId,
    isConnectedProvider = { true },
    isReadyProvider = { true },
    errorText = { "Localized error" },
)
