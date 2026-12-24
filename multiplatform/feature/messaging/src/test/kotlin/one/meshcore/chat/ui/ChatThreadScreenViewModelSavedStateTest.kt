package one.meshcore.chat.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.chat.ChatConstants
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatCoordinatorRegistry
import one.meshcore.chat.ChatDraftEditors
import one.meshcore.chat.DraftStore
import one.meshcore.chat.FakeChatThreadStore
import one.meshcore.model.Uuid
import one.meshcore.navigation.ChatRoute
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.ui.ChatDestination
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatThreadScreenViewModelSavedStateTest {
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
    fun updatedChatRouteRestoresAcrossSavedStateHandleRecreation() = runTest(testDispatcher) {
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
        val initialRoute = ChatRoute.Direct(contactId = "contact-1", displayTitle = "Alice")
        val updatedRoute = ChatRoute.Channel(channelId = "ch-7", displayTitle = "Ops")
        val handle = SavedStateHandle()

        val resolve: suspend (ChatRoute) -> ChatDestination? = { route ->
            when (route) {
                is ChatRoute.Direct -> ChatDestination(
                    conversationID = ChatConversationID.dm(
                        radioId,
                        Uuid.normalized("C0000000-0000-0000-0000-000000000001"),
                    ),
                    title = route.displayTitle ?: route.contactId,
                    contact = null,
                )
                is ChatRoute.Channel -> ChatDestination(
                    conversationID = ChatConversationID.channel(radioId, 7),
                    title = route.displayTitle ?: route.channelId,
                    contact = null,
                )
                is ChatRoute.Room -> null
            }
        }

        val firstVm = ChatThreadScreenViewModel(
            route = initialRoute,
            savedStateHandle = handle,
            resolveDestination = resolve,
        )
        advanceUntilIdle()
        assertEquals("Alice", firstVm.destination.value?.title)

        firstVm.updateRoute(updatedRoute)
        advanceUntilIdle()
        assertEquals("Ops", firstVm.destination.value?.title)

        val restoredVm = ChatThreadScreenViewModel(
            route = initialRoute,
            savedStateHandle = handle,
            resolveDestination = resolve,
        )
        advanceUntilIdle()

        assertEquals(ChatConversationID.channel(radioId, 7), restoredVm.destination.value?.conversationID)
        assertEquals("Ops", restoredVm.destination.value?.title)
    }

    @Test
    fun reconcileThreadSessionMountsLiveSessionWithNonNullStores() = runTest(testDispatcher) {
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000002")
        val route = ChatRoute.Channel(channelId = "ch-1", displayTitle = "General")
        val store = FakeChatThreadStore()
        val registry = ChatCoordinatorRegistry(store, backgroundScope, testDispatcher)
        val draftEditors = ChatDraftEditors(DraftStore.create(InMemoryPreferencesStore()), backgroundScope)
        val viewModelStore = ViewModelStore()
        val vm = ChatThreadScreenViewModel(
            route = route,
            savedStateHandle = SavedStateHandle(),
            resolveDestination = {
                ChatDestination(
                    conversationID = ChatConversationID.channel(radioId, 1),
                    title = "General",
                    contact = null,
                )
            },
            liveStores = ChatThreadLiveStores(
                registry = { id -> if (id == radioId) registry else null },
                store = { id -> if (id == radioId) store else null },
                draftEditors = { draftEditors },
            ),
        )
        viewModelStore.put("thread", vm)
        try {
            advanceUntilIdle()
            assertTrue(vm.hasLiveSession.value)
        } finally {
            viewModelStore.clear()
            advanceUntilIdle()
        }
    }

    @Test
    fun dmComposerUses158ByteLimit() = runTest(testDispatcher) {
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000003")
        val contactId = Uuid.normalized("C0000000-0000-0000-0000-000000000003")
        val route = ChatRoute.Direct(contactId = contactId.value, displayTitle = "Bob")
        val store = FakeChatThreadStore()
        val registry = ChatCoordinatorRegistry(store, backgroundScope, testDispatcher)
        val draftEditors = ChatDraftEditors(DraftStore.create(InMemoryPreferencesStore()), backgroundScope)
        val viewModelStore = ViewModelStore()
        val vm = ChatThreadScreenViewModel(
            route = route,
            savedStateHandle = SavedStateHandle(),
            resolveDestination = {
                ChatDestination(
                    conversationID = ChatConversationID.dm(radioId, contactId),
                    title = "Bob",
                    contact = null,
                )
            },
            liveStores = ChatThreadLiveStores(
                registry = { id -> if (id == radioId) registry else null },
                store = { id -> if (id == radioId) store else null },
                draftEditors = { draftEditors },
            ),
        )
        viewModelStore.put("dm-thread", vm)
        try {
            advanceUntilIdle()
            assertTrue(vm.hasLiveSession.value)
            assertEquals(158, vm.composerState.value.maxBytes)
            assertEquals(ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES, vm.composerState.value.maxBytes)

            vm.setComposerText("a".repeat(158))
            advanceUntilIdle()
            assertFalse(vm.composerState.value.isOverLimit)

            vm.setComposerText("a".repeat(159))
            advanceUntilIdle()
            assertTrue(vm.composerState.value.isOverLimit)
        } finally {
            viewModelStore.clear()
            advanceUntilIdle()
        }
    }

    @Test
    fun channelByteBudgetClampsOverlongMultiByteLocalNodeNameTo31Bytes() {
        val channelId = ChatConversationID.channel(Uuid.normalized("A0000000-0000-0000-0000-000000000001"), 0)

        val overlongAscii = "A".repeat(40)
        assertEquals(ChatConstants.MAX_USABLE_NAME_BYTES, composerSenderNameByteCount(overlongAscii))
        assertEquals(
            ChatConstants.MAX_CHANNEL_MESSAGE_TOTAL_LENGTH_BYTES - ChatConstants.MAX_USABLE_NAME_BYTES - 2,
            composerByteBudget(channelId, overlongAscii),
        )

        val overlongMultiByte = "あ".repeat(14)
        assertEquals(30, composerSenderNameByteCount(overlongMultiByte))
        assertEquals(
            ChatConstants.MAX_CHANNEL_MESSAGE_TOTAL_LENGTH_BYTES - 30 - 2,
            composerByteBudget(channelId, overlongMultiByte),
        )
    }
}
