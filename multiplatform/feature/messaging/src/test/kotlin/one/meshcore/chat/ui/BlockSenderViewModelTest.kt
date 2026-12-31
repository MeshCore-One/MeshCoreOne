package one.meshcore.chat.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import one.meshcore.backup.BlockedChannelSenderDto
import one.meshcore.backup.ContactDto
import one.meshcore.contact.BlockedChannelSenderService
import one.meshcore.contact.BlockedChannelSenderStore
import one.meshcore.contact.ChannelMessageDeleting
import one.meshcore.contact.ContactRadioBackend
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustBlockedChannelSenderStore
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.persistence.seedDevice
import one.meshcore.testing.testContactDto
import uniffi.mc1_app.ContactMutationAction
import uniffi.mc1_ffi.FfiRadioWrite
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import uniffi.mc1_ffi.PathInfo as RustPathInfo

class BlockSenderViewModelTest {
    private class Fixture(
        val runtime: TestRustRuntime,
        val deletedSenders: MutableList<Pair<String, Uuid>>,
        val blockedStore: RustBlockedChannelSenderStore,
        val senderService: BlockedChannelSenderService,
        val contactService: ContactService,
    ) : AutoCloseable {
        val contactStore: ContactStore get() = runtime.contactStore

        fun viewModel() = BlockSenderViewModel(
            contactServiceProvider = { contactService },
            blockedSenderServiceProvider = { senderService },
        )

        override fun close() = runtime.close()
    }

    private suspend fun openFixture(vararg contacts: ContactDto): Fixture {
        val runtime = TestRustRuntime(prefix = "mc1-block-sender-")
        val selfKey = ByteArray(32) { 0x7F }
        val device = seedDevice(ChatFixtures.RADIO, selfKey, emptyList())
        runtime.seedBackup(devices = listOf(device), contacts = contacts.toList())
        runtime.connectLink(TestMeshLink(publicKey = selfKey, initialContacts = contacts.toList()))
        val deleted = mutableListOf<Pair<String, Uuid>>()
        val blockedStore = RustBlockedChannelSenderStore(runtime.hostProvider)
        val senderService = BlockedChannelSenderService(
            store = blockedStore,
            channelMessageDeleter = ChannelMessageDeleting { name, radio ->
                deleted += name to radio
                blockedStore.deleteChannelMessagesFromSender(radio, name)
            },
            syncCoordinator = null,
            now = { CLOCK },
            newId = { ChatFixtures.freshUuid() },
        )
        val contactService = ContactService(runtime.contactStore, now = { CLOCK }, engine = runtime.host)
        return Fixture(runtime, deleted, blockedStore, senderService, contactService)
    }

    private fun seededContact(
        name: String,
        keyByte: Int,
        isBlocked: Boolean = false,
        typeRawValue: Int = ContactType.CHAT.raw,
    ): ContactDto = testContactDto(
        id = ChatFixtures.freshUuid(),
        radioID = ChatFixtures.RADIO,
        publicKey = ByteArray(32) { keyByte.toByte() },
        name = name,
        typeRawValue = typeRawValue,
        isBlocked = isBlocked,
    )

    @Test
    fun loadResolvesMatchingUnblockedContacts() = runBlocking {
        val alice = seededContact("Alice", keyByte = 1)
        val blockedAlice = seededContact("Alice", keyByte = 2, isBlocked = true)
        openFixture(alice, blockedAlice).use { f ->
            val vm = f.viewModel()

            vm.load(senderName = "alice", radioID = ChatFixtures.RADIO)

            assertEquals(listOf(alice.id), vm.state.value.matchingContacts.map { it.id })
            assertFalse(vm.state.value.isLoading)
        }
    }

