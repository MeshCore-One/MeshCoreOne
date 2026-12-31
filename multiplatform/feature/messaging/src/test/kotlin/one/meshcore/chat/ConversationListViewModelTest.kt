package one.meshcore.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.chat.ui.ConversationListScreenViewModel
import one.meshcore.chat.ui.GlobalChatSearchController
import one.meshcore.chat.ui.clearChannelDeleteFailure
import one.meshcore.chat.ui.clearError
import one.meshcore.chat.ui.filteredOthers
import one.meshcore.chat.ui.reload
import one.meshcore.chat.ui.toggleMentionsOnly
import one.meshcore.model.ContactType
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.testing.chat.ChatFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationListViewModelTest {
    @Test
    fun reloadWithoutARadioClearsAPreviouslyLoadedSnapshot() = runTest {
        val backing = FakeConversationListStore().apply {
            contacts = listOf(ChatFixtures.contact(name = "Pat", lastMessageDate = 1_000.0))
        }
        var store: FakeConversationListStore? = backing
        var radio: Uuid? = ChatFixtures.RADIO
        val vm = ConversationListScreenViewModel(
            errorMessages = { ChatErrorMessages.developerEnglish() },
            store = { store },
            radioId = { radio },
        )
        vm.reload()
        assertEquals(listOf("Pat"), vm.state.value.snapshot.all.map { it.displayName })

        store = null
        radio = null
        vm.reload()

        assertTrue(vm.state.value.snapshot.all.isEmpty())
        assertTrue(vm.state.value.contacts.isEmpty())
        assertTrue(vm.state.value.previews.isEmpty())
        assertTrue(vm.state.value.hasLoadedOnce)
    }

    @Test
    fun reloadWhenDisconnectedMarksLoadedSoEmptyStateShowsNotSpinner() = runTest {
        val vm = ConversationListScreenViewModel(
            errorMessages = { ChatErrorMessages.developerEnglish() },
            store = { null },
            radioId = { null },
        )
        vm.reload()
        assertTrue(vm.state.value.hasLoadedOnce)
        assertTrue(vm.state.value.snapshot.all.isEmpty())
    }

    @Test
    fun localFiltersSearchAndErrorClearKeepRadioQuiet() = runTest {
        var reads = 0
        val vm = ConversationListScreenViewModel(
            errorMessages = { ChatErrorMessages.developerEnglish() },
            store = { null.also { reads += 1 } },
            radioId = { null.also { reads += 1 } },
            isReadyOverride = { false.also { reads += 1 } },
            channelService = { null.also { reads += 1 } },
        )
        vm.clearChannelDeleteFailure()
        vm.setFilter(ChatFilter.ALL)
        vm.setSearchText("")
        vm.setSearchText("harbor")
        vm.clearError()

        assertEquals(0, reads)
        assertEquals(ChatFilter.ALL, vm.state.value.filter)
        assertEquals("harbor", vm.state.value.searchText)
        assertNull(vm.state.value.errorMessage)
        assertNull(vm.state.value.channelDeleteFailure)
    }

    @Test
    fun reloadOrdersPinsFirstThenOthers() = runTest {
        val store = FakeConversationListStore().apply {
            contacts = listOf(
                ChatFixtures.contact(name = "NonFav", isPinned = false, lastMessageDate = 2_000.0),
                ChatFixtures.contact(name = "Fav", isPinned = true, lastMessageDate = 1_000.0),
            )
        }
        val vm = conversationListViewModel(store)
        vm.reload()

        assertEquals(listOf("Fav", "NonFav"), vm.state.value.snapshot.all.map { it.displayName })
        assertTrue(vm.state.value.hasLoadedOnce)
    }

    @Test
    fun pinsSortByLastMessageDateDescendingNullsLast() = runTest {
        val store = FakeConversationListStore().apply {
            contacts = listOf(
                ChatFixtures.contact(name = "Older", isPinned = true, lastMessageDate = 1_000.0),
                ChatFixtures.contact(name = "NoDate", isPinned = true, lastMessageDate = null),
                ChatFixtures.contact(name = "Newer", isPinned = true, lastMessageDate = 2_000.0),
            )
        }
        val vm = conversationListViewModel(store)
        vm.reload()

        assertEquals(listOf("Newer", "Older", "NoDate"), vm.state.value.snapshot.pinned.map { it.displayName })
    }

    @Test
    fun recomputeExcludesRepeaterBlockedAndKeepsSecretChannel() = runTest {
        val store = FakeConversationListStore().apply {
            contacts = listOf(
                ChatFixtures.contact(name = "Chat"),
                ChatFixtures.contact(name = "Repeater").copy(typeRawValue = ContactType.REPEATER.raw),
                ChatFixtures.contact(name = "Blocked", isBlocked = true),
            )
            channels = listOf(
                ChatFixtures.channel(name = "Named"),
                ChatFixtures.channel(name = "").copy(secret = byteArrayOf(1)),
                ChatFixtures.channel(name = ""),
            )
        }
        val vm = conversationListViewModel(store)
        vm.reload()

        val names = vm.state.value.snapshot.all.map { it.displayName }.toSet()
        assertTrue("Chat" in names)
        assertFalse("Repeater" in names)
        assertFalse("Blocked" in names)
        assertTrue("Named" in names)
        assertEquals(3, vm.state.value.snapshot.all.size)
    }

    @Test
    fun recomputeKeepsRoomContactsAsDirectsAndRoomSessions() = runTest {
        val roomSession = ChatFixtures.room(name = "Ops Room")
        val store = FakeConversationListStore().apply {
            contacts = listOf(
                ChatFixtures.contact(name = "Alice"),
                ChatFixtures.contact(name = "Ops Room").copy(typeRawValue = ContactType.ROOM.raw),
            )
            rooms = listOf(roomSession)
        }
        val vm = conversationListViewModel(store)
        vm.reload()

        val all = vm.state.value.snapshot.all
        assertEquals(1, all.count { it is Conversation.Direct && it.displayName == "Alice" })
        assertEquals(1, all.count { it is Conversation.Direct && it.displayName == "Ops Room" })
        assertEquals(1, all.count { it is Conversation.Room && it.displayName == "Ops Room" })
    }

    @Test
    fun searchIgnoresFilterAndMatchesDisplayName() = runTest {
        val store = FakeConversationListStore().apply {
            contacts = listOf(ChatFixtures.contact(name = "Alice"), ChatFixtures.contact(name = "Bob"))
        }
        val vm = conversationListViewModel(store)
        vm.reload()
        vm.setFilter(ChatFilter.CHANNELS)
        vm.setSearchText("ali")

        val results = vm.filteredOthers(vm.state.value, ::unnamedChannelName).map { it.displayName }
        assertEquals(listOf("Alice"), results)
    }

    @Test
    fun toggleMentionsOnlyUsesLiveChannelStateAndIgnoresDirectOrRoom() = runTest {
        val channel = ChatFixtures.channel(name = "Ops")
        val contact = ChatFixtures.contact(name = "Alice", lastMessageDate = 10.0)
        val room = ChatFixtures.room(name = "Base")
        val store = FakeConversationListStore().apply {
            channels = listOf(channel)
            contacts = listOf(contact)
            rooms = listOf(room)
        }
        val vm = conversationListViewModel(store)
        vm.reload()
        val staleChannel = Conversation.Channel(channel)

        vm.toggleMentionsOnly(staleChannel)
        assertEquals(NotificationLevel.MENTIONS_ONLY, vm.state.value.channels.single().notificationLevel)

        vm.toggleMentionsOnly(staleChannel)
        assertEquals(NotificationLevel.ALL, vm.state.value.channels.single().notificationLevel)

        vm.toggleMentionsOnly(Conversation.Direct(contact))
        vm.toggleMentionsOnly(Conversation.Room(room))
        assertFalse(vm.state.value.contacts.single().isMuted)
        assertEquals(NotificationLevel.ALL, vm.state.value.rooms.single().notificationLevel)
    }

    @Test
    fun foregroundObservationCollectsOnlyWhileStateHasSubscribers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val viewModels = ViewModelStore()
        try {
            val delegate = FakeConversationListStore()
            var activeCollectors = 0
            val contactFlow = MutableStateFlow<List<ContactDto>>(emptyList())
            val channelFlow = MutableStateFlow<List<ChannelDto>>(emptyList())
            val roomFlow = MutableStateFlow<List<RoomMembershipDto>>(emptyList())
            val store = object : ConversationListStore by delegate {
                override fun observeConversationContacts(radioID: Uuid): Flow<List<ContactDto>> = contactFlow
                    .onStart { activeCollectors += 1 }
                    .onCompletion { activeCollectors -= 1 }

                override fun observeChannels(radioID: Uuid): Flow<List<ChannelDto>> = channelFlow

                override fun observeRoomMemberships(radioID: Uuid): Flow<List<RoomMembershipDto>> = roomFlow
            }
            val vm = ConversationListScreenViewModel(
                store = { store },
                radioId = { ChatFixtures.RADIO },
                errorMessages = { ChatErrorMessages.developerEnglish() },
                observeLiveUpdates = true,
            )
            viewModels.put("test", vm)
            advanceUntilIdle()
            assertEquals(0, activeCollectors)

            val subscriber = launch { vm.state.collect {} }
            advanceUntilIdle()
            assertEquals(1, activeCollectors)

            contactFlow.value = listOf(ChatFixtures.contact(name = "Alice", lastMessageDate = 50.0))
            advanceUntilIdle()
            assertEquals(listOf("Alice"), vm.state.value.contacts.map { it.name })

            subscriber.cancel()
            advanceUntilIdle()
            assertEquals(0, activeCollectors)
        } finally {
            viewModels.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun globalSearchScopesByFilterClearsOnRadioChangeAndRecoversOnRetry() = runTest {
        var activeRadio: Uuid? = ChatFixtures.RADIO
        val seenFilters = mutableListOf<ChatFilter>()
        var failNext = false
        val hit = GlobalMessageSearchHit(
            id = ChatFixtures.freshUuid(),
            conversationID = ChatFixtures.CONTACT,
            conversationKind = SearchConversationKind.DIRECT,
            conversationTitle = "Alice",
            senderName = "Alice",
            authorKeyPrefix = null,
            isOutgoing = false,
            text = "meetup beacon",
            sortDate = 500.0,
            timestamp = 500L,
        )
        val controller = GlobalChatSearchController(
            scope = this,
            searchAction = { _, _, filter, _ ->
                seenFilters += filter
                if (failNext) error("transient failure")
                listOf(hit)
            },
            currentRadioID = { activeRadio },
            errorMessage = { "Search unavailable" },
            debounceMs = 0L,
            singleCharDebounceMs = 0L,
        )

        failNext = true
        controller.updateSearch("beacon", ChatFilter.DIRECT_MESSAGES)
        advanceUntilIdle()
        assertEquals(listOf(ChatFilter.DIRECT_MESSAGES), seenFilters)
        assertFalse(controller.state.value.isSearching)
        assertEquals("Search unavailable", controller.state.value.errorMessage)

        failNext = false
        controller.retry()
        advanceUntilIdle()
        assertNull(controller.state.value.errorMessage)
        assertEquals(listOf(hit), controller.state.value.hits)

        activeRadio = null
        controller.handleRadioChanged()
        assertTrue(controller.state.value.hits.isEmpty())
    }

    @Test
    fun filtersAndSearchQueriesRestoreAcrossSavedStateHandleRecreation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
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
        } finally {
            Dispatchers.resetMain()
        }
    }
}

private fun unnamedChannelName(index: Int): String = "Channel $index"
