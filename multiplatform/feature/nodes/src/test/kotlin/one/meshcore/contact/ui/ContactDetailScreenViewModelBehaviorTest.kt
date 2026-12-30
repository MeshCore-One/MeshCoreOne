package one.meshcore.contact.ui

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import one.meshcore.contact.ContactLocalFieldsPatch
import one.meshcore.contact.ContactPingResult
import one.meshcore.contact.FieldPatch
import one.meshcore.contact.VContactIdentity
import one.meshcore.contact.displayName
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.DEFAULT_TEST_RADIO_ID
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ContactDetailScreenViewModelBehaviorTest {
    private val testDispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun reloadAndListInvalidationsKeepContactInSync() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        runBlocking {
            val radioId = DEFAULT_TEST_RADIO_ID
            val contactId = Uuid.normalized("C0000000-0000-0000-0000-000000000010")
            TestRustRuntime("mc1-contact-detail-").use { runtime ->
                runtime.seedBackup(
                    devices = listOf(testDeviceDto(radioID = radioId)),
                    contacts = listOf(
                        testContactDto(
                            id = contactId,
                            radioID = radioId,
                            publicKey = ByteArray(32) { 0x10 },
                            name = "Alpha",
                        ),
                    ),
                )
                val store = runtime.contactStore
                val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                val vm = ContactDetailScreenViewModel(
                    contactId = contactId.value,
                    contactStoreProvider = { store },
                    radioIdProvider = { radioId },
                    listInvalidations = invalidations,
                    computeDispatcher = Dispatchers.Unconfined,
                )

                vm.reload()
                assertEquals("Alpha", vm.uiState.value.contact?.displayName)
                assertFalse(vm.uiState.value.loadFailed)

                store.updateContactLocalFields(
                    contactId,
                    ContactLocalFieldsPatch(nickname = FieldPatch.Set("Alpha-Updated")),
                )
                val invalidationJob = launch {
                    invalidations.collect {
                        vm.reload()
                    }
                }
                yield()
                invalidations.emit(Unit)
                withTimeout(WAIT_TIMEOUT_MS) {
                    while (vm.uiState.value.contact?.displayName != "Alpha-Updated") {
                        yield()
                    }
                }
                invalidationJob.cancel()

                assertEquals("Alpha-Updated", vm.uiState.value.contact?.displayName)
            }
        }
    }

    @Test
    fun savedStateHandleRestoresDialogsAndStatusStrings() = runTest(testDispatcher) {
        val handle = SavedStateHandle()
        val contactId = Uuid.normalized("C0000000-0000-0000-0000-000000000011")
        val firstVm = ContactDetailScreenViewModel(
            contactId = contactId.value,
            savedStateHandle = handle,
            computeDispatcher = testDispatcher,
        )
        firstVm.setShowBlockConfirm(true)
        firstVm.setShowDeleteConfirm(true)
        firstVm.setShowClearConfirm(true)
        firstVm.setShowFullMap(true)
        firstVm.setErrorMessage("Path expired")
        firstVm.setPathStatus("Direct")
        firstVm.setShareAdvertStatus("Sent")

        val restoredVm = ContactDetailScreenViewModel(
            contactId = contactId.value,
            savedStateHandle = handle,
            computeDispatcher = testDispatcher,
        )

        val state = restoredVm.uiState.value
        assertTrue(state.showBlockConfirm)
        assertTrue(state.showDeleteConfirm)
        assertTrue(state.showClearConfirm)
        assertTrue(state.showFullMap)
        assertEquals("Path expired", state.errorMessage)
        assertEquals("Direct", state.pathStatus)
        assertEquals("Sent", state.shareAdvertStatus)
    }

    @Test
    fun pingContactUpdatesPingResultAndClearsSpinner() = runTest(testDispatcher) {
        val contact = testContactDto(
            id = Uuid.normalized("C0000000-0000-0000-0000-000000000012"),
            radioID = DEFAULT_TEST_RADIO_ID,
            publicKey = ByteArray(32) { 0x12 },
            name = "Relay",
        )
        val expected = ContactPingResult.Success(latencyMs = 142, snrThere = 7.5, snrBack = 6.0)
        val vm = ContactDetailScreenViewModel(
            contactId = contact.id.value,
            pingHandler = { expected },
            computeDispatcher = testDispatcher,
        )

        vm.pingContact(contact)
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isPinging)
        assertEquals(expected, vm.uiState.value.pingResult)
    }

    @Test
    fun virtualLocalCliDisallowsDeleteAndBlockWhileKeepingNormalContactEnabled() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        runBlocking {
            val radioId = DEFAULT_TEST_RADIO_ID
            val selfKey = ByteArray(32) { 0x77 }
            val vKey = requireNotNull(VContactIdentity.publicKey(selfKey))
            val virtualId = Uuid.normalized("C0000000-0000-0000-0000-000000000020")
            val normalId = Uuid.normalized("C0000000-0000-0000-0000-000000000021")
            val virtualContact = testContactDto(
                id = virtualId,
                radioID = radioId,
                publicKey = vKey,
                name = "Local CLI",
                isVirtualLocalCli = true,
            )
            val normalContact = testContactDto(
                id = normalId,
                radioID = radioId,
                publicKey = ByteArray(32) { 0x21 },
                name = "Alice",
            )
            assertFalse(allowDeleteContact(null, virtualContact.publicKey, virtualContact.isVirtualLocalCli))
            assertTrue(allowDeleteContact(null, normalContact.publicKey, normalContact.isVirtualLocalCli))

            TestRustRuntime("mc1-contact-detail-vcli-").use { runtime ->
                runtime.seedBackup(
                    devices = listOf(testDeviceDto(radioID = radioId, publicKey = selfKey)),
                    contacts = listOf(virtualContact, normalContact),
                )
                assertTrue(checkNotNull(runtime.contactStore.fetchContact(virtualId)).isVirtualLocalCli)
                assertFalse(checkNotNull(runtime.contactStore.fetchContact(normalId)).isVirtualLocalCli)
                val errors = ContactDetailErrors(
                    servicesUnavailable = "unavailable",
                    avatarInvalidImage = "invalid",
                    shareUnavailable = "share-unavailable",
                    errorOccurred = "error",
                    contactErrorText = { it.message ?: "error" },
                )
                val virtualVm = ContactDetailScreenViewModel(
                    contactId = virtualId.value,
                    contactStoreProvider = { runtime.contactStore },
                    radioIdProvider = { radioId },
                    computeDispatcher = Dispatchers.Unconfined,
                )
                val normalVm = ContactDetailScreenViewModel(
                    contactId = normalId.value,
                    contactStoreProvider = { runtime.contactStore },
                    radioIdProvider = { radioId },
                    computeDispatcher = Dispatchers.Unconfined,
                )
                virtualVm.reload()
                normalVm.reload()

                assertFalse(virtualVm.uiState.value.allowDelete)
                assertTrue(virtualVm.uiState.value.isVContact)
                assertTrue(normalVm.uiState.value.allowDelete)
                assertFalse(normalVm.uiState.value.isVContact)

                var deletedCalled = false
                virtualVm.blockContact(virtualContact, errors)
                virtualVm.unblockContact(virtualContact, errors)
                virtualVm.deleteContact(virtualContact, errors) { deletedCalled = true }
                assertFalse(deletedCalled)
                assertFalse(checkNotNull(runtime.contactStore.fetchContact(virtualId)).isBlocked)
                assertEquals(null, virtualVm.uiState.value.errorMessage)
            }
        }
    }

    private companion object {
        const val WAIT_TIMEOUT_MS = 5_000L
    }
}