    @Test
    fun replacementGraphAndDisconnectUpdateMatchesAndSelection() = runBlocking {
        val first = seededContact("Alice", keyByte = 1)
        val replacement = seededContact("Alice", keyByte = 2)
        openFixture(first).use { firstFixture ->
            openFixture(replacement).use { secondFixture ->
                var live: ContactService? = firstFixture.contactService
                val vm = BlockSenderViewModel(contactServiceProvider = { live })
                vm.load(senderName = "Alice", radioID = ChatFixtures.RADIO)
                vm.toggleContact(first.id)

                live = secondFixture.contactService
                vm.load(senderName = "Alice", radioID = ChatFixtures.RADIO)
                assertEquals(listOf(replacement.id), vm.state.value.matchingContacts.map { it.id })
                assertTrue(vm.state.value.selectedContactIDs.isEmpty())

                vm.toggleContact(replacement.id)
                live = null
                vm.load(senderName = "Alice", radioID = ChatFixtures.RADIO)
                assertTrue(vm.state.value.matchingContacts.isEmpty())
                assertTrue(vm.state.value.selectedContactIDs.isEmpty())
                assertFalse(vm.state.value.isLoading)
            }
        }
    }

    @Test
    fun blockAnywayBlocksTheNameSelectedContactsAndDeletesChannelMessages() = runBlocking {
        val alice = seededContact("Alice", keyByte = 1)
        openFixture(alice).use { f ->
            val vm = f.viewModel()
            vm.load(senderName = "Alice", radioID = ChatFixtures.RADIO)
            vm.toggleContact(alice.id)
            assertEquals(setOf(alice.id), vm.state.value.selectedContactIDs)

            vm.blockAnyway(senderName = "Alice", radioID = ChatFixtures.RADIO)

            assertEquals(listOf("Alice"), f.senderService.blockedSenders(ChatFixtures.RADIO).map { it.name })
            assertEquals(listOf("Alice" to ChatFixtures.RADIO), f.deletedSenders)
            assertTrue(f.contactStore.fetchContact(alice.id)?.isBlocked == true)
            assertTrue(vm.state.value.blockCompleted)
            assertFalse(vm.state.value.isBlocking)
        }
    }

    @Test
    fun blockAnywayWithoutBlockedSenderServiceDoesNotBlockContacts() = runBlocking {
        val alice = seededContact("Alice", keyByte = 1)
        openFixture(alice).use { f ->
            val vm = BlockSenderViewModel(contactServiceProvider = { f.contactService })
            vm.load(senderName = "Alice", radioID = ChatFixtures.RADIO)
            vm.toggleContact(alice.id)

            vm.blockAnyway(senderName = "Alice", radioID = ChatFixtures.RADIO)

            assertFalse(f.contactStore.fetchContact(alice.id)?.isBlocked == true)
            assertTrue(f.deletedSenders.isEmpty())
            assertTrue(vm.state.value.blockCompleted)
        }
    }

    @Test
    fun loadPersistFaultClearsSpinnerAndCancellationLeavesIt() = runBlocking {
        openFixture().use { f ->
            val failingStore = object : ContactStore by f.contactStore {
                override suspend fun fetchContacts(radioID: Uuid) = error("db locked")
            }
            val failVm = BlockSenderViewModel(
                contactServiceProvider = { ContactService(failingStore, { CLOCK }, f.runtime.host) },
            )
            failVm.load(senderName = "Alice", radioID = ChatFixtures.RADIO)
            assertFalse(failVm.state.value.isLoading)
            assertTrue(failVm.state.value.matchingContacts.isEmpty())

            val cancelStore = object : ContactStore by f.contactStore {
                override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> =
                    throw CancellationException("stopped")
            }
            val cancelVm = BlockSenderViewModel(
                contactServiceProvider = { ContactService(cancelStore, { CLOCK }, f.runtime.host) },
            )
            val cancelled = assertFailsWith<CancellationException> {
                cancelVm.load(senderName = "Alice", radioID = ChatFixtures.RADIO)
            }
            assertEquals("stopped", cancelled.message)
            assertTrue(cancelVm.state.value.isLoading)
            assertTrue(cancelVm.state.value.matchingContacts.isEmpty())
        }
    }

