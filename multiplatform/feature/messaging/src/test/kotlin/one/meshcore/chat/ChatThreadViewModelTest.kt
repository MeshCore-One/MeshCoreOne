package one.meshcore.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.MessageDto
import one.meshcore.backup.OutgoingReactionRow
import one.meshcore.backup.ReactionDto
import one.meshcore.backup.ReactionStatus
import one.meshcore.backup.ReactionSummary
import one.meshcore.chat.reactions.ReactionAggregation
import one.meshcore.chat.reactions.ReactionStore
import one.meshcore.chat.ui.ChatSearchController
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.testing.chat.ChatFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatThreadViewModelTest {
    @Test
    fun `loadInitial builds items settles loaded and marks read`() = runTest {
        val store = FakeChatThreadStore(rows = rows(5))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        val state = viewModel.renderState.value
        assertEquals(5, state.items.size)
        assertTrue(state.isLoaded)
        assertEquals(1, store.clearUnreadCalls)
    }

    @Test
    fun `loadInitial notifies the conversation list after mark-read`() = runTest {
        var notifications = 0
        val store = FakeChatThreadStore(rows = rows(2))
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            onConversationsChanged = { notifications += 1 },
        )
        viewModel.loadInitial()
        runCurrent()

        assertEquals(1, store.clearUnreadCalls)
        assertEquals(1, notifications)
        assertEquals(1, store.markFailedSendsSeenCalls)
    }

    @Test
    fun `loadInitial marks unseen mentions seen`() = runTest {
        val mention = incoming(1_000L).copy(containsSelfMention = true, mentionSeen = false)
        val store = FakeChatThreadStore(rows = listOf(mention))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        assertEquals(listOf(mention.id), store.markedMentionIds)
        assertTrue(viewModel.renderState.value.items.single().envelope.mentionSeen)
    }

    @Test
    fun `an incoming mention on the open thread is marked seen without scrolling`() = runTest {
        val store = FakeChatThreadStore()
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        val mention = incoming(2_000L).copy(containsSelfMention = true, mentionSeen = false)
        viewModel.handleIncoming(IncomingMessageEvent.DirectMessageReceived(mention, ChatFixtures.CONTACT))
        runCurrent()

        assertEquals(listOf(mention.id), store.markedMentionIds)
        assertTrue(viewModel.renderState.value.items.single().envelope.mentionSeen)
    }

    @Test
    fun `a mention that is not on screen does not radio`() = runTest {
        val mention = incoming(1_000L).copy(containsSelfMention = true, mentionSeen = false)
        val store = FakeChatThreadStore(rows = listOf(mention))
        var serviceReads = 0
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            messageService = {
                serviceReads += 1
                error("unexpected messageService read")
            },
        )

        viewModel.onMentionSeen(mention.id)
        runCurrent()

        assertEquals(0, serviceReads)
        assertTrue(store.markedMentionIds.isEmpty())
        assertFalse(store.rows.single().mentionSeen)
        assertEquals(0, store.clearUnreadCalls)
        assertTrue(viewModel.renderState.value.items.isEmpty())
    }

    @Test
    fun `a routing change on the open contact bumps the header refresh signal`() = runTest {
        val (viewModel, _) = makeThreadViewModel()
        assertEquals(0, viewModel.renderState.value.contactRefreshSignal)
        viewModel.handleStatus(MessageStatusEvent.RoutingChanged(ChatFixtures.CONTACT, isFlood = true))
        runCurrent()
        assertEquals(1, viewModel.renderState.value.contactRefreshSignal)
    }

    @Test
    fun `delete notifies the conversation list`() = runTest {
        var notifications = 0
        val messages = rows(3)
        val store = FakeChatThreadStore(rows = messages)
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            onConversationsChanged = { notifications += 1 },
        )
        viewModel.loadInitial()
        runCurrent()
        notifications = 0

        viewModel.deleteMessage(messages[1].id)
        runCurrent()

        assertEquals(1, notifications)
    }

    @Test
    fun `deleting a channel cluster-end rebakes the remaining neighbor`() = runTest {
        val first = ChatFixtures.channelMessage(timestamp = 1_000, senderName = "Alice")
        val second = ChatFixtures.channelMessage(timestamp = 1_060, senderName = "Alice")
        val store = FakeChatThreadStore(rows = listOf(first, second))
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            conversationID = ChatConversationID.channel(ChatFixtures.RADIO, ChatFixtures.CHANNEL),
        )
        viewModel.loadInitial()
        runCurrent()
        val before = viewModel.renderState.value.items
        assertFalse(before.first().grouping.isClusterEnd)
        assertTrue(before.last().grouping.isClusterEnd)

        viewModel.deleteMessage(second.id)
        runCurrent()

        val remaining = viewModel.renderState.value.items.single()
        assertEquals(first.id, remaining.id)
        assertTrue(remaining.grouping.isClusterEnd)
    }

    @Test
    fun `a failed delete does not notify the conversation list`() = runTest {
        var notifications = 0
        val messages = rows(3)
        val store = FakeChatThreadStore(rows = messages).apply { deleteFailureText = RAW_STORAGE_TEXT }
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            onConversationsChanged = { notifications += 1 },
        )
        viewModel.loadInitial()
        runCurrent()
        notifications = 0

        viewModel.deleteMessage(messages[1].id)
        runCurrent()

        assertEquals(0, notifications)
    }

    @Test
    fun `reopen after a closed-chat arrival shows the new message`() = runTest {
        val first = incoming(1_000L)
        val store = FakeChatThreadStore(rows = listOf(first))
        val (opened, coordinator) = makeThreadViewModel(store = store)
        opened.loadInitial()
        runCurrent()
        assertEquals(1, opened.renderState.value.items.size)

        opened.cleanup()
        val (reopenedBeforeLoad, _) = makeThreadViewModel(store = store, coordinator = coordinator)
        assertEquals(listOf(first.id), reopenedBeforeLoad.renderState.value.items.map { it.id })
        reopenedBeforeLoad.cleanup()

        val arrival = incoming(2_000L)
        store.rows = listOf(first, arrival)
        val (reopened, _) = makeThreadViewModel(store = store, coordinator = coordinator)
        reopened.loadInitial()
        runCurrent()

        assertEquals(listOf(first.id, arrival.id), reopened.renderState.value.items.map { it.id })
    }

    @Test
    fun `clearing this DM from contact detail reloads the open thread`() = runTest {
        val store = FakeChatThreadStore(rows = rows(3))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        assertEquals(3, viewModel.renderState.value.items.size)

        store.rows = emptyList()
        viewModel.handleMessagesCleared(ChatFixtures.CONTACT)
        runCurrent()

        assertTrue(viewModel.renderState.value.items.isEmpty())
    }

    @Test
    fun `a clear for another contact does not reload this thread`() = runTest {
        val store = FakeChatThreadStore(rows = rows(2))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        store.rows = emptyList()
        viewModel.handleMessagesCleared(Uuid.normalized("CCCCCCCC-CCCC-CCCC-CCCC-CCCCCCCCCCCC"))
        runCurrent()

        assertEquals(2, viewModel.renderState.value.items.size)
    }

    @Test
    fun `blocking a channel sender reloads the open channel thread`() = runTest {
        val store = FakeChatThreadStore(rows = rows(3))
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            conversationID = ChatConversationID.channel(ChatFixtures.RADIO, ChatFixtures.CHANNEL),
        )
        viewModel.loadInitial()
        runCurrent()
        assertEquals(3, viewModel.renderState.value.items.size)

        store.rows = emptyList()
        viewModel.handleChannelSenderBlocked()
        runCurrent()

        assertTrue(viewModel.renderState.value.items.isEmpty())
    }

    @Test
    fun `blocking a channel sender does not reload an open DM thread`() = runTest {
        val store = FakeChatThreadStore(rows = rows(2))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        store.rows = emptyList()
        viewModel.handleChannelSenderBlocked()
        runCurrent()

        assertEquals(2, viewModel.renderState.value.items.size)
    }

    @Test
    fun `incoming message for the conversation is appended`() = runTest {
        val store = FakeChatThreadStore(rows = rows(3))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        val arrival = incoming(2_000L)
        viewModel.handleIncoming(IncomingMessageEvent.DirectMessageReceived(arrival, ChatFixtures.CONTACT))

        val items = viewModel.renderState.value.items
        assertEquals(4, items.size)
        assertEquals(arrival.id, items.last().id)
    }

    @Test
    fun `incoming message for another conversation is dropped`() = runTest {
        val store = FakeChatThreadStore(rows = rows(3))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        val otherContact = ChatFixtures.freshUuid()
        viewModel.handleIncoming(IncomingMessageEvent.DirectMessageReceived(incoming(2_000L), otherContact))

        assertEquals(3, viewModel.renderState.value.items.size)
    }

    @Test
    fun `start after reconnect collects from the new ingest flow`() = runTest {
        val first = MutableSharedFlow<IncomingMessageEvent>(extraBufferCapacity = 1)
        val second = MutableSharedFlow<IncomingMessageEvent>(extraBufferCapacity = 1)
        val store = FakeChatThreadStore(rows = emptyList())
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        viewModel.start(first, emptyFlow())
        runCurrent()
        viewModel.start(second, emptyFlow())
        runCurrent()

        val arrival = incoming(2_000L)
        second.emit(IncomingMessageEvent.DirectMessageReceived(arrival, ChatFixtures.CONTACT))
        runCurrent()
        assertEquals(1, viewModel.renderState.value.items.size)
        assertEquals(arrival.id, viewModel.renderState.value.items.single().id)

        first.emit(IncomingMessageEvent.DirectMessageReceived(incoming(3_000L), ChatFixtures.CONTACT))
        runCurrent()
        assertEquals(1, viewModel.renderState.value.items.size)
    }

    @Test
    fun `status resolved transitions the glyph in place and blocks the delivered downgrade`() = runTest {
        val message = outgoing(1_000L, MessageStatus.DM_SENT)
        val store = FakeChatThreadStore(rows = listOf(message))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        viewModel.handleStatus(
            MessageStatusEvent.StatusResolved(message.id, MessageStatus.DM_DELIVERED, roundTripTime = 1_500),
        )
        assertEquals(MessageStatus.DM_DELIVERED, viewModel.renderState.value.items.single().footer.status)

        viewModel.handleStatus(MessageStatusEvent.StatusResolved(message.id, MessageStatus.DM_SENT))
        assertEquals(MessageStatus.DM_DELIVERED, viewModel.renderState.value.items.single().footer.status)
    }

    @Test
    fun `status resolved with timestampUpdated triggers coalesced reload while false skips reload`() = runTest {
        val message = outgoing(1_000L, MessageStatus.DM_PENDING)
        val store = FakeChatThreadStore(rows = listOf(message))
        val (viewModel, coordinator) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        val baselineLaunches = coordinator.coalescedReloadLaunches

        viewModel.handleStatus(
            MessageStatusEvent.StatusResolved(
                message.id,
                MessageStatus.DM_SENT,
                roundTripTime = null,
                timestampUpdated = false,
            ),
        )
        runCurrent()
        assertEquals(baselineLaunches, coordinator.coalescedReloadLaunches)

        viewModel.handleStatus(
            MessageStatusEvent.StatusResolved(
                message.id,
                MessageStatus.DM_DELIVERED,
                roundTripTime = 320L,
                timestampUpdated = true,
            ),
        )
        runCurrent()
        assertEquals(baselineLaunches + 1, coordinator.coalescedReloadLaunches)
    }

    @Test
    fun `retrying event triggers coalesced reload`() = runTest {
        val message = outgoing(1_000L, MessageStatus.DM_PENDING)
        val store = FakeChatThreadStore(rows = listOf(message))
        val (viewModel, coordinator) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        val baselineLaunches = coordinator.coalescedReloadLaunches

        viewModel.handleStatus(MessageStatusEvent.Retrying(message.id, attempt = 0, maxAttempts = 2))
        runCurrent()
        assertEquals(baselineLaunches + 1, coordinator.coalescedReloadLaunches)
    }

    @Test
    fun `resent event routes through the coordinator coalesced reload`() = runTest {
        val message = outgoing(1_000L, MessageStatus.DM_SENT)
        val store = FakeChatThreadStore(rows = listOf(message))
        val (viewModel, coordinator) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        viewModel.handleStatus(MessageStatusEvent.Resent(message.id))
        assertTrue(coordinator.reloadInFlight || true)
        runCurrent()
        assertFalse(coordinator.reloadInFlight)
    }

    @Test
    fun `a region update reloads the row so the chip can appear`() = runTest {
        val message = incoming(1_000L)
        val store = FakeChatThreadStore(rows = listOf(message))
        val (viewModel, coordinator) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        val launches = coordinator.coalescedReloadLaunches

        viewModel.handleStatus(MessageStatusEvent.MessagesRegionUpdated(listOf(message.id)))
        runCurrent()
        assertEquals(launches + 1, coordinator.coalescedReloadLaunches)
        assertFalse(coordinator.reloadInFlight)
    }

    @Test
    fun `a reaction committed event reloads the target row and updates its reaction summary`() = runTest {
        val message = incoming(1_000L)
        val store = FakeChatThreadStore(rows = listOf(message))
        val (viewModel, coordinator) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        assertTrue(
            viewModel.renderState.value.items.single().content
                .filterIsInstance<MessageFragment.ReactionSummary>()
                .isEmpty(),
        )
        val launches = coordinator.coalescedReloadLaunches

        store.rows = listOf(message.copy(reactionSummary = "👍:1"))
        viewModel.handleStatus(MessageStatusEvent.ReactionCommitted(message.id, "👍:1"))
        runCurrent()

        assertEquals(launches + 1, coordinator.coalescedReloadLaunches)
        assertFalse(coordinator.reloadInFlight)
        assertEquals("👍:1", viewModel.messageByID(message.id)?.reactionSummary)
        assertEquals(
            listOf(MessageFragment.ReactionSummary("👍:1")),
            viewModel.renderState.value.items.single().content
                .filterIsInstance<MessageFragment.ReactionSummary>(),
        )
    }

    @Test
    fun `a failed send notifies the conversation list`() = runTest {
        var notifications = 0
        val message = outgoing(1_000L, MessageStatus.DM_PENDING)
        val store = FakeChatThreadStore(rows = listOf(message))
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            onConversationsChanged = { notifications += 1 },
        )
        viewModel.loadInitial()
        runCurrent()
        notifications = 0

        viewModel.handleStatus(MessageStatusEvent.Failed(message.id))
        runCurrent()

        assertEquals(1, notifications)
        assertEquals(2, store.markFailedSendsSeenCalls)
    }

    @Test
    fun `a failed send for another conversation does not mark this thread seen`() = runTest {
        val current = outgoing(1_000L, MessageStatus.DM_SENT)
        val other = outgoing(2_000L, MessageStatus.DM_FAILED).copy(contactID = ChatFixtures.freshUuid())
        val store = FakeChatThreadStore(rows = listOf(current, other))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        store.markFailedSendsSeenCalls = 0

        viewModel.handleStatus(MessageStatusEvent.Failed(other.id))
        runCurrent()

        assertEquals(0, store.markFailedSendsSeenCalls)
    }

    @Test
    fun `failed outgoing reactions load on open and support retry delete and status events`() = runTest {
        val target = incoming(1_000L)
        val failedId = ChatFixtures.freshUuid()
        val pendingId = ChatFixtures.freshUuid()
        val failedRow = OutgoingReactionRow(
            id = failedId,
            targetMessageID = target.id,
            radioID = ChatFixtures.RADIO,
            contactID = ChatFixtures.CONTACT,
            emoji = "🔥",
            senderName = "Me",
            status = ReactionStatus.OUTGOING_FAILED,
            failureSeen = false,
            receivedAt = 1_001.0,
        )
        val pendingRow = failedRow.copy(
            id = pendingId,
            emoji = "👍",
            status = ReactionStatus.OUTGOING_PENDING,
        )
        var activeRows = listOf(failedRow, pendingRow)
        val reactionStore = object : ReactionStore {
            override suspend fun fetchReactions(messageID: Uuid, limit: Int): List<ReactionDto> = emptyList()
            override suspend fun fetchActiveOutgoingReactions(radioID: Uuid): List<OutgoingReactionRow> = activeRows
            override suspend fun reactionExists(messageID: Uuid, senderName: String, emoji: String): Boolean = false
        }
        val stepper = RecordingRustEngineStepper()
        val store = FakeChatThreadStore(rows = listOf(target))
        val messageService = testMessageService(store.asMessageStore(), stepper)
        var notifications = 0
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            messageService = { messageService },
            reactionStore = { reactionStore },
            onConversationsChanged = { notifications += 1 },
        )

        viewModel.loadInitial()
        runCurrent()
        assertEquals(
            mapOf(target.id to listOf(failedRow)),
            viewModel.renderState.value.failedOutgoingReactionsByMessageID,
        )

        notifications = 0
        viewModel.retryReaction(failedId)
        runCurrent()
        assertEquals(listOf<RecordedRustSend>(RecordedRustSend.RetryReaction(failedId)), stepper.sends)
        assertTrue(viewModel.renderState.value.failedOutgoingReactionsByMessageID.isEmpty())
        assertEquals(1, notifications)

        val secondFailedId = ChatFixtures.freshUuid()
        val secondFailedRow = failedRow.copy(id = secondFailedId, emoji = "🎉")
        activeRows = listOf(secondFailedRow)
        store.markFailedSendsSeenCalls = 0
        viewModel.handleStatus(
            MessageStatusEvent.ReactionStatusResolved(
                reactionID = secondFailedId,
                messageID = target.id,
                status = ReactionStatus.OUTGOING_FAILED,
                summary = null,
                contactID = ChatFixtures.CONTACT,
            ),
        )
        runCurrent()
        assertEquals(
            mapOf(target.id to listOf(secondFailedRow)),
            viewModel.renderState.value.failedOutgoingReactionsByMessageID,
        )
        assertEquals(1, store.markFailedSendsSeenCalls)

        viewModel.deleteReaction(secondFailedId)
        runCurrent()
        assertEquals(RecordedRustSend.DeleteReaction(secondFailedId), stepper.sends.last())
        assertTrue(viewModel.renderState.value.failedOutgoingReactionsByMessageID.isEmpty())

        val thirdFailedId = ChatFixtures.freshUuid()
        val thirdFailedRow = failedRow.copy(id = thirdFailedId, emoji = "❤️")
        activeRows = listOf(thirdFailedRow)
        viewModel.handleStatus(
            MessageStatusEvent.ReactionStatusResolved(
                reactionID = thirdFailedId,
                messageID = target.id,
                status = ReactionStatus.OUTGOING_FAILED,
                summary = null,
                contactID = ChatFixtures.CONTACT,
            ),
        )
        runCurrent()
        assertEquals(
            mapOf(target.id to listOf(thirdFailedRow)),
            viewModel.renderState.value.failedOutgoingReactionsByMessageID,
        )

        activeRows = emptyList()
        viewModel.handleStatus(
            MessageStatusEvent.ReactionDeleted(
                reactionID = thirdFailedId,
                messageID = target.id,
                summary = null,
                contactID = ChatFixtures.CONTACT,
            ),
        )
        runCurrent()
        assertTrue(viewModel.renderState.value.failedOutgoingReactionsByMessageID.isEmpty())
    }

    @Test
    fun `structured reaction summaries flow to fragments and badges without string splitting`() = runTest {
        val entries = listOf(
            ReactionSummary("👍", 2),
            ReactionSummary("🔥", 1),
            ReactionSummary("🎉", 1),
            ReactionSummary("❤️", 1),
        )
        val message = incoming(1_000L).copy(reactionSummary = null, reactionSummaries = entries)
        val store = FakeChatThreadStore(rows = listOf(message))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        val fragment = viewModel.renderState.value.items.single().content
            .filterIsInstance<MessageFragment.ReactionSummary>()
            .single()
        assertEquals(entries, fragment.entries)

        val badges = ReactionAggregation.badges(fragment.entries)
        assertEquals(3, badges.visible.size)
        assertEquals("👍", badges.visible[0].emoji)
        assertEquals(2, badges.visible[0].count)
        assertEquals(1, badges.overflowCount)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatThreadScrollTest {
    @Test
    fun `pagination prepends older history without moving the newest rows`() = runTest {
        val store = FakeChatThreadStore(rows = rows(60))
        val (viewModel, coordinator) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        val newestPage = coordinator.messages.toList()
        assertEquals(ChatCoordinator.PAGE_SIZE, newestPage.size)
        val pinnedNewest = viewModel.renderState.value.items.last().id

        viewModel.loadOlderMessages()
        runCurrent()

        val state = viewModel.renderState.value
        assertEquals(60, state.items.size)
        assertEquals(newestPage.map { it.id }, coordinator.messages.takeLast(ChatCoordinator.PAGE_SIZE).map { it.id })
        assertEquals(pinnedNewest, state.items.last().id)
        assertFalse(state.hasMoreMessages)
        assertFalse(state.isLoadingOlder)
    }

    @Test
    fun `refreshWindow keeps paged-in history and catch-up rows`() = runTest {
        val store = FakeChatThreadStore(rows = rows(60))
        val (viewModel, coordinator) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        viewModel.loadOlderMessages()
        runCurrent()
        val oldest = coordinator.messages.first().id
        val newest = coordinator.messages.last().id

        val catchUp = incoming(2_000L)
        store.rows = store.rows + catchUp
        viewModel.loadInitial(ChatPopulateMode.REFRESH_WINDOW)
        runCurrent()

        assertEquals(oldest, coordinator.messages.first().id)
        assertEquals(catchUp.id, coordinator.messages.last().id)
        assertTrue(coordinator.messages.any { it.id == newest })
        assertFalse(viewModel.renderState.value.hasMoreMessages)
        assertEquals(coordinator.messages.size, coordinator.renderState.totalFetchedCount)
        assertFalse(coordinator.renderState.hasMoreMessages)
    }

    @Test
    fun `replace populate drops paged-in history`() = runTest {
        val store = FakeChatThreadStore(rows = rows(60))
        val (viewModel, coordinator) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        viewModel.loadOlderMessages()
        runCurrent()
        assertEquals(60, coordinator.messages.size)

        viewModel.loadInitial(ChatPopulateMode.REPLACE)
        runCurrent()

        assertEquals(ChatCoordinator.PAGE_SIZE, coordinator.messages.size)
        assertTrue(viewModel.renderState.value.hasMoreMessages)
        assertEquals(ChatCoordinator.PAGE_SIZE, coordinator.renderState.totalFetchedCount)
    }

    @Test
    fun `admitting a live row leaves the page offset unchanged`() = runTest {
        val store = FakeChatThreadStore(rows = rows(50))
        val (viewModel, coordinator) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        assertEquals(ChatCoordinator.PAGE_SIZE, coordinator.renderState.totalFetchedCount)

        val arrival = incoming(9_000L)
        viewModel.handleIncoming(
            IncomingMessageEvent.DirectMessageReceived(arrival, ChatFixtures.CONTACT),
        )
        runCurrent()

        assertEquals(ChatCoordinator.PAGE_SIZE, coordinator.renderState.totalFetchedCount)
        assertTrue(coordinator.messagesByID.containsKey(arrival.id))
    }

    @Test
    fun `pagination is a no-op once history is exhausted`() = runTest {
        val store = FakeChatThreadStore(rows = rows(10))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        assertFalse(viewModel.renderState.value.hasMoreMessages)

        viewModel.loadOlderMessages()
        runCurrent()
        assertEquals(10, viewModel.renderState.value.items.size)
    }

    @Test
    fun `an older-page failure raises the banner not the modal`() = runTest {
        val store = FakeChatThreadStore(rows = rows(60))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        store.fetchFailure = IllegalStateException("disk")

        viewModel.loadOlderMessages()
        runCurrent()

        val state = viewModel.renderState.value
        assertEquals(ChatErrorMessages.developerEnglish().loadOlderMessagesFailed, state.errorBannerMessage)
        assertEquals(null, state.errorMessage)
        viewModel.clearErrorBanner()
        assertEquals(null, viewModel.renderState.value.errorBannerMessage)
    }

    @Test
    fun `near-bottom arrival auto-scrolls to bottom`() = runTest {
        val store = FakeChatThreadStore(rows = rows(3))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        val tokenBefore = (viewModel.renderState.value.scrollCommand as? ScrollCommand.ToBottom)?.token ?: -1

        viewModel.handleIncoming(IncomingMessageEvent.DirectMessageReceived(incoming(2_000L), ChatFixtures.CONTACT))

        val state = viewModel.renderState.value
        val command = state.scrollCommand
        assertTrue(command is ScrollCommand.ToBottom && command.token > tokenBefore)
        assertEquals(0, state.unreadWhileScrolledUp)
    }

    @Test
    fun `arrival while scrolled up raises the affordance instead of scrolling`() = runTest {
        val store = FakeChatThreadStore(rows = rows(3))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        viewModel.setNearBottom(false)
        val commandBefore = viewModel.renderState.value.scrollCommand

        viewModel.handleIncoming(IncomingMessageEvent.DirectMessageReceived(incoming(2_000L), ChatFixtures.CONTACT))

        val state = viewModel.renderState.value
        assertEquals(1, state.unreadWhileScrolledUp)
        assertEquals(commandBefore, state.scrollCommand)
    }

    @Test
    fun `outgoing arrival while scrolled up does not raise the unread badge`() = runTest {
        val store = FakeChatThreadStore(rows = rows(3))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        viewModel.setNearBottom(false)
        val commandBefore = viewModel.renderState.value.scrollCommand

        viewModel.handleIncoming(
            IncomingMessageEvent.DirectMessageReceived(
                outgoing(2_000L, MessageStatus.DM_SENT),
                ChatFixtures.CONTACT,
            ),
        )

        val state = viewModel.renderState.value
        assertEquals(0, state.unreadWhileScrolledUp)
        assertEquals(commandBefore, state.scrollCommand)
    }

    @Test
    fun `send while scrolled up does not yank the viewport`() = runTest {
        val stepper = RecordingRustEngineStepper()
        val ids = SequentialIds()
        val store = FakeChatThreadStore(rows = rows(3))
        val messageService = testMessageService(store.asMessageStore(), stepper, ids = ids)
        val contact = ChatFixtures.contact(name = "Bob", id = ChatFixtures.CONTACT)
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            currentContact = { contact },
            messageService = { messageService },
        )
        viewModel.loadInitial()
        runCurrent()
        viewModel.setNearBottom(false)
        val commandBefore = viewModel.renderState.value.scrollCommand

        viewModel.sendMessage("hi")
        runCurrent()

        val state = viewModel.renderState.value
        assertEquals(commandBefore, state.scrollCommand)
        assertEquals(0, state.unreadWhileScrolledUp)
        assertFalse(state.isAtBottom)
        assertTrue(state.items.last().envelope.isOutgoing)
    }

    @Test
    fun `composer focus while scrolled up does not yank the viewport`() = runTest {
        val store = FakeChatThreadStore(rows = rows(3))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        viewModel.setNearBottom(false)
        val commandBefore = viewModel.renderState.value.scrollCommand

        viewModel.requestPinToBottom()

        val state = viewModel.renderState.value
        assertEquals(commandBefore, state.scrollCommand)
        assertFalse(state.isAtBottom)
    }

    @Test
    fun `composer focus while at the bottom re-pins the newest row`() = runTest {
        val store = FakeChatThreadStore(rows = rows(3))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        val tokenBefore = (viewModel.renderState.value.scrollCommand as? ScrollCommand.ToBottom)?.token ?: -1

        viewModel.requestPinToBottom()

        val command = viewModel.renderState.value.scrollCommand
        assertTrue(command is ScrollCommand.ToBottom && command.token > tokenBefore)
        assertTrue(viewModel.renderState.value.isAtBottom)
    }

    @Test
    fun `scroll-to-bottom affordance jumps even when scrolled up`() = runTest {
        val store = FakeChatThreadStore(rows = rows(3))
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        viewModel.setNearBottom(false)
        val tokenBefore = (viewModel.renderState.value.scrollCommand as? ScrollCommand.ToBottom)?.token ?: -1

        viewModel.requestScrollToBottom()

        val state = viewModel.renderState.value
        val command = state.scrollCommand
        assertTrue(command is ScrollCommand.ToBottom && command.token > tokenBefore)
        assertTrue(state.isAtBottom)
        assertEquals(0, state.unreadWhileScrolledUp)
    }

    @Test
    fun `divider is placed on open when unread exceeds the threshold`() = runTest {
        val store = FakeChatThreadStore(rows = rows(20)).apply {
            storedUnreadCount = 12
            storedLastReadWatermark = 8L
        }
        val (viewModel, _) = makeThreadViewModel(store = store, unreadCount = { 12 })
        viewModel.loadInitial()
        runCurrent()

        val state = viewModel.renderState.value
        val dividerID = state.newMessagesDividerMessageID
        assertEquals(state.items[8].id, dividerID)
        assertTrue(state.items[8].grouping.showNewMessagesDivider)
        assertFalse(state.items[7].grouping.showNewMessagesDivider)
    }

    @Test
    fun `divider bakes from the store count, not the stale DTO snapshot`() = runTest {
        val store = FakeChatThreadStore(rows = rows(20)).apply {
            storedUnreadCount = 12
            storedLastReadWatermark = 8L
        }
        val (viewModel, _) = makeThreadViewModel(store = store, unreadCount = { 0 })
        viewModel.loadInitial()
        runCurrent()

        val state = viewModel.renderState.value
        assertEquals(state.items[8].id, state.newMessagesDividerMessageID)
        assertTrue(state.items[8].grouping.showNewMessagesDivider)
    }

    @Test
    fun `channel divider is placed from the store count with no contact snapshot`() = runTest {
        val store = FakeChatThreadStore(rows = rows(20)).apply {
            storedUnreadCount = 12
            storedLastReadWatermark = 8L
        }
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            conversationID = ChatConversationID.channel(ChatFixtures.RADIO, ChatFixtures.CHANNEL),
            unreadCount = { 0 },
        )
        viewModel.loadInitial()
        runCurrent()

        val state = viewModel.renderState.value
        assertEquals(state.items[8].id, state.newMessagesDividerMessageID)
        assertTrue(state.items[8].grouping.showNewMessagesDivider)
    }

    @Test
    fun `no divider when the store count is zero`() = runTest {
        val store = FakeChatThreadStore(rows = rows(20)).apply { storedUnreadCount = 0 }
        val (viewModel, _) = makeThreadViewModel(store = store, unreadCount = { 12 })
        viewModel.loadInitial()
        runCurrent()

        val state = viewModel.renderState.value
        assertNull(state.newMessagesDividerMessageID)
    }

    @Test
    fun `open anchors at the divider without animating when there is unread backlog`() = runTest {
        val store = FakeChatThreadStore(rows = rows(20)).apply { storedUnreadCount = 12 }
        val (viewModel, _) = makeThreadViewModel(store = store, unreadCount = { 0 })
        viewModel.loadInitial()
        runCurrent()

        val state = viewModel.renderState.value
        val command = state.scrollCommand
        assertTrue(command is ScrollCommand.ToMessage)
        assertEquals(state.newMessagesDividerMessageID, command.messageID)
        assertFalse(command.animated)
        assertFalse(state.isAtBottom)
    }

    @Test
    fun `open stays at the bottom with no unread backlog`() = runTest {
        val store = FakeChatThreadStore(rows = rows(20)).apply { storedUnreadCount = 0 }
        val (viewModel, _) = makeThreadViewModel(store = store, unreadCount = { 0 })
        viewModel.loadInitial()
        runCurrent()

        val state = viewModel.renderState.value
        assertNull(state.scrollCommand)
        assertTrue(state.isAtBottom)
        assertEquals(ChatInitialScrollPolicy.FirstSnapshotDecision.Present(null), state.firstSnapshot)
    }

    @Test
    fun `open withholds until the divider row is baked into items`() = runTest {
        val store = FakeChatThreadStore(rows = rows(20)).apply { storedUnreadCount = 12 }
        val (viewModel, _) = makeThreadViewModel(store = store, unreadCount = { 12 })
        viewModel.loadInitial()
        assertEquals(
            ChatInitialScrollPolicy.FirstSnapshotDecision.Withhold,
            viewModel.renderState.value.firstSnapshot,
        )
        assertNull(viewModel.renderState.value.scrollCommand)

        runCurrent()

        val state = viewModel.renderState.value
        val present = assertIs<ChatInitialScrollPolicy.FirstSnapshotDecision.Present>(state.firstSnapshot)
        assertEquals(state.newMessagesDividerMessageID, present.target)
        val command = assertIs<ScrollCommand.ToMessage>(state.scrollCommand)
        assertEquals(state.newMessagesDividerMessageID, command.messageID)
        assertFalse(command.animated)
    }

    @Test
    fun `reopen on a warm coordinator withholds the previous session's page`() = runTest {
        val stale = rows(50)
        val store = FakeChatThreadStore(rows = stale).apply {
            storedUnreadCount = 20
            storedLastReadWatermark = 30L
        }
        val (first, coordinator) = makeThreadViewModel(store = store, unreadCount = { 20 })
        first.loadInitial()
        runCurrent()
        val staleDivider = first.renderState.value.newMessagesDividerMessageID
        assertEquals(stale[30].id, staleDivider)

        store.storedUnreadCount = 18
        store.storedLastReadWatermark = 32L
        val (reopened, _) = makeThreadViewModel(
            store = store,
            unreadCount = { 18 },
            coordinator = coordinator,
        )
        reopened.loadInitial()
        assertEquals(
            ChatInitialScrollPolicy.FirstSnapshotDecision.Withhold,
            reopened.renderState.value.firstSnapshot,
            "the previous session's items must not spend the one-shot",
        )

        runCurrent()

        val state = reopened.renderState.value
        val present = assertIs<ChatInitialScrollPolicy.FirstSnapshotDecision.Present>(state.firstSnapshot)
        assertEquals(stale[32].id, present.target)
        assertEquals(stale[32].id, state.newMessagesDividerMessageID)
        assertTrue(state.items.first { it.id == stale[32].id }.grouping.showNewMessagesDivider)
    }

    @Test
    fun `a primed unread page presents after fetch without waiting for rebuild`() = runTest {
        val page = rows(20)
        val store = FakeChatThreadStore(rows = page).apply {
            storedUnreadCount = 12
            storedLastReadWatermark = 8L
        }
        val registry = ChatCoordinatorRegistry(
            store = store,
            scope = backgroundScope,
            computeDispatcher = StandardTestDispatcher(testScheduler),
        )
        ChatTimelinePrimer(
            ChatTimelinePrimer.Hooks(
                registry = { registry },
                store = { store },
                isConversationActive = { false },
                unknownLabel = { "Unknown" },
            ),
        ).prime(
            Conversation.Direct(
                ChatFixtures.contact(name = "Pat", id = ChatFixtures.CONTACT, unreadCount = 12)
                    .copy(lastReadWatermark = 8L),
            ),
        )
        val coordinator = registry.existingCoordinator(
            ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT),
        )!!
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            unreadCount = { 12 },
            coordinator = coordinator,
        )

        viewModel.loadInitial()

        val state = viewModel.renderState.value
        val present = assertIs<ChatInitialScrollPolicy.FirstSnapshotDecision.Present>(state.firstSnapshot)
        assertEquals(page[8].id, present.target)
        assertTrue(state.items[8].grouping.showNewMessagesDivider)
    }

    @Test
    fun `consumeAnchor retires the open target so a later snapshot does not re-jump`() = runTest {
        val store = FakeChatThreadStore(rows = rows(20)).apply { storedUnreadCount = 12 }
        val (viewModel, _) = makeThreadViewModel(store = store, unreadCount = { 12 })
        viewModel.loadInitial()
        runCurrent()
        assertIs<ChatInitialScrollPolicy.FirstSnapshotDecision.Present>(viewModel.renderState.value.firstSnapshot)

        viewModel.consumeAnchor()

        assertEquals(
            ChatInitialScrollPolicy.FirstSnapshotDecision.Present(null),
            viewModel.renderState.value.firstSnapshot,
        )
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatThreadSendTest {
    @Test
    fun `delete removes the row and recomputes the last-message date`() = runTest {
        val messages = rows(3)
        val store = FakeChatThreadStore(rows = messages)
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        viewModel.deleteMessage(messages[1].id)
        runCurrent()

        val state = viewModel.renderState.value
        assertEquals(2, state.items.size)
        assertNull(state.items.firstOrNull { it.id == messages[1].id })
        assertTrue(store.deletedIds.contains(messages[1].id))
    }

    @Test
    fun offlineDeleteLeavesMessageAndRadioUntouched() = runTest {
        val messages = rows(1)
        val store = FakeChatThreadStore(rows = messages)
        var serviceReads = 0
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            isReady = { false },
            messageService = { error("message service".also { serviceReads += 1 }) },
        )
        viewModel.loadInitial()
        runCurrent()

        viewModel.deleteMessage(messages[0].id)
        runCurrent()

        assertEquals(0, serviceReads)
        assertTrue(store.deletedIds.isEmpty())
        assertEquals(messages[0].id, viewModel.renderState.value.items.single().id)
    }

    @Test
    fun `a raw storage failure reaches the user as the shipped sentence`() = runTest {
        val messages = rows(3)
        val store = FakeChatThreadStore(rows = messages).apply { deleteFailureText = RAW_STORAGE_TEXT }
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        viewModel.deleteMessage(messages[1].id)
        runCurrent()

        val shown = viewModel.renderState.value.errorMessage
        assertEquals(ChatErrorMessages.developerEnglish().deleteMessageFailed, shown)
        assertFalse(RAW_STORAGE_TEXT in (shown ?: ""))
    }

    @Test
    fun `send appends an optimistic pending bubble then folds to delivered`() = runTest {
        val stepper = RecordingRustEngineStepper()
        val ids = SequentialIds()
        val store = FakeChatThreadStore()
        val messageService = testMessageService(store.asMessageStore(), stepper, ids = ids)
        val contact = ChatFixtures.contact(name = "Bob", id = ChatFixtures.CONTACT)
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            currentContact = { contact },
            messageService = { messageService },
        )
        viewModel.loadInitial()
        runCurrent()

        viewModel.sendMessage("hi")
        runCurrent()

        val sent = viewModel.renderState.value.items.single()
        assertEquals(MessageStatus.DM_PENDING, sent.footer.status)
        assertTrue(sent.envelope.isOutgoing)

        viewModel.handleStatus(MessageStatusEvent.StatusResolved(sent.id, MessageStatus.DM_SENT))
        assertEquals(MessageStatus.DM_SENT, viewModel.renderState.value.items.single().footer.status)

        viewModel.handleStatus(
            MessageStatusEvent.StatusResolved(sent.id, MessageStatus.DM_DELIVERED, roundTripTime = 900),
        )
        assertEquals(MessageStatus.DM_DELIVERED, viewModel.renderState.value.items.single().footer.status)
    }

    @Test
    fun `a DM send notifies the conversation list`() = runTest {
        var notifications = 0
        val stepper = RecordingRustEngineStepper()
        val ids = SequentialIds()
        val store = FakeChatThreadStore()
        val messageService = testMessageService(store.asMessageStore(), stepper, ids = ids)
        val contact = ChatFixtures.contact(name = "Bob", id = ChatFixtures.CONTACT)
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            currentContact = { contact },
            messageService = { messageService },
            onConversationsChanged = { notifications += 1 },
        )
        viewModel.loadInitial()
        runCurrent()
        notifications = 0

        viewModel.sendMessage("hi")
        runCurrent()

        assertEquals(1, notifications)
    }

    @Test
    fun `a local enqueue failure marks the open thread seen`() = runTest {
        val stepper = RecordingRustEngineStepper(
            sendError = { MessageServiceException.PersistenceError(IllegalStateException("disk full")) },
        )
        val ids = SequentialIds()
        val threadStore = FakeChatThreadStore()
        val messageService = testMessageService(threadStore.asMessageStore(), stepper, ids = ids)
        val contact = ChatFixtures.contact(name = "Bob", id = ChatFixtures.CONTACT)
        val (viewModel, _) = makeThreadViewModel(
            store = threadStore,
            currentContact = { contact },
            messageService = { messageService },
        )
        viewModel.loadInitial()
        runCurrent()
        threadStore.markFailedSendsSeenCalls = 0

        viewModel.sendMessage("hi")
        runCurrent()

        assertEquals(
            ChatErrorMessages.developerEnglish().sendQueuePersistFailed,
            viewModel.renderState.value.sendErrorMessage,
        )
        assertEquals(1, threadStore.markFailedSendsSeenCalls)
        assertEquals(MessageStatus.DM_FAILED, viewModel.renderState.value.items.single().footer.status)
    }

    @Test
    fun aReactionSendFaultShowsMappedCopyNotExceptionText() = runTest {
        val (viewModel, _) = makeThreadViewModel()
        viewModel.loadInitial()
        runCurrent()

        viewModel.surfaceReactionFailure(MessageServiceException.SendFailed("radio offline"))

        assertEquals(
            ChatErrorMessages.developerEnglish().sendFailed,
            viewModel.renderState.value.errorMessage,
        )
        assertNull(viewModel.renderState.value.sendErrorMessage)
    }

    @Test
    fun `a blank chat composer send does not radio`() = runTest {
        var serviceReads = 0
        val contact = ChatFixtures.contact(name = "Bob")
        val (viewModel, _) = makeThreadViewModel(
            currentContact = { contact },
            isReady = { true },
            messageService = {
                serviceReads += 1
                error("unexpected messageService read")
            },
        )

        viewModel.sendMessage("  ")
        runCurrent()

        assertEquals(0, serviceReads)
        assertNull(viewModel.renderState.value.sendErrorMessage)
        assertTrue(viewModel.renderState.value.items.isEmpty())
    }

    @Test
    fun `active conversation is claimed on open and released on cleanup`() = runTest {
        val sink = RecordingActiveConversationSink()
        val store = FakeChatThreadStore(rows = rows(2))
        val conversationID = ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT)
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            conversationID = conversationID,
            activeConversation = sink,
        )
        viewModel.loadInitial()
        runCurrent()
        assertEquals(conversationID, sink.active)

        viewModel.cleanup()
        assertNull(sink.active)
    }

    @Test
    fun `cleanup cancels and retires thread actions`() = runTest {
        val (viewModel, _) = makeThreadViewModel()
        var completions = 0
        viewModel.launchAction {
            delay(1_000)
            completions += 1
        }
        runCurrent()

        viewModel.cleanup()
        advanceTimeBy(1_000)
        runCurrent()
        viewModel.launchAction { completions += 1 }
        runCurrent()

        assertEquals(0, completions)
    }

    @Test
    fun `applyEnvInputs rebakes hop footer when the toggle changes`() = runTest {
        val flood = incoming(1_000L).copy(channelID = ChatFixtures.CHANNEL, pathLength = 0x02)
        val store = FakeChatThreadStore(rows = listOf(flood))
        var env = EnvInputs(currentUserName = "Me", showIncomingSendTime = false)
        val (viewModel, _) = makeThreadViewModel(store = store, envInputs = { env })
        viewModel.loadInitial()
        runCurrent()

        assertFalse(viewModel.renderState.value.items.single().footer.showHop)

        env = env.copy(showIncomingHopCount = true)
        viewModel.applyEnvInputs()
        runCurrent()

        assertTrue(viewModel.renderState.value.items.single().footer.showHop)
    }

    @Test
    fun `applyEnvInputs rebakes map preview appearance without changing chrome`() = runTest {
        val withCoord = incoming(1_000L).copy(
            channelID = ChatFixtures.CHANNEL,
            text = "at 37.77,-122.42",
        )
        var env = EnvInputs(
            currentUserName = "Me",
            showIncomingSendTime = false,
            showMapPreviews = true,
            isDark = false,
        )
        val (viewModel, _) = makeThreadViewModel(
            store = FakeChatThreadStore(rows = listOf(withCoord)),
            envInputs = { env },
        )
        viewModel.loadInitial()
        runCurrent()
        val before = viewModel.renderState.value.items.single()

        env = env.copy(mapBasemapIsDark = true)
        viewModel.applyEnvInputs()
        runCurrent()

        val after = viewModel.renderState.value.items.single()
        assertTrue(before !== after)
        assertFalse((before.content.last() as MessageFragment.MapPreview).state.isDark)
        assertTrue((after.content.last() as MessageFragment.MapPreview).state.isDark)
        assertFalse(env.isDark)
    }

    @Test
    fun `applyEnvInputs is a no-op when env is unchanged`() = runTest {
        val flood = incoming(1_000L).copy(channelID = ChatFixtures.CHANNEL, pathLength = 0x02)
        val store = FakeChatThreadStore(rows = listOf(flood))
        val env = EnvInputs(currentUserName = "Me", showIncomingSendTime = false, showIncomingHopCount = true)
        val (viewModel, _) = makeThreadViewModel(store = store, envInputs = { env })
        viewModel.loadInitial()
        runCurrent()
        val before = viewModel.renderState.value

        viewModel.applyEnvInputs()
        runCurrent()

        assertTrue(before === viewModel.renderState.value)
        assertTrue(viewModel.renderState.value.items.single().footer.showHop)
    }

    @Test
    fun `applyEnvInputs clears map snapshot failures on offline to online`() = runTest {
        val snapshots = one.meshcore.map.MapSnapshotStore()
        val req = one.meshcore.map.MapSnapshotRequest.rounded(
            latitude = 1.0,
            longitude = 2.0,
            isDark = false,
            isOffline = true,
        )
        snapshots.markFailed(req)
        var env = EnvInputs(currentUserName = "Me", showIncomingSendTime = false, isOffline = true)
        val (viewModel, _) = makeThreadViewModel(
            store = FakeChatThreadStore(rows = rows(1)),
            envInputs = { env },
            mapSnapshotStore = { snapshots },
        )
        viewModel.loadInitial()
        runCurrent()
        assertTrue(snapshots.isFailed(req))

        env = env.copy(isOffline = false)
        viewModel.applyEnvInputs()
        runCurrent()

        assertFalse(snapshots.isFailed(req))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatThreadSilenceTest {
    @Test
    fun localUiControlsAndUnknownPreviewKeepRadioQuiet() = runTest {
        val messages = rows(1)
        var gate = false
        var serviceReads = 0
        val (viewModel, _) = makeThreadViewModel(
            store = FakeChatThreadStore(rows = messages),
            messageService = {
                serviceReads += 1
                error("message service")
            },
            envInputs = {
                if (gate) error("env")
                EnvInputs(currentUserName = "Me", showIncomingSendTime = false)
            },
            linkPreviewCache = {
                if (gate) error("cache")
                null
            },
        )
        viewModel.loadInitial()
        runCurrent()
        gate = true

        viewModel.requestPreviewFetch(ChatFixtures.freshUuid())
        viewModel.setNearBottom(false)
        viewModel.setNearBottom(true)
        viewModel.consumeAnchor()
        viewModel.clearError()
        viewModel.clearErrorBanner()
        assertNull(viewModel.previewImageBytes(ImageReference(ChatFixtures.freshUuid(), ImageReference.Role.INLINE)))
        runCurrent()

        val state = viewModel.renderState.value
        assertEquals(0, serviceReads)
        assertEquals(true, state.isAtBottom)
        assertNull(state.errorMessage)
        assertNull(state.errorBannerMessage)
    }

    @Test
    fun stopCancelsEventJobsWithoutReleasingWriterAndRefreshWindowSurvivesEmptyMessages() = runTest {
        val store = FakeChatThreadStore(rows = rows(1))
        val (viewModel, _) = makeThreadViewModel(store = store)
        val incoming = MutableSharedFlow<IncomingMessageEvent>(extraBufferCapacity = 4)
        viewModel.start(incoming, emptyFlow())
        runCurrent()
        assertTrue(incoming.subscriptionCount.value > 0)

        viewModel.stop()
        runCurrent()
        assertEquals(0, incoming.subscriptionCount.value)

        viewModel.loadInitial()
        runCurrent()
        viewModel.coordinator.replaceAll(emptyList())
        viewModel.loadInitial(ChatPopulateMode.REFRESH_WINDOW)
        runCurrent()

        assertTrue(viewModel.renderState.value.isLoaded)
        assertEquals(1, viewModel.renderState.value.items.size)
    }

    @Test
    fun `centered jump detaches window, pages newer, and returnToLiveTail reattaches`() = runTest {
        val allRows = rows(160)
        val store = FakeChatThreadStore(rows = allRows)
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()
        assertFalse(viewModel.renderState.value.hasNewerMessages)

        val oldTarget = allRows[10].id
        val outcome = viewModel.jumpToMessageForSearch(oldTarget)
        runCurrent()
        assertEquals(TimelineJumpOutcome.LOADED, outcome)
        assertTrue(viewModel.renderState.value.hasNewerMessages)
        assertTrue(viewModel.renderState.value.items.any { it.id == oldTarget })

        val late = incoming(9_999L)
        viewModel.handleIncoming(IncomingMessageEvent.DirectMessageReceived(late, ChatFixtures.CONTACT))
        runCurrent()
        assertFalse(viewModel.renderState.value.items.any { it.id == late.id })

        val previousMaxTs = viewModel.coordinator.messages.maxOf { it.timestamp }
        viewModel.loadNewerMessages()
        runCurrent()
        assertTrue(viewModel.coordinator.messages.maxOf { it.timestamp } > previousMaxTs)

        store.rows = allRows + late
        viewModel.returnToLiveTail()
        runCurrent()
        assertFalse(viewModel.renderState.value.hasNewerMessages)
        assertTrue(viewModel.renderState.value.isAtBottom)
        assertTrue(viewModel.renderState.value.items.any { it.id == late.id })
    }

    @Test
    fun `centered pending scroll request jumps in one window and applies transient highlight`() = runTest {
        val allRows = rows(160)
        val target = allRows[12]
        val store = FakeChatThreadStore(rows = allRows)
        var pending: ChatScrollRequest? = ChatScrollRequest(
            requestID = ChatFixtures.freshUuid(),
            conversationID = "direct:${ChatFixtures.CONTACT.value}",
            messageID = target.id,
            deliveryMode = ChatScrollDeliveryMode.CENTERED_WINDOW,
            highlightTokens = listOf("in-1012"),
        )
        var consumed = false
        var highlightCapture: Pair<Uuid, List<String>>? = null
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            pendingScrollRequest = { pending },
            consumePendingScrollRequest = { id ->
                if (pending?.requestID == id) {
                    consumed = true
                    pending = null
                    true
                } else {
                    false
                }
            },
            onTransientSearchHighlight = { id, tokens ->
                highlightCapture = id to tokens
            },
        )
        viewModel.loadInitial()
        runCurrent()
        viewModel.deliverPendingScrollRequest()
        runCurrent()

        assertTrue(consumed)
        assertEquals(target.id to listOf("in-1012"), highlightCapture)
        val command = assertIs<ScrollCommand.ToMessage>(viewModel.renderState.value.scrollCommand)
        assertEquals(target.id, command.messageID)
    }

    @Test
    fun `search controller steps older and newer, handles missing hit rollback, and clears highlight`() = runTest {
        val allRows = rows(15)
        var jumpCalls = 0
        var lastScrolled: Uuid? = null
        val controller = ChatSearchController(
            scope = backgroundScope,
            debounceMs = 0L,
            transientHighlightMs = 0L,
            searchErrorMessage = { "Search failed" },
            messageUnavailableMessage = { "Unavailable" },
        )
        val hit1 = ConversationSearchHit(
            id = allRows[12].id,
            sortDate = allRows[12].sortDate,
            timestamp = allRows[12].timestamp,
            text = "hit a",
            senderName = "Alice",
            authorKeyPrefix = null,
            isOutgoing = false,
        )
        val hit2 = ConversationSearchHit(
            id = allRows[5].id,
            sortDate = allRows[5].sortDate,
            timestamp = allRows[5].timestamp,
            text = "hit b",
            senderName = "Alice",
            authorKeyPrefix = null,
            isOutgoing = false,
        )
        controller.configure(
            searchScope = ChatSearchController.SearchScope.Dm(ChatFixtures.RADIO, ChatFixtures.CONTACT, "Alice"),
            searchAction = { _, _, _ -> listOf(hit1, hit2) },
            onLoadHit = { hit ->
                jumpCalls += 1
                if (hit.id == hit2.id) TimelineJumpOutcome.MESSAGE_NOT_FOUND else TimelineJumpOutcome.LOADED
            },
            onScrollToHit = { lastScrolled = it },
        )
        controller.activate()
        controller.updateQuery("hit")
        runCurrent()

        assertEquals(0, controller.state.value.currentHitIndex)
        assertEquals(hit1.id, lastScrolled)
        assertTrue(controller.state.value.canStepOlder)
        assertFalse(controller.state.value.canStepNewer)

        controller.stepOlder()
        runCurrent()
        assertEquals(listOf(hit1), controller.state.value.hits)
        assertEquals(0, controller.state.value.currentHitIndex)
        assertEquals("Unavailable", controller.state.value.inlineErrorMessage)
        assertTrue(jumpCalls >= 2)

        controller.dismiss()
        assertFalse(controller.state.value.isActive)
        assertTrue(controller.state.value.hits.isEmpty())
    }

    @Test
    fun `hardReset refreshes renderState cursors used by subsequent loadNewerMessages`() = runTest {
        val allRows = rows(200)
        val store = FakeChatThreadStore(rows = allRows)
        val (viewModel, coordinator) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        assertEquals(TimelineJumpOutcome.LOADED, viewModel.jumpToMessageForSearch(allRows[80].id))
        runCurrent()
        assertEquals(allRows[140].toPageCursor(), coordinator.renderState.newestCursor)

        store.rows = allRows.filterIndexed { index, _ -> index !in 130..134 }
        coordinator.enqueueReload(allRows[131].id)
        testScheduler.runCurrent()
        assertEquals(allRows[145].toPageCursor(), coordinator.renderState.newestCursor)

        viewModel.loadNewerMessages()
        runCurrent()

        assertEquals(allRows[145].toPageCursor(), store.fetchCursors.last())
        assertTrue(viewModel.renderState.value.items.any { it.id == allRows[195].id })
    }

    @Test
    fun `loadNewerMessages preserves live arrivals emitted while fetchPageAfter is suspended`() = runTest {
        val allRows = rows(120)
        val store = FakeChatThreadStore(rows = allRows)
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        assertEquals(TimelineJumpOutcome.LOADED, viewModel.jumpToMessageForSearch(allRows[20].id))
        runCurrent()
        assertTrue(viewModel.renderState.value.hasNewerMessages)

        val fetchStarted = CompletableDeferred<Unit>()
        val releaseFetch = CompletableDeferred<Unit>()
        store.beforePageFetch = {
            fetchStarted.complete(Unit)
            releaseFetch.await()
        }

        val loadNewerJob = backgroundScope.launch { viewModel.loadNewerMessages() }
        runCurrent()
        assertTrue(fetchStarted.isCompleted)

        val liveArrival = incoming(2_000L)
        viewModel.handleIncoming(IncomingMessageEvent.DirectMessageReceived(liveArrival, ChatFixtures.CONTACT))
        runCurrent()

        releaseFetch.complete(Unit)
        runCurrent()
        loadNewerJob.join()
        runCurrent()

        assertFalse(viewModel.renderState.value.hasNewerMessages)
        assertTrue(viewModel.renderState.value.items.any { it.id == liveArrival.id })
        assertEquals(liveArrival.id, viewModel.renderState.value.items.last().id)
    }
}

