package one.meshcore.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ui.ConversationListScreenViewModel
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.persistence.seedDevice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NewChatViewModelTest {
    private fun viewModel(service: ContactService?): ConversationListScreenViewModel = ConversationListScreenViewModel(
        contactService = { service },
        radioId = { if (service == null) null else ChatFixtures.RADIO },
    )

    private suspend fun TestScope.withContactRuntime(
        vararg contacts: ContactDto,
        block: suspend (TestRustRuntime, ContactService) -> Unit,
    ) {
        TestRustRuntime(
            prefix = "mc1-new-chat-",
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        ).use { runtime ->
            val uniqueKeyContacts = contacts.mapIndexed { idx, c ->
                c.copy(publicKey = ByteArray(32) { (idx + 1).toByte() })
            }
            val device = seedDevice(ChatFixtures.freshUuid(), ChatFixtures.RADIO, ByteArray(32) { 0x7F }, emptyList())
            runtime.seedBackup(devices = listOf(device), contacts = uniqueKeyContacts)
            block(runtime, ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host))
        }
    }

    @Test
    fun loadPopulatesEligibleContactsAndFiltersBySearch() = runTest {
        val chat = ChatFixtures.contact("Alice")
        val bob = ChatFixtures.contact("Bob")
        val repeater = ChatFixtures.contact("Repeater").copy(typeRawValue = ContactType.REPEATER.raw)
        val room = ChatFixtures.contact("Room").copy(typeRawValue = ContactType.ROOM.raw)
        val blocked = ChatFixtures.contact("Blocked", isBlocked = true)
        withContactRuntime(chat, bob, repeater, room, blocked) { _, service ->
            val vm = viewModel(service)
            vm.loadNewChatContacts()
            val state = vm.newChatState.value
            assertTrue(state.hasLoadedOnce)
            assertFalse(state.isLoading)
            assertEquals(setOf(chat.id, bob.id), vm.eligibleNewChatContacts(state).map { it.id }.toSet())

            vm.setNewChatSearchText("bo")
            assertEquals(listOf(bob.id), vm.eligibleNewChatContacts(vm.newChatState.value).map { it.id })
        }
    }

    @Test
    fun typingNewChatSearchKeepsRadioQuiet() {
        var reads = 0
        val vm = ConversationListScreenViewModel(
            contactService = { null.also { reads += 1 } },
            radioId = { null.also { reads += 1 } },
        )
        vm.setNewChatSearchText("")
        vm.setNewChatSearchText("quill")

        assertEquals(0, reads)
        assertEquals("quill", vm.newChatState.value.searchText)
        assertTrue(vm.eligibleNewChatContacts(vm.newChatState.value).isEmpty())
    }

    @Test
    fun replacementGraphAndDisconnectUpdatePickerWhileKeepingSearch() = runTest {
        val first = ChatFixtures.contact("Alice")
        val replacement = ChatFixtures.contact("Bob")
        withContactRuntime(first) { _, firstService ->
            withContactRuntime(replacement) { _, secondService ->
                var live: ContactService? = firstService
                val vm = ConversationListScreenViewModel(
                    contactService = { live },
                    radioId = { if (live == null) null else ChatFixtures.RADIO },
                )
                vm.loadNewChatContacts()
                vm.setNewChatSearchText("bo")

                live = secondService
                vm.loadNewChatContacts()
                assertEquals("bo", vm.newChatState.value.searchText)
                assertEquals(listOf(replacement.id), vm.eligibleNewChatContacts(vm.newChatState.value).map { it.id })

                live = null
                vm.loadNewChatContacts()
                assertTrue(vm.newChatState.value.contacts.isEmpty())
                assertTrue(vm.newChatState.value.hasLoadedOnce)
                assertFalse(vm.newChatState.value.isLoading)
            }
        }
    }

    @Test
    fun persistFaultClearsSpinnerAndCancellationPropagates() = runTest {
        withContactRuntime { runtime, _ ->
            val failStore = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContacts(radioID: Uuid) = error("db locked")
            }
            val failVm = viewModel(ContactService(failStore, now = { 0L }, engine = runtime.host))
            failVm.loadNewChatContacts()
            assertTrue(failVm.newChatState.value.hasLoadedOnce)
            assertFalse(failVm.newChatState.value.isLoading)
            assertTrue(failVm.newChatState.value.contacts.isEmpty())

            val cancelled = CancellationException("superseded")
            val cancelStore = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> = throw cancelled
            }
            val cancelVm = viewModel(ContactService(cancelStore, now = { 0L }, engine = runtime.host))
            val error = assertFailsWith<CancellationException> { cancelVm.loadNewChatContacts() }
            assertSame(cancelled, error)
            assertFalse(cancelVm.newChatState.value.hasLoadedOnce)
            assertTrue(cancelVm.newChatState.value.isLoading)
            assertTrue(cancelVm.newChatState.value.contacts.isEmpty())
        }
    }
}