    @Test
    fun blockAnywayPersistFaultStillBlocksSelectedContacts() = runBlocking {
        val alice = seededContact("Alice", keyByte = 1)
        openFixture(alice).use { f ->
            val senderStore = object : BlockedChannelSenderStore by f.blockedStore {
                override suspend fun save(sender: BlockedChannelSenderDto) = error("db locked")
            }
            val senderService = BlockedChannelSenderService(
                store = senderStore,
                channelMessageDeleter = ChannelMessageDeleting { _, _ -> },
                syncCoordinator = null,
                now = { CLOCK },
                newId = { ChatFixtures.freshUuid() },
            )
            val vm = BlockSenderViewModel(
                contactServiceProvider = { f.contactService },
                blockedSenderServiceProvider = { senderService },
            )
            vm.toggleContact(ChatFixtures.freshUuid())
            vm.toggleContact(alice.id)

            vm.blockAnyway(senderName = "Spammer", radioID = ChatFixtures.RADIO)

            assertTrue(vm.state.value.blockCompleted)
            assertFalse(vm.state.value.isBlocking)
            assertTrue(f.contactStore.fetchContact(alice.id)?.isBlocked == true)
        }
    }

    @Test
    fun cancelledSenderOrContactBlockPropagatesAndDismissesWithoutPartialLeak() = runBlocking {
        val alice = seededContact("Alice", keyByte = 1)
        openFixture(alice).use { f ->
            val cancelSenderStore = object : BlockedChannelSenderStore by f.blockedStore {
                override suspend fun save(sender: BlockedChannelSenderDto) = throw CancellationException("stopped")
            }
            val cancelSenderService = BlockedChannelSenderService(
                store = cancelSenderStore,
                channelMessageDeleter = ChannelMessageDeleting { _, _ -> },
                syncCoordinator = null,
                now = { CLOCK },
                newId = { ChatFixtures.freshUuid() },
            )
            val vm1 = BlockSenderViewModel(
                contactServiceProvider = { f.contactService },
                blockedSenderServiceProvider = { cancelSenderService },
            )
            vm1.toggleContact(alice.id)
            assertEquals(
                "stopped",
                assertFailsWith<CancellationException> {
                    vm1.blockAnyway(senderName = "Spammer", radioID = ChatFixtures.RADIO)
                }.message,
            )
            assertTrue(vm1.state.value.blockCompleted)
            assertFalse(f.contactStore.fetchContact(alice.id)?.isBlocked == true)

            val cancelContactBackend = object : ContactRadioBackend {
                override suspend fun activeRadioId(): Uuid? = ChatFixtures.RADIO
                override suspend fun applyRadioWrite(write: FfiRadioWrite) = error("unexpected")
                override suspend fun mutateContactReturning(
                    contactId: ByteArray,
                    action: ContactMutationAction,
                ): ContactDto? = throw CancellationException("stopped")
                override suspend fun discoverContactPath(contactId: ByteArray, isBackground: Boolean): RustPathInfo =
                    error("unexpected")
                override suspend fun triggerFullSync(forceFullSync: Boolean) = Unit
            }
            val vm2 = BlockSenderViewModel(
                contactServiceProvider = { ContactService(f.contactStore, { CLOCK }, cancelContactBackend) },
                blockedSenderServiceProvider = { f.senderService },
            )
            vm2.toggleContact(alice.id)
            assertEquals(
                "stopped",
                assertFailsWith<CancellationException> {
                    vm2.blockAnyway(senderName = "Spammer", radioID = ChatFixtures.RADIO)
                }.message,
            )
            assertEquals(listOf("Spammer"), f.senderService.blockedSenders(ChatFixtures.RADIO).map { it.name })
            assertFalse(f.contactStore.fetchContact(alice.id)?.isBlocked == true)
            assertTrue(vm2.state.value.blockCompleted)
        }
    }

    private companion object {
        const val CLOCK = 1_700_000_000L
    }
}
