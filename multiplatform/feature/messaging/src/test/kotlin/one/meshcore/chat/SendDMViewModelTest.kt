package one.meshcore.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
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
class SendDMViewModelTest {
    private fun viewModel(service: ContactService?): SendDMViewModel = SendDMViewModel(
        dependencies = SendDMViewModel.Dependencies(contactService = { service }),
    )

    private suspend fun TestScope.withContactRuntime(
        vararg contacts: ContactDto,
        block: suspend (TestRustRuntime, ContactService) -> Unit,
    ) {
        TestRustRuntime(
            prefix = "mc1-send-dm-",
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
    fun loadMatchesCaseInsensitivelyExcludesBlockedAndSurfacesAmbiguousMatches() = runTest {
        val alice1 = ChatFixtures.contact("Alice")
        val alice2 = ChatFixtures.contact("alice")
        val blocked = ChatFixtures.contact("Alice", isBlocked = true)
        val bob = ChatFixtures.contact("Bob")
        withContactRuntime(alice1, alice2, blocked, bob) { _, service ->
            val vm = viewModel(service)
            vm.load(senderName = "ALICE", radioID = ChatFixtures.RADIO)
            assertEquals(setOf(alice1.id, alice2.id), vm.state.value.matchingContacts.map { it.id }.toSet())
            assertFalse(vm.state.value.isLoading)

            vm.load(senderName = "Nobody", radioID = ChatFixtures.RADIO)
            assertTrue(vm.state.value.matchingContacts.isEmpty())
            assertFalse(vm.state.value.isLoading)
        }
    }

    @Test
    fun replacementGraphAndDisconnectUpdateMatches() = runTest {
        val first = ChatFixtures.contact("Alice")
        val replacement = ChatFixtures.contact("Alice")
        withContactRuntime(first) { _, firstService ->
            withContactRuntime(replacement) { _, secondService ->
                var live: ContactService? = firstService
                val vm = SendDMViewModel(SendDMViewModel.Dependencies(contactService = { live }))
                vm.load(senderName = "Alice", radioID = ChatFixtures.RADIO)
                assertEquals(listOf(first.id), vm.state.value.matchingContacts.map { it.id })

                live = secondService
                vm.load(senderName = "Alice", radioID = ChatFixtures.RADIO)
                assertEquals(listOf(replacement.id), vm.state.value.matchingContacts.map { it.id })

                live = null
                vm.load(senderName = "Alice", radioID = ChatFixtures.RADIO)
                assertTrue(vm.state.value.matchingContacts.isEmpty())
                assertFalse(vm.state.value.isLoading)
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
            failVm.load(senderName = "Alice", radioID = ChatFixtures.RADIO)
            assertTrue(failVm.state.value.matchingContacts.isEmpty())
            assertFalse(failVm.state.value.isLoading)

            val cancelled = CancellationException("superseded")
            val cancelStore = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> = throw cancelled
            }
            val cancelVm = viewModel(ContactService(cancelStore, now = { 0L }, engine = runtime.host))
            val thrown = assertFailsWith<CancellationException> {
                cancelVm.load(senderName = "Alice", radioID = ChatFixtures.RADIO)
            }
            assertSame(cancelled, thrown)
            assertTrue(cancelVm.state.value.matchingContacts.isEmpty())
            assertTrue(cancelVm.state.value.isLoading)
        }
    }
}
