package one.meshcore.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import one.meshcore.chat.ui.ConversationListScreenViewModel
import one.meshcore.chat.ui.reload
import one.meshcore.chat.ui.setReadState
import one.meshcore.model.Uuid
import one.meshcore.testing.chat.ChatFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConversationListReadStateTest {
    @Test
    fun mentionOnlyContactMarkedReadClearsBothCounts() = runTest {
        val contact = ChatFixtures.contact(name = "Ada", unreadCount = 0, unreadMentionCount = 1)
        val store = FakeConversationListStore().apply { contacts = listOf(contact) }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.setReadState(Conversation.Direct(contact))

        assertEquals(0 to 0, vm.contactCounts())
        assertEquals(0 to 0, store.contactCounts(contact.id))
        assertEquals(contact.id to true, store.readStateWrites.single())
        assertEquals(false, vm.state.value.snapshot.all.single().isUnread)
    }

    @Test
    fun readContactMarkedUnreadBecomesAReminder() = runTest {
        val contact = ChatFixtures.contact(name = "Ada", unreadCount = 0, unreadMentionCount = 0)
        val store = FakeConversationListStore().apply { contacts = listOf(contact) }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.setReadState(Conversation.Direct(contact))

        assertEquals(1 to 0, vm.contactCounts())
        assertEquals(1 to 0, store.contactCounts(contact.id))
        assertEquals(contact.id to false, store.readStateWrites.single())
        assertEquals(true, vm.state.value.snapshot.all.single().isUnread)
    }

    @Test
    fun mentionOnlyContactMarkedReadThenUnreadUsesTheLiveRow() = runTest {
        val contact = ChatFixtures.contact(name = "Ada", unreadCount = 0, unreadMentionCount = 1)
        val store = FakeConversationListStore().apply { contacts = listOf(contact) }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.setReadState(Conversation.Direct(contact))
        vm.setReadState(Conversation.Direct(contact))

        assertEquals(1 to 0, vm.contactCounts())
        assertEquals(1 to 0, store.contactCounts(contact.id))
        assertEquals(listOf(contact.id to true, contact.id to false), store.readStateWrites)
    }

    @Test
    fun channelWithCountsMarkedReadClearsBoth() = runTest {
        val channel = ChatFixtures.channel(name = "Ops", unreadCount = 4, unreadMentionCount = 2)
        val store = FakeConversationListStore().apply { channels = listOf(channel) }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.setReadState(Conversation.Channel(channel))

        assertEquals(0 to 0, vm.channelCounts())
        assertEquals(0 to 0, store.channelCounts(channel.id))
        assertEquals(channel.id to true, store.readStateWrites.single())
    }

    @Test
    fun readChannelMarkedUnreadLeavesMentionsAtZero() = runTest {
        val channel = ChatFixtures.channel(name = "Ops", unreadCount = 0, unreadMentionCount = 0)
        val store = FakeConversationListStore().apply { channels = listOf(channel) }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.setReadState(Conversation.Channel(channel))

        assertEquals(1 to 0, vm.channelCounts())
        assertEquals(1 to 0, store.channelCounts(channel.id))
    }

    @Test
    fun readRoomMarkedUnreadBecomesAReminder() = runTest {
        val room = ChatFixtures.room(name = "Lobby", unreadCount = 0)
        val store = FakeConversationListStore().apply { rooms = listOf(room) }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.setReadState(Conversation.Room(room))

        assertEquals(1, vm.state.value.rooms.single().unreadCount)
        assertEquals(1, store.rooms.single().unreadCount)
        assertEquals(room.id to false, store.readStateWrites.single())
    }

    @Test
    fun unreadRoomMarkedReadClearsTheCount() = runTest {
        val room = ChatFixtures.room(name = "Lobby", unreadCount = 4)
        val store = FakeConversationListStore().apply { rooms = listOf(room) }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.setReadState(Conversation.Room(room))

        assertEquals(0, vm.state.value.rooms.single().unreadCount)
        assertEquals(0, store.rooms.single().unreadCount)
        assertEquals(room.id to true, store.readStateWrites.single())
    }

    @Test
    fun mutedMentionOnlyContactIsStillMarkedRead() = runTest {
        val contact = ChatFixtures.contact(
            name = "Ada",
            isMuted = true,
            unreadCount = 0,
            unreadMentionCount = 1,
        )
        val store = FakeConversationListStore().apply { contacts = listOf(contact) }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.setReadState(Conversation.Direct(contact))

        assertEquals(0 to 0, vm.contactCounts())
        assertEquals(contact.id to true, store.readStateWrites.single())
    }

    @Test
    fun failedSaveRollsBackAndReports() = runTest {
        val contact = ChatFixtures.contact(name = "Ada", unreadCount = 4, unreadMentionCount = 2)
        val store = FakeConversationListStore().apply {
            contacts = listOf(contact)
            failingIds += contact.id
        }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.setReadState(Conversation.Direct(contact))

        assertEquals(4 to 2, vm.contactCounts())
        assertEquals(4 to 2, store.contactCounts(contact.id))
        assertTrue(store.readStateWrites.isEmpty())
        assertEquals(ChatErrorMessages.developerEnglish().readStateSaveFailed, vm.state.value.errorMessage)
    }

    @Test
    fun missingStoreReportsAndDoesNotTouchTheBadge() = runTest {
        var badges = 0
        val vm = ConversationListScreenViewModel(
            errorMessages = { ChatErrorMessages.developerEnglish() },
            store = { null },
            radioId = { ChatFixtures.RADIO },
            isReadyOverride = { false },
            updateBadge = { badges += 1 },
            clearDeliveredNotifications = { error("cleared") },
        )

        vm.setReadState(Conversation.Direct(ChatFixtures.contact(name = "Ada", unreadCount = 1)))

        assertEquals(ChatErrorMessages.developerEnglish().readStateSaveFailed, vm.state.value.errorMessage)
        assertEquals(0, badges)
    }

    @Test
    fun disconnectedRadioStillSavesReadState() = runTest {
        val contact = ChatFixtures.contact(name = "Ada", unreadCount = 0, unreadMentionCount = 1)
        val store = FakeConversationListStore().apply { contacts = listOf(contact) }
        val vm = conversationListViewModel(store, hooks = ConversationListTestHooks(isReady = false))
        vm.reload()

        vm.setReadState(Conversation.Direct(contact))

        assertEquals(0 to 0, vm.contactCounts())
        assertEquals(0 to 0, store.contactCounts(contact.id))
        assertNull(vm.state.value.errorMessage)
    }

    @Test
    fun successRefreshesTheBadgeAndClearsDeliveredOnlyWhenMarkingRead() = runTest {
        val unread = ChatFixtures.contact(name = "Ada", unreadCount = 0, unreadMentionCount = 1)
        val read = ChatFixtures.contact(name = "Bea", unreadCount = 0, unreadMentionCount = 0)
        val store = FakeConversationListStore().apply { contacts = listOf(unread, read) }
        var badges = 0
        val cleared = mutableListOf<Uuid>()
        val vm = conversationListViewModel(
            store,
            hooks = ConversationListTestHooks(
                updateBadge = { badges += 1 },
                clearDeliveredNotifications = { cleared += it.id },
            ),
        )
        vm.reload()

        vm.setReadState(Conversation.Direct(unread))
        vm.setReadState(Conversation.Direct(read))

        assertEquals(2, badges)
        assertEquals(listOf(unread.id), cleared)
    }

    @Test
    fun cancelledSaveRestoresTheRow() = runTest {
        val contact = ChatFixtures.contact(name = "Ada", unreadCount = 4, unreadMentionCount = 2)
        val store = FakeConversationListStore().apply { contacts = listOf(contact) }
        val vm = conversationListViewModel(store)
        vm.reload()
        store.writeFailure = CancellationException("superseded")

        val error = assertFailsWith<CancellationException> {
            vm.setReadState(Conversation.Direct(contact))
        }

        assertEquals("superseded", error.message)
        assertEquals(4 to 2, vm.contactCounts())
        assertEquals(4 to 2, store.contactCounts(contact.id))
        assertNull(vm.state.value.errorMessage)
        assertTrue(store.readStateWrites.isEmpty())
    }
}

private fun ConversationListScreenViewModel.contactCounts(): Pair<Int, Int> {
    val contact = state.value.contacts.single()
    return contact.unreadCount to contact.unreadMentionCount
}

private fun ConversationListScreenViewModel.channelCounts(): Pair<Int, Int> {
    val channel = state.value.channels.single()
    return channel.unreadCount to channel.unreadMentionCount
}

private fun FakeConversationListStore.contactCounts(id: Uuid): Pair<Int, Int> {
    val contact = contacts.single { it.id == id }
    return contact.unreadCount to contact.unreadMentionCount
}

private fun FakeConversationListStore.channelCounts(id: Uuid): Pair<Int, Int> {
    val channel = channels.single { it.id == id }
    return channel.unreadCount to channel.unreadMentionCount
}
