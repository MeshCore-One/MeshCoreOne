package one.meshcore.chat.ui

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.chat.ChatFilter
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationListScreenViewModelSavedStateTest {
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
    fun filtersAndSearchQueriesRestoreAcrossSavedStateHandleRecreation() = runTest(testDispatcher) {
        val handle = SavedStateHandle()
        val firstVm = ConversationListScreenViewModel(savedStateHandle = handle)
        firstVm.setSearchText("repeaters")
        firstVm.setFilter(ChatFilter.CHANNELS)
        firstVm.setShowNewChat(true)
        firstVm.setNewChatSearchText("ada")

        val restoredVm = ConversationListScreenViewModel(savedStateHandle = handle)

        assertEquals("repeaters", restoredVm.state.value.searchText)
        assertEquals(ChatFilter.CHANNELS, restoredVm.state.value.filter)
        assertTrue(restoredVm.showNewChat.value)
        assertEquals("ada", restoredVm.newChatState.value.searchText)
    }
}
