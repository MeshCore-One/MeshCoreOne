package one.meshcore.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.MessageContent
import one.meshcore.backup.MessagePayloadKind
import one.meshcore.chat.reactions.ReactionParser
import one.meshcore.chat.ui.ConversationListScreenViewModel
import one.meshcore.chat.ui.conversationHasFailedSend
import one.meshcore.chat.ui.previewText
import one.meshcore.chat.ui.refreshFailedSendIndicators
import one.meshcore.chat.ui.reload
import one.meshcore.chat.ui.shouldRefreshFailedSendIndicators
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomMessageStatus
import one.meshcore.room.RoomServerEvent
import one.meshcore.testing.chat.ChatFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationListPreviewTest {
    private val messages = ChatErrorMessages.developerEnglish()

    @Test
    fun previewSkipsOutgoingReactionUnlessFailed() = runTest {
        val contact = ChatFixtures.contact(name = "Alice", lastMessageDate = 1_000.0)
        val incoming = ChatFixtures.message(
            text = "hi",
            direction = MessageDirection.INCOMING,
            status = MessageStatus.Received,
        )
        val reaction = ChatFixtures.message(
            text = "R:like",
            direction = MessageDirection.OUTGOING,
            status = MessageStatus.DM_SENT,
        )
        val store = FakeConversationListStore().apply {
            contacts = listOf(contact)
            contactPreviews = mapOf(contact.id to listOf(incoming, reaction))
        }
        val vm =
            conversationListViewModel(
                store,
                hooks = ConversationListTestHooks(isReaction = {
                    it.text.startsWith("R:")
                }),
            )
        vm.reload()

        assertEquals("hi", vm.previewText(contact.id))
    }

    @Test
    fun previewKeepsFailedOutgoingReaction() = runTest {
        val contact = ChatFixtures.contact(name = "Alice", lastMessageDate = 1_000.0)
        val failedReaction = ChatFixtures.message(
            text = "R:like",
            direction = MessageDirection.OUTGOING,
            status = MessageStatus.DM_FAILED,
        )
        val store = FakeConversationListStore().apply {
            contacts = listOf(contact)
            contactPreviews = mapOf(contact.id to listOf(failedReaction))
        }
        val vm =
            conversationListViewModel(
                store,
                hooks = ConversationListTestHooks(isReaction = {
                    it.text.startsWith("R:")
                }),
            )
        vm.reload()

        assertEquals("R:like", vm.previewText(contact.id))
    }

    @Test
    fun onlyRoomServerSessionsBecomeConversationRows() = runTest {
        val store = FakeConversationListStore().apply {
            rooms = listOf(
                ChatFixtures.room(name = "Ops Room", role = RemoteNodeRole.ROOM_SERVER),
                ChatFixtures.room(name = "Hilltop Repeater", role = RemoteNodeRole.REPEATER),
            )
        }
        val vm = conversationListViewModel(store)
        vm.reload()

        assertEquals(listOf("Ops Room"), vm.state.value.snapshot.all.map { it.displayName })
    }

    @Test
    fun previewSkipsSentOutgoingReactionWithoutAnInjectedDetector() = runTest {
        val contact = ChatFixtures.contact(name = "Alice", lastMessageDate = 1_000.0)
        val incoming = ChatFixtures.message(
            text = "hi",
            direction = MessageDirection.INCOMING,
            status = MessageStatus.Received,
        )
        val wireText = ReactionParser.buildDmReactionText("👍", incoming.text, incoming.timestamp)
        val reaction = ChatFixtures.message(
            text = wireText,
            direction = MessageDirection.OUTGOING,
            status = MessageStatus.DM_SENT,
        )
        val store = FakeConversationListStore().apply {
            contacts = listOf(contact)
            contactPreviews = mapOf(contact.id to listOf(incoming, reaction))
        }
        val vm = ConversationListScreenViewModel(
            errorMessages = { ChatErrorMessages.developerEnglish() },
            store = { store },
            radioId = { ChatFixtures.RADIO },
            isReadyOverride = { true },
        )
        vm.reload()

        assertEquals("hi", vm.previewText(contact.id))
    }

    @Test
    fun previewEvictsWhenNoMessagesRemain() = runTest {
        val contact = ChatFixtures.contact(name = "Alice", lastMessageDate = 1_000.0)
        val store = FakeConversationListStore().apply {
            contacts = listOf(contact)
            contactPreviews = mapOf(contact.id to emptyList())
        }
        val vm = conversationListViewModel(store)
        vm.reload()

        assertNull(vm.previewText(contact.id))
    }

    @Test
    fun reloadLoadsFailedSendConversationIds() = runTest {
        val contact = ChatFixtures.contact(name = "Pat", lastMessageDate = 1_000.0)
        val other = ChatFixtures.contact(name = "Other", lastMessageDate = 900.0)
        val store = FakeConversationListStore().apply {
            contacts = listOf(contact, other)
            failedSendKeys = FailedSendConversationKeys(contactIDs = setOf(contact.id))
        }
        val vm = conversationListViewModel(store)
        vm.reload()
        assertTrue(vm.conversationHasFailedSend(contact.id))
        assertFalse(vm.conversationHasFailedSend(other.id))
        assertEquals(setOf(contact.id), vm.state.value.failedSendConversationIDs)
    }

    @Test
    fun aStatusResolvedAckDropsTheFailedSendBadge() = runTest {
        val contact = ChatFixtures.contact(name = "Pat", lastMessageDate = 1_000.0)
        val store = FakeConversationListStore().apply {
            contacts = listOf(contact)
            failedSendKeys = FailedSendConversationKeys(contactIDs = setOf(contact.id))
        }
        val vm = conversationListViewModel(store)
        vm.reload()
        assertTrue(vm.conversationHasFailedSend(contact.id))
        assertTrue(
            vm.shouldRefreshFailedSendIndicators(
                MessageStatusEvent.StatusResolved(contact.id, MessageStatus.DM_SENT),
            ),
        )

        store.failedSendKeys = FailedSendConversationKeys()
        vm.refreshFailedSendIndicators()
        assertFalse(vm.conversationHasFailedSend(contact.id))
        assertFalse(
            vm.shouldRefreshFailedSendIndicators(
                MessageStatusEvent.StatusResolved(contact.id, MessageStatus.DM_SENT),
            ),
        )
    }

    @Test
    fun aFailAlwaysRefreshesFailedSendBadges() {
        val event = MessageStatusEvent.Failed(ChatFixtures.contact(name = "Pat").id)
        val vm = ConversationListScreenViewModel(
            errorMessages = { messages },
            store = { FakeConversationListStore() },
            radioId = { ChatFixtures.RADIO },
        )
        assertTrue(vm.shouldRefreshFailedSendIndicators(event))
        assertTrue(event.shouldRefreshFailedSendIndicators(hasFailedSendBadges = false))
    }

    @Test
    fun aRoomStatusUpdateRefreshesOnlyWhenABadgeIsShowing() = runTest {
        val sessionId = ChatFixtures.contact(name = "Room").id
        val store = FakeConversationListStore().apply {
            failedSendKeys = FailedSendConversationKeys(roomSessionIDs = setOf(sessionId))
        }
        val vm = conversationListViewModel(store)
        vm.reload()
        val delivered = RoomServerEvent.StatusUpdated(sessionId, RoomMessageStatus.SENT)
        assertTrue(vm.shouldRefreshFailedSendIndicators(delivered))
        store.failedSendKeys = FailedSendConversationKeys()
        vm.refreshFailedSendIndicators()
        assertFalse(vm.shouldRefreshFailedSendIndicators(delivered))
        assertTrue(
            vm.shouldRefreshFailedSendIndicators(
                RoomServerEvent.StatusUpdated(sessionId, RoomMessageStatus.FAILED),
            ),
        )
    }

    @Test
    fun reloadBatchesContactAndChannelPreviewsIntoOneQueryEach() = runTest {
        val backing = FakeConversationListStore()
        val contactsList = List(5) { idx ->
            ChatFixtures.contact(name = "Contact $idx", lastMessageDate = (1000 - idx).toDouble())
        }
        val channelsList = List(4) { idx ->
            ChatFixtures.channel(name = "Channel $idx", slotIndex = idx, lastMessageDate = (900 - idx).toDouble())
        }
        backing.contacts = contactsList
        backing.channels = channelsList
        backing.contactPreviews = contactsList.associate { contact ->
            contact.id to listOf(
                ChatFixtures.message(
                    text = "hello ${contact.name}",
                    direction = MessageDirection.INCOMING,
                    status = MessageStatus.Received,
                ),
            )
        }
        backing.channelPreviews = channelsList.associate { channel ->
            channel.id to listOf(
                ChatFixtures.message(
                    text = "broadcast ${channel.name}",
                    direction = MessageDirection.INCOMING,
                    status = MessageStatus.Received,
                ),
            )
        }
        var contactFetchCalls = 0
        var channelFetchCalls = 0
        val countingStore = object : ConversationListStore by backing {
            override suspend fun fetchLastContactMessages(
                radioID: one.meshcore.model.Uuid,
                contactIDs: List<one.meshcore.model.Uuid>,
                limit: Int,
            ): Map<one.meshcore.model.Uuid, List<one.meshcore.backup.MessageDto>> {
                contactFetchCalls += 1
                return backing.fetchLastContactMessages(radioID, contactIDs, limit)
            }

            override suspend fun fetchLastChannelMessages(
                channels: List<ChannelPreviewKey>,
                limit: Int,
            ): Map<one.meshcore.model.Uuid, List<one.meshcore.backup.MessageDto>> {
                channelFetchCalls += 1
                return backing.fetchLastChannelMessages(channels, limit)
            }
        }
        val vm = ConversationListScreenViewModel(
            errorMessages = { ChatErrorMessages.developerEnglish() },
            store = { countingStore },
            radioId = { ChatFixtures.RADIO },
            isReadyOverride = { true },
        )
        vm.reload()

        assertEquals(1, contactFetchCalls)
        assertEquals(1, channelFetchCalls)
        assertEquals("hello Contact 0", vm.previewText(contactsList.first().id))
        assertEquals("broadcast Channel 3", vm.previewText(channelsList.last().id))
    }

    @Test
    fun failedBatchPreviewQueriesDoNotFallbackToNPlusOneAndRetainLastKnownPreviews() = runTest {
        val backing = FakeConversationListStore()
        val contactsList = List(5) { idx ->
            ChatFixtures.contact(name = "Contact $idx", lastMessageDate = (1000 - idx).toDouble())
        }
        val channelsList = List(4) { idx ->
            ChatFixtures.channel(name = "Channel $idx", slotIndex = idx, lastMessageDate = (900 - idx).toDouble())
        }
        backing.contacts = contactsList
        backing.channels = channelsList
        backing.contactPreviews = contactsList.associate { contact ->
            contact.id to listOf(
                ChatFixtures.message(
                    text = "hello ${contact.name}",
                    direction = MessageDirection.INCOMING,
                    status = MessageStatus.Received,
                ),
            )
        }
        backing.channelPreviews = channelsList.associate { channel ->
            channel.id to listOf(
                ChatFixtures.message(
                    text = "broadcast ${channel.name}",
                    direction = MessageDirection.INCOMING,
                    status = MessageStatus.Received,
                ),
            )
        }
        var contactFetchCalls = 0
        var channelFetchCalls = 0
        var failBatch = false
        val countingStore = object : ConversationListStore by backing {
            override suspend fun fetchLastContactMessages(
                radioID: one.meshcore.model.Uuid,
                contactIDs: List<one.meshcore.model.Uuid>,
                limit: Int,
            ): Map<one.meshcore.model.Uuid, List<one.meshcore.backup.MessageDto>> {
                contactFetchCalls += 1
                if (failBatch) error("db locked")
                return backing.fetchLastContactMessages(radioID, contactIDs, limit)
            }

            override suspend fun fetchLastChannelMessages(
                channels: List<ChannelPreviewKey>,
                limit: Int,
            ): Map<one.meshcore.model.Uuid, List<one.meshcore.backup.MessageDto>> {
                channelFetchCalls += 1
                if (failBatch) error("db locked")
                return backing.fetchLastChannelMessages(channels, limit)
            }
        }
        val vm = ConversationListScreenViewModel(
            errorMessages = { ChatErrorMessages.developerEnglish() },
            store = { countingStore },
            radioId = { ChatFixtures.RADIO },
            isReadyOverride = { true },
        )

        vm.reload()
        assertEquals(1, contactFetchCalls)
        assertEquals(1, channelFetchCalls)
        assertEquals("hello Contact 0", vm.previewText(contactsList.first().id))
        assertEquals("broadcast Channel 3", vm.previewText(channelsList.last().id))

        failBatch = true
        vm.reload()
        assertEquals(2, contactFetchCalls)
        assertEquals(2, channelFetchCalls)
        assertEquals("hello Contact 0", vm.previewText(contactsList.first().id))
        assertEquals("broadcast Channel 3", vm.previewText(channelsList.last().id))
    }

    @Test
    fun reloadFetchesContactAndChannelPreviewsWithLimitOneAndBinaryMediaLabels() = runTest {
        assertEquals(1, ConversationListScreenViewModel.CONTACT_PREVIEW_LIMIT)
        assertEquals(1, ConversationListScreenViewModel.CHANNEL_PREVIEW_LIMIT)

        val backing = FakeConversationListStore()
        val contact = ChatFixtures.contact(name = "Alice", lastMessageDate = 1_000.0)
        val channel = ChatFixtures.channel(name = "Ops", slotIndex = 0, lastMessageDate = 900.0)
        val rawSeqBytes = MeshSeqCodec.findSequences("sq1:#fKAyc7W0pXd1Em&+\"uJPY\"").single().rawPayload
        backing.contacts = listOf(contact)
        backing.channels = listOf(channel)
        backing.contactPreviews = mapOf(
            contact.id to listOf(
                ChatFixtures.message(
                    text = "",
                    direction = MessageDirection.INCOMING,
                    status = MessageStatus.Received,
                ).copy(
                    payloadKind = MessagePayloadKind.MCO_IMAGE,
                    mediaBlob = byteArrayOf(0x01, 0x02),
                    content = MessageContent.McoImageBytes(byteArrayOf(0x01, 0x02)),
                ),
            ),
        )
        backing.channelPreviews = mapOf(
            channel.id to listOf(
                ChatFixtures.message(
                    text = "",
                    direction = MessageDirection.INCOMING,
                    status = MessageStatus.Received,
                    channelID = channel.id,
                    contactID = null,
                ).copy(
                    payloadKind = MessagePayloadKind.MESH_SEQ,
                    mediaBlob = rawSeqBytes,
                    content = MessageContent.MeshSeqBytes(rawSeqBytes),
                ),
            ),
        )
        var capturedContactLimit: Int? = null
        var capturedChannelLimit: Int? = null
        val recordingStore = object : ConversationListStore by backing {
            override suspend fun fetchLastContactMessages(
                radioID: one.meshcore.model.Uuid,
                contactIDs: List<one.meshcore.model.Uuid>,
                limit: Int,
            ): Map<one.meshcore.model.Uuid, List<one.meshcore.backup.MessageDto>> {
                capturedContactLimit = limit
                return backing.fetchLastContactMessages(radioID, contactIDs, limit)
            }

            override suspend fun fetchLastChannelMessages(
                channels: List<ChannelPreviewKey>,
                limit: Int,
            ): Map<one.meshcore.model.Uuid, List<one.meshcore.backup.MessageDto>> {
                capturedChannelLimit = limit
                return backing.fetchLastChannelMessages(channels, limit)
            }
        }
        val vm = ConversationListScreenViewModel(
            errorMessages = { ChatErrorMessages.developerEnglish() },
            store = { recordingStore },
            radioId = { ChatFixtures.RADIO },
            mcoImagePreviewLabel = { "Pixel drawing" },
            meshSeqPreviewLabel = { "Music sequence" },
            isReadyOverride = { true },
        )

        vm.reload()

        assertEquals(1, capturedContactLimit)
        assertEquals(1, capturedChannelLimit)
        assertEquals("Pixel drawing", vm.previewText(contact.id))
        assertTrue(vm.previewText(channel.id)?.isNotEmpty() == true)
    }
}
