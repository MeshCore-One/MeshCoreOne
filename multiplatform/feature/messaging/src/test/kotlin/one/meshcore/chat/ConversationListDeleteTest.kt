package one.meshcore.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import one.meshcore.channel.ChannelService
import one.meshcore.chat.ui.ConversationListScreenViewModel
import one.meshcore.chat.ui.clearChannelDeleteFailure
import one.meshcore.chat.ui.deleteConversation
import one.meshcore.chat.ui.reload
import one.meshcore.chat.ui.removeConversation
import one.meshcore.chat.ui.restoreConversation
import one.meshcore.chat.ui.setNotificationLevel
import one.meshcore.chat.ui.toggleMute
import one.meshcore.chat.ui.togglePinned
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.testChannelDto
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val CHANNEL_SLOT = 3
private const val CMD_SET_CHANNEL = 0x20

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationListDeleteTest {
    private val messages = ChatErrorMessages.developerEnglish()

    @Test
    fun maskedStaleReloadProducesNoGenerationBump() = runTest {
        val room = ChatFixtures.room(name = "Room")
        val store = FakeConversationListStore().apply { rooms = listOf(room) }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.removeConversation(Conversation.Room(room))
        val generationAfterRemove = vm.state.value.snapshotGeneration
        assertTrue(vm.state.value.snapshot.all.none { it.id == room.id })

        vm.reload()
        assertEquals(generationAfterRemove, vm.state.value.snapshotGeneration)
        assertTrue(room.id in vm.state.value.pendingRemovalIds)
    }

    @Test
    fun confirmingReloadSelfHealsWithoutBump() = runTest {
        val room = ChatFixtures.room(name = "Room")
        val store = FakeConversationListStore().apply { rooms = listOf(room) }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.removeConversation(Conversation.Room(room))
        val generationAfterRemove = vm.state.value.snapshotGeneration

        store.rooms = emptyList()
        vm.reload()
        assertTrue(vm.state.value.pendingRemovalIds.isEmpty())
        assertEquals(generationAfterRemove, vm.state.value.snapshotGeneration)
    }

    @Test
    fun restoreReadmitsHeldRowExactlyOnce() = runTest {
        val room = ChatFixtures.room(name = "Room")
        val store = FakeConversationListStore().apply { rooms = listOf(room) }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.removeConversation(Conversation.Room(room))
        val generationAfterRemove = vm.state.value.snapshotGeneration

        vm.restoreConversation(Conversation.Room(room))
        assertTrue(vm.state.value.snapshot.all.any { it.id == room.id })
        assertTrue(vm.state.value.pendingRemovalIds.isEmpty())
        assertEquals(generationAfterRemove + 1, vm.state.value.snapshotGeneration)

        vm.restoreConversation(Conversation.Room(room))
        assertEquals(1, vm.state.value.rooms.count { it.id == room.id })
        assertEquals(generationAfterRemove + 1, vm.state.value.snapshotGeneration)
    }

    @Test
    fun isDeletePendingReflectsBothSets() = runTest {
        val contact = ChatFixtures.contact(name = "Alice")
        val store = FakeConversationListStore().apply { contacts = listOf(contact) }
        val vm = conversationListViewModel(store)
        vm.reload()
        assertFalse(vm.state.value.isDeletePending(contact.id))

        vm.removeConversation(Conversation.Direct(contact))
        assertTrue(vm.state.value.isDeletePending(contact.id))
    }

    @Test
    fun deleteDirectIsRefusedWhenNotReady() = runTest {
        val contact = ChatFixtures.contact(name = "Alice", lastMessageDate = 1_000.0)
        val store = FakeConversationListStore().apply { contacts = listOf(contact) }
        val vm = conversationListViewModel(store, hooks = ConversationListTestHooks(isReady = false))
        vm.reload()

        assertFalse(vm.deleteConversation(Conversation.Direct(contact)))
        assertTrue(store.clearedDirects.isEmpty())
        assertTrue(vm.state.value.snapshot.all.any { it.id == contact.id })
        assertEquals(messages.notConnectedToDelete, vm.state.value.errorMessage)
    }

    @Test
    fun deleteDirectHidesOptimisticallyThenConfirms() = runTest {
        val contact = ChatFixtures.contact(name = "Alice", lastMessageDate = 1_000.0)
        val store = FakeConversationListStore().apply { contacts = listOf(contact) }
        val vm = conversationListViewModel(store)
        vm.reload()

        assertTrue(vm.deleteConversation(Conversation.Direct(contact)))
        assertTrue(store.clearedDirects.contains(contact.id))
        assertTrue(vm.state.value.snapshot.all.none { it.id == contact.id })
        assertTrue(vm.state.value.pendingRemovalIds.isEmpty())
    }

    @Test
    fun deleteDirectFailureRestoresRowAndSurfacesError() = runTest {
        val contact = ChatFixtures.contact(name = "Alice", lastMessageDate = 1_000.0)
        val store = FakeConversationListStore().apply {
            contacts = listOf(contact)
            failingIds += contact.id
        }
        val vm = conversationListViewModel(store)
        vm.reload()

        assertFalse(vm.deleteConversation(Conversation.Direct(contact)))
        assertTrue(vm.state.value.snapshot.all.any { it.id == contact.id })
        assertTrue(vm.state.value.pendingRemovalIds.isEmpty())
        assertEquals(messages.deleteConversationFailed, vm.state.value.errorMessage)
    }

    @Test
    fun deleteChannelVacatesTheRadioSlotAndClearsNotifications() = runBlocking {
        val pk = ByteArray(32) { 0x61 }
        val link = TestMeshLink(
            publicKey = pk,
            initialChannels = mapOf(
                0 to ("Public" to TestMeshLink.PUBLIC_CHANNEL_SECRET),
                CHANNEL_SLOT to ("Ops" to ByteArray(16) { 0x33 }),
            ),
        )
        TestRustRuntime("mc1-conv-delete-").use { runtime ->
            runtime.seedBackup(devices = listOf(testDeviceDto(radioID = ChatFixtures.RADIO, publicKey = pk)))
            runtime.connectLink(link)
            val service = ChannelService(runtime.host, RustConversationListStore(runtime.hostProvider))
            val channel = checkNotNull(service.getChannelBySlot(ChatFixtures.RADIO, CHANNEL_SLOT))
            val store = FakeConversationListStore().apply { channels = listOf(channel) }
            val clearedNotifications = mutableListOf<Pair<Uuid, Uuid>>()
            val vm = conversationListViewModel(
                store,
                hooks = ConversationListTestHooks(
                    channelService = { service },
                    clearChannelNotifications = { channelID, radioID -> clearedNotifications += channelID to radioID },
                ),
            )
            vm.reload()

            vm.deleteConversation(Conversation.Channel(channel))

            val clearFrame = link.sentFrames.last { it.size == 50 && (it[0].toInt() and 0xFF) == CMD_SET_CHANNEL }
            assertEquals(CHANNEL_SLOT, clearFrame[1].toInt() and 0xFF)
            assertTrue(clearFrame.copyOfRange(2, 50).all { it == 0.toByte() })
            assertEquals(listOf(channel.id to ChatFixtures.RADIO), clearedNotifications)
            assertTrue(vm.state.value.snapshot.all.none { it.id == channel.id })
            assertFalse(channel.id in vm.state.value.deletingIds)
        }
    }

    @Test
    fun deleteChannelWithoutAChannelServiceKeepsTheRowAndSurfacesTheError() = runTest {
        val channel = ChatFixtures.channel(name = "General", slotIndex = CHANNEL_SLOT)
        val store = FakeConversationListStore().apply { channels = listOf(channel) }
        val vm = conversationListViewModel(store, hooks = ConversationListTestHooks(channelService = { null }))
        vm.reload()

        vm.deleteConversation(Conversation.Channel(channel))

        assertEquals(messages.servicesUnavailable, vm.state.value.errorMessage)
        assertTrue(vm.state.value.snapshot.all.any { it.id == channel.id })
        assertFalse(channel.id in vm.state.value.deletingIds)
    }

    @Test
    fun deleteChannelStopsSpinningWhenTheRadioNeverAnswers() {
        val pk = ByteArray(32) { 0x62 }
        val link = TestMeshLink(
            publicKey = pk,
            initialChannels = mapOf(
                0 to ("Public" to TestMeshLink.PUBLIC_CHANNEL_SECRET),
                CHANNEL_SLOT to ("General" to ByteArray(16) { 0x44 }),
            ),
        )
        TestRustRuntime("mc1-conv-delete-hang-").use { runtime ->
            runBlocking {
                runtime.seedBackup(devices = listOf(testDeviceDto(radioID = ChatFixtures.RADIO, publicKey = pk)))
                runtime.connectLink(link)
            }
            link.commandInterceptor = { cmd, _ -> if (cmd == CMD_SET_CHANNEL) emptyList() else null }
            val service = ChannelService(runtime.host, RustConversationListStore(runtime.hostProvider))
            val channel = runBlocking { checkNotNull(service.getChannelBySlot(ChatFixtures.RADIO, CHANNEL_SLOT)) }
            val store = FakeConversationListStore().apply { channels = listOf(channel) }
            val vm = conversationListViewModel(store, hooks = ConversationListTestHooks(channelService = { service }))
            runTest {
                vm.reload()

                vm.deleteConversation(Conversation.Channel(channel))

                assertEquals(messages.deleteTimedOut, vm.state.value.channelDeleteFailure?.message)
                assertNull(vm.state.value.errorMessage)
                assertEquals(channel.id, vm.state.value.channelDeleteFailure?.channel?.id)
                assertTrue(vm.state.value.snapshot.all.any { it.id == channel.id })
                assertFalse(channel.id in vm.state.value.deletingIds)
            }
        }
    }

    @Test
    fun setNotificationLevelRollsBackOnFailure() = runTest {
        val channel = ChatFixtures.channel(name = "General", notificationLevel = NotificationLevel.ALL)
        val store = FakeConversationListStore().apply {
            channels = listOf(channel)
            failingIds += channel.id
        }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.setNotificationLevel(Conversation.Channel(channel), NotificationLevel.MUTED)
        assertEquals(NotificationLevel.ALL, vm.state.value.channels.single().notificationLevel)
    }

    @Test
    fun setNotificationLevelPersistsChannelLevel() = runTest {
        val channel = ChatFixtures.channel(name = "General", notificationLevel = NotificationLevel.ALL)
        val store = FakeConversationListStore().apply { channels = listOf(channel) }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.setNotificationLevel(Conversation.Channel(channel), NotificationLevel.MENTIONS_ONLY)
        assertEquals(NotificationLevel.MENTIONS_ONLY, vm.state.value.channels.single().notificationLevel)
        assertEquals(channel.id to NotificationLevel.MENTIONS_ONLY, store.notificationLevelWrites.single())
    }

    @Test
    fun setNotificationLevelRefreshesTheUnreadBadge() = runTest {
        val channel = ChatFixtures.channel(name = "General", notificationLevel = NotificationLevel.ALL)
        val store = FakeConversationListStore().apply { channels = listOf(channel) }
        var badgeUpdates = 0
        val vm = conversationListViewModel(store, hooks = ConversationListTestHooks(updateBadge = { badgeUpdates++ }))
        vm.reload()

        vm.setNotificationLevel(Conversation.Channel(channel), NotificationLevel.MUTED)
        assertEquals(1, badgeUpdates)
    }

    @Test
    fun togglePinnedContactPersistsLocally() = runTest {
        val contact = ChatFixtures.contact(name = "Alice", isPinned = false)
        val store = FakeConversationListStore().apply { contacts = listOf(contact) }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.togglePinned(Conversation.Direct(contact))
        assertTrue(vm.state.value.contacts.single().isPinned)
        assertEquals(contact.id to true, store.pinnedWrites.single())
    }

    @Test
    fun togglePinnedChannelRollsBackOnFailure() = runTest {
        val channel = ChatFixtures.channel(name = "General", isPinned = false)
        val store = FakeConversationListStore().apply {
            channels = listOf(channel)
            failingIds += channel.id
        }
        val vm = conversationListViewModel(store)
        vm.reload()

        vm.togglePinned(Conversation.Channel(channel))
        assertFalse(vm.state.value.channels.single().isPinned)
    }

    @Test
    fun optimisticWritesAreNoOpsWhenNotReady() = runTest {
        val channel = ChatFixtures.channel(name = "General", notificationLevel = NotificationLevel.ALL)
        val store = FakeConversationListStore().apply { channels = listOf(channel) }
        val vm = conversationListViewModel(store, hooks = ConversationListTestHooks(isReady = false))
        vm.reload()

        vm.setNotificationLevel(Conversation.Channel(channel), NotificationLevel.MUTED)
        assertEquals(NotificationLevel.ALL, vm.state.value.channels.single().notificationLevel)
        assertTrue(store.notificationLevelWrites.isEmpty())
    }

    @Test
    fun mutingDisconnectedDirectAndDismissingFailureKeepRadioQuiet() = runTest {
        val contact = ChatFixtures.contact(name = "Ada", isMuted = false)
        val store = FakeConversationListStore().apply { contacts = listOf(contact) }
        var channelReads = 0
        val vm = ConversationListScreenViewModel(
            errorMessages = { messages },
            store = { store },
            radioId = { ChatFixtures.RADIO },
            isReadyOverride = { false },
            channelService = { error("channel".also { channelReads += 1 }) },
        )
        vm.reload()
        vm.clearChannelDeleteFailure()
        vm.toggleMute(Conversation.Direct(contact))

        assertEquals(0, channelReads)
        assertFalse(vm.state.value.contacts.single().isMuted)
        assertTrue(store.notificationLevelWrites.isEmpty())
        assertNull(vm.state.value.channelDeleteFailure)
    }

    @Test
    fun aCancelledDirectDeleteBeforeTheClearPropagatesAndRestoresTheRow() = runTest {
        val contact = ChatFixtures.contact(name = "Alice", lastMessageDate = 1_000.0)
        val store = FakeConversationListStore().apply {
            contacts = listOf(contact)
            clearDirectFailure = CancellationException("superseded")
        }
        val vm = conversationListViewModel(store)
        vm.reload()

        val cancelled = assertFailsWith<CancellationException> {
            vm.deleteConversation(Conversation.Direct(contact))
        }

        assertEquals("superseded", cancelled.message)
        assertNull(vm.state.value.errorMessage)
        assertTrue(vm.state.value.snapshot.all.any { it.id == contact.id })
        assertTrue(contact.id !in vm.state.value.pendingRemovalIds)
    }

    @Test
    fun aCancelledChannelDeletePropagatesAndKeepsTheRow() = runBlocking {
        val pk = ByteArray(32) { 0x63 }
        val link = TestMeshLink(
            publicKey = pk,
            initialChannels = mapOf(
                0 to ("Public" to TestMeshLink.PUBLIC_CHANNEL_SECRET),
                CHANNEL_SLOT to ("General" to ByteArray(16) { 0x55 }),
            ),
        )
        TestRustRuntime("mc1-conv-delete-cancel-").use { runtime ->
            runtime.seedBackup(devices = listOf(testDeviceDto(radioID = ChatFixtures.RADIO, publicKey = pk)))
            runtime.connectLink(link)
            val service = ChannelService(runtime.host, RustConversationListStore(runtime.hostProvider))
            val channel = checkNotNull(service.getChannelBySlot(ChatFixtures.RADIO, CHANNEL_SLOT))
            val store = FakeConversationListStore().apply { channels = listOf(channel) }
            val vm = conversationListViewModel(
                store,
                hooks = ConversationListTestHooks(
                    channelService = { service },
                    clearChannelNotifications = { _, _ -> throw CancellationException("superseded") },
                ),
            )
            vm.reload()

            val cancelled = assertFailsWith<CancellationException> {
                vm.deleteConversation(Conversation.Channel(channel))
            }

            assertEquals("superseded", cancelled.message)
            assertNull(vm.state.value.channelDeleteFailure)
            assertNull(vm.state.value.errorMessage)
            assertTrue(vm.state.value.snapshot.all.any { it.id == channel.id })
            assertFalse(channel.id in vm.state.value.deletingIds)
        }
    }

    @Test
    fun deleteUnslottedChannelWorksOfflineWhileSlottedRequiresConnection() = runBlocking {
        val pk = ByteArray(32) { 0x64 }
        val unslotted = testChannelDto(
            radioID = ChatFixtures.RADIO,
            name = "#archived",
            slotIndex = null,
            secret = ByteArray(16) { 0x66 },
        )
        val slotted = testChannelDto(
            radioID = ChatFixtures.RADIO,
            name = "Live",
            slotIndex = CHANNEL_SLOT,
            secret = ByteArray(16) { 0x77 },
        )
        TestRustRuntime("mc1-conv-delete-offline-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = ChatFixtures.RADIO, publicKey = pk)),
                channels = listOf(unslotted, slotted),
            )
            val rustStore = RustConversationListStore(runtime.hostProvider)
            val offlineService = ChannelService(runtime.host, rustStore)
            val store = FakeConversationListStore().apply { channels = listOf(unslotted, slotted) }
            val clearedNotifications = mutableListOf<Pair<Uuid, Uuid>>()
            val vm = ConversationListScreenViewModel(
                store = { store },
                channelService = { null },
                offlineChannelService = { offlineService },
                radioId = { ChatFixtures.RADIO },
                clearChannelNotifications = { channelID, radioID -> clearedNotifications += channelID to radioID },
                errorMessages = { messages },
                isReadyOverride = { false },
            )
            vm.reload()

            vm.deleteConversation(Conversation.Channel(slotted))
            assertEquals(messages.notConnectedToDelete, vm.state.value.errorMessage)
            assertTrue(vm.state.value.snapshot.all.any { it.id == slotted.id })
            assertTrue(rustStore.fetchChannels(ChatFixtures.RADIO).any { it.id == slotted.id })

            vm.deleteConversation(Conversation.Channel(unslotted))
            assertEquals(listOf(unslotted.id to ChatFixtures.RADIO), clearedNotifications)
            assertTrue(vm.state.value.snapshot.all.none { it.id == unslotted.id })
            assertTrue(rustStore.fetchChannels(ChatFixtures.RADIO).none { it.id == unslotted.id })
        }
    }
}