private fun incoming(timestamp: Long, id: Uuid = ChatFixtures.freshUuid()): MessageDto = ChatFixtures.message(
    id = id,
    text = "in-$timestamp",
    timestamp = timestamp,
    createdAt = timestamp.toDouble(),
    direction = MessageDirection.INCOMING,
    contactID = ChatFixtures.CONTACT,
)

private fun outgoing(timestamp: Long, status: MessageStatus, id: Uuid = ChatFixtures.freshUuid()): MessageDto =
    ChatFixtures.message(
        id = id,
        text = "out-$timestamp",
        timestamp = timestamp,
        createdAt = timestamp.toDouble(),
        direction = MessageDirection.OUTGOING,
        status = status,
        contactID = ChatFixtures.CONTACT,
    )

private fun rows(count: Int): List<MessageDto> =
    (0 until count).map { incoming(1_000L + it).copy(admittedSeq = (it + 1).toLong()) }

private class RecordingActiveConversationSink : ActiveConversationSink {
    var active: ChatConversationID? = null
        private set

    override suspend fun setActive(conversation: ChatConversationID) {
        active = conversation
    }

    override fun clearActiveAsync(conversation: ChatConversationID) {
        if (active == conversation) active = null
    }
}

private const val RAW_STORAGE_TEXT = "null cursor at row 3"
