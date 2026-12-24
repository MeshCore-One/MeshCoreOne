package one.meshcore.contact.ui

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactStore
import one.meshcore.contact.NodeSegment
import one.meshcore.contact.NodeSortOrder
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testContactDto
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ContactListScreenViewModelSavedStateTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun filterSortAndAlertRestoreAndOverridePreferenceDefault() = runTest {
        val handle = SavedStateHandle()
        val initialStore = InMemoryPreferencesStore(
            mapOf(NodeSortOrder.SORT_ORDER_PREFERENCE_KEY to NodeSortOrder.NAME.raw),
        )
        val firstVm = ContactListScreenViewModel(
            savedStateHandle = handle,
            sortOrderStore = initialStore,
        )
        firstVm.setSearchText("beacon")
        firstVm.setSegment(NodeSegment.REPEATERS)
        firstVm.setSortOrder(NodeSortOrder.HOPS)
        firstVm.setShowLocationDeniedAlert(true)

        val freshDefaultStore = InMemoryPreferencesStore(
            mapOf(NodeSortOrder.SORT_ORDER_PREFERENCE_KEY to NodeSortOrder.LAST_HEARD.raw),
        )
        val restoredVm = ContactListScreenViewModel(
            savedStateHandle = handle,
            sortOrderStore = freshDefaultStore,
        )

        assertEquals("beacon", restoredVm.listState.value.searchText)
        assertEquals(NodeSegment.REPEATERS, restoredVm.listState.value.segment)
        assertEquals(NodeSortOrder.HOPS, restoredVm.listState.value.sortOrder)
        assertTrue(restoredVm.showLocationDeniedAlert.value)
    }

    @Test
    fun radioIdSwitchClearsStaleContactsAndPreservesFirstLoadFavorites() = runTest {
        val radioA = Uuid.normalized("00000000-0000-0000-0000-0000000000A1")
        val radioB = Uuid.normalized("00000000-0000-0000-0000-0000000000B2")
        var currentRadio: Uuid? = radioA
        val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val flows = mapOf(
            radioA to MutableStateFlow(listOf(testContactDto(radioID = radioA, name = "Alpha"))),
            radioB to MutableStateFlow(listOf(testContactDto(radioID = radioB, name = "Beta", isFavorite = true))),
        )
        TestRustRuntime("mc1-contact-radio-switch-").use { runtime ->
            val store = object : ContactStore by runtime.contactStore {
                override fun observeContacts(radioID: Uuid): Flow<List<ContactDto>> = flows.getValue(radioID)
                override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> = flows.getValue(radioID).value
            }
            val vm = ContactListScreenViewModel(
                radioIdProvider = { currentRadio },
                contactStoreProvider = { store },
                listInvalidations = invalidations,
            )
            val sub = backgroundScope.launch { vm.listState.collect {} }
            runCurrent()
            assertEquals(listOf("Alpha"), vm.listState.value.contacts.map { it.name })
            assertEquals(NodeSegment.CONTACTS, vm.listState.value.segment)

            currentRadio = radioB
            invalidations.tryEmit(Unit)
            runCurrent()
            assertEquals(listOf("Beta"), vm.listState.value.contacts.map { it.name })
            assertEquals(NodeSegment.FAVORITES, vm.listState.value.segment)
            sub.cancel()
            vm.close()
        }
    }
}
