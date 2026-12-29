package one.meshcore.chat.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatDraftEditors
import one.meshcore.chat.ComposerViewModel
import one.meshcore.chat.DraftStore
import one.meshcore.chat.FakeChatThreadStore
import one.meshcore.chat.loadInitial
import one.meshcore.chat.makeThreadViewModel
import one.meshcore.contact.ContactServiceEvent
import one.meshcore.model.Uuid
import one.meshcore.notification.ActiveConversationState
import one.meshcore.notification.NotificationActiveConversationSink
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.RecordingPoster
import one.meshcore.notification.clearActiveChannel
import one.meshcore.notification.clearActiveContact
import one.meshcore.notification.setActiveChannel
import one.meshcore.notification.setActiveContact
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.remotenode.testUuid
import one.meshcore.testing.chat.ChatFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ChatThreadRootStateTest {
    @Test
    fun threadHeaderTitlePrefersLiveContactThenChannelThenFallback() {
        val named = ChatFixtures.contact(name = "Alice")
        assertEquals("Alice", threadHeaderTitle(named, null, "fallback", ::unnamedChannelName))
        assertEquals("Al", threadHeaderTitle(named.copy(nickname = "Al"), null, "fallback", ::unnamedChannelName))
        val channel = ChatFixtures.channel(name = "Ops")
        assertEquals("Ops", threadHeaderTitle(null, channel, "fallback", ::unnamedChannelName))
        assertEquals(
            "Renamed",
            threadHeaderTitle(null, channel.copy(name = "Renamed"), "fallback", ::unnamedChannelName),
        )
        assertEquals(
            "Canal 2",
            threadHeaderTitle(null, channel.copy(name = "", slotIndex = 2), "fallback") {
                "Canal $it"
            },
        )
        assertEquals("fallback", threadHeaderTitle(null, null, "fallback", ::unnamedChannelName))
    }

    @Test
    fun clearedContactsOnlyForwardClears() = runBlocking {
        val cleared = mutableListOf<Uuid>()
        collectClearedContacts(events = null, onCleared = { cleared += it })
        val events = Channel<ContactServiceEvent>(Channel.UNLIMITED)
        events.trySend(ContactServiceEvent.NodeDeleted)
        events.trySend(ContactServiceEvent.MessagesCleared(testUuid(3)))
        events.close()
        collectClearedContacts(events = events.consumeAsFlow(), onCleared = { cleared += it })
        assertEquals(listOf(testUuid(3)), cleared.toList())
    }

    @Test
    fun canceledClearedContactCollectorClosesItsSubscription() = runTest {
        val events = Channel<ContactServiceEvent>(Channel.UNLIMITED)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            collectClearedContacts(events.consumeAsFlow()) {}
        }
        job.cancelAndJoin()
        try {
            assertTrue(events.trySend(ContactServiceEvent.NodeDeleted).isClosed)
        } finally {
            events.cancel()
        }
    }

    @Test
    fun failedClearedContactCallbackClosesSubscriptionAndRethrowsSameFailure() = runTest {
        val events = Channel<ContactServiceEvent>(Channel.UNLIMITED)
        events.trySend(ContactServiceEvent.MessagesCleared(testUuid(3)))
        events.trySend(ContactServiceEvent.NodeDeleted)
        val failure = IllegalStateException("reload failed")
        val caught = assertFailsWith<IllegalStateException> {
            collectClearedContacts(events.consumeAsFlow()) { throw failure }
        }
        assertSame(failure, caught)
        try {
            assertTrue(events.tryReceive().isClosed)
            assertTrue(events.trySend(ContactServiceEvent.NodeDeleted).isClosed)
        } finally {
            events.cancel()
        }
    }

    @Test
    fun collectionStartsOnlyWhenAllowedAndRefreshesWhenLoaded() = runBlocking {
        val calls = mutableListOf<String>()
        startThreadCollection(
            canCollect = false,
            isLoaded = true,
            start = { calls += "start" },
            refresh = { calls += "refresh" },
            stop = { calls += "stop" },
        )
        startThreadCollection(
            canCollect = true,
            isLoaded = false,
            start = { calls += "start" },
            refresh = { calls += "refresh" },
            stop = { calls += "stop" },
        )
        startThreadCollection(
            canCollect = true,
            isLoaded = true,
            start = { calls += "start" },
            refresh = { calls += "refresh" },
            stop = { calls += "stop" },
        )
        assertEquals(listOf("stop", "start", "start", "refresh"), calls.toList())
    }

    @Test
    fun liveContactFollowsTheRouteThenReloads() = runBlocking {
        var current: String? = null
        val assigned = mutableListOf<String?>()
        collectLiveContact(
            LiveContactLoad(
                contact = "Ada",
                id = null,
                current = { current },
                load = { "loaded" },
                invalidations = flow { emit(Unit) },
                assign = {
                    current = it
                    assigned.add(it)
                },
            ),
        )
        assertTrue(assigned.isEmpty())
        collectLiveContact(
            LiveContactLoad(
                contact = "Ada",
                id = testUuid(1),
                current = { current },
                load = { "loaded" },
                invalidations = flow { emit(Unit) },
                assign = {
                    current = it
                    assigned.add(it)
                },
            ),
        )
        assertEquals(listOf("Ada", "loaded", "loaded"), assigned.toList())
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatThreadTeardownTest {
    private val conversation = ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT)

    @Test
    fun `leaving a thread releases the claim and persists the draft after the screen scope dies`() = runTest {
        val activeConversation = ActiveConversationState()
        val coordinator = coordinator(activeConversation)
        val appScope = scope()
        val screenScope = scope()
        val drafts = DraftStore.create(InMemoryPreferencesStore())
        val owners = ChatDraftEditors(drafts, backgroundScope)
        val composer = ComposerViewModel(
            scope = screenScope,
            draftEditor = owners.editor(conversation),
            maxBytes = MAX_BYTES,
            onSend = {},
        )
        val (viewModel, _) = makeThreadViewModel(
            store = FakeChatThreadStore(),
            conversationID = conversation,
            activeConversation = NotificationActiveConversationSink(coordinator, appScope),
            viewModelScope = screenScope,
        )

        viewModel.loadInitial()
        testScheduler.advanceUntilIdle()
        assertEquals(ChatFixtures.CONTACT, activeConversation.activeContactID())

        composer.setText(TYPED)

        disposeChatThread(teardownScope = appScope, composer = composer, viewModel = viewModel)
        screenScope.cancel()
        testScheduler.advanceUntilIdle()

        assertNull(activeConversation.activeContactID())
        assertEquals(TYPED, drafts.draft(conversation))
        appScope.cancel()
    }

    @Test
    fun `clearing the composer before teardown does not re-save a draft on a vacated slot`() = runTest {
        val appScope = scope()
        val screenScope = scope()
        val drafts = DraftStore.create(InMemoryPreferencesStore())
        val owners = ChatDraftEditors(drafts, backgroundScope)
        val composer = ComposerViewModel(
            scope = screenScope,
            draftEditor = owners.editor(conversation),
            maxBytes = MAX_BYTES,
            onSend = {},
        )
        val (viewModel, _) = makeThreadViewModel(
            store = FakeChatThreadStore(),
            conversationID = conversation,
            viewModelScope = screenScope,
        )

        composer.setText(TYPED)
        composer.setText("")
        disposeChatThread(teardownScope = appScope, composer = composer, viewModel = viewModel)
        screenScope.cancel()
        testScheduler.advanceUntilIdle()

        assertNull(drafts.draft(conversation))
        appScope.cancel()
    }

    @Test
    fun `a background pulse flushes the composer draft inside the debounce window`() = runTest {
        val drafts = DraftStore.create(InMemoryPreferencesStore())
        val owners = ChatDraftEditors(drafts, backgroundScope)
        val composer = ComposerViewModel(
            scope = backgroundScope,
            draftEditor = owners.editor(conversation),
            maxBytes = MAX_BYTES,
            onSend = {},
        )
        composer.setText(TYPED)
        composer.flushDraft()
        testScheduler.advanceUntilIdle()
        assertEquals(TYPED, drafts.draft(conversation))
    }

    @Test
    fun `a stale DM teardown does not un-claim the conversation that just opened`() = runTest {
        val activeConversation = ActiveConversationState()
        val coordinator = coordinator(activeConversation)
        val other = ChatFixtures.freshUuid()

        coordinator.setActiveContact(ChatFixtures.CONTACT)
        coordinator.setActiveContact(other)
        coordinator.clearActiveContact(ChatFixtures.CONTACT)

        assertEquals(other, activeConversation.activeContactID())

        coordinator.clearActiveContact(other)
        assertNull(activeConversation.activeContactID())
    }

    @Test
    fun `a stale channel teardown does not un-claim the conversation that just opened`() = runTest {
        val activeConversation = ActiveConversationState()
        val coordinator = coordinator(activeConversation)

        coordinator.setActiveChannel(ChatFixtures.RADIO, CHANNEL_LEFT)
        coordinator.setActiveContact(ChatFixtures.CONTACT)
        coordinator.clearActiveChannel(ChatFixtures.RADIO, CHANNEL_LEFT)

        assertEquals(ChatFixtures.CONTACT, activeConversation.activeContactID())
    }

    @Test
    fun `a channel teardown releases the slot it still owns`() = runTest {
        val activeConversation = ActiveConversationState()
        val coordinator = coordinator(activeConversation)

        coordinator.setActiveChannel(ChatFixtures.RADIO, CHANNEL_LEFT)
        coordinator.clearActiveChannel(ChatFixtures.RADIO, CHANNEL_LEFT)

        assertNull(activeConversation.activeChannel())
    }

    private fun TestScope.coordinator(state: ActiveConversationState) = NotificationCoordinator(
        poster = RecordingPoster(),
        activeConversation = state,
        scope = backgroundScope,
        now = { 0.0 },
    )

    private fun TestScope.scope() = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))

    private companion object {
        const val TYPED = "holding at the north trailhead"
        const val MAX_BYTES = 150
        val CHANNEL_LEFT = Uuid.normalized("C0000000-0000-0000-0000-000000000003")
    }
}

private fun unnamedChannelName(index: Int): String = "Canal $index"

class ConversationListInvalidationTest {
    @Test
    fun twoBumpsReloadAndPrewarm() = runTest {
        val reloads = Counter()
        val prewarms = Counter()
        collectConversationListInvalidations(
            twoBumps(),
            reload = { reloads.increment() },
            prewarm = { prewarms.increment() },
        )
        assertEquals(2, reloads.value)
        assertEquals(2, prewarms.value)
    }

    @Test
    fun aPreviewFaultStillReloadsTheNextBump() = runTest {
        val reloads = Counter()
        val prewarms = Counter()
        collectConversationListInvalidations(
            twoBumps(),
            reload = { reloads.increment() },
            prewarm = {
                prewarms.increment()
                if (prewarms.value == 1) error("preview locked")
            },
        )
        assertEquals(2, reloads.value)
        assertEquals(2, prewarms.value)
    }

    @Test
    fun aCancelledPreviewReadDoesNotReloadTheNextBump() = runTest {
        val reloads = Counter()
        val prewarms = Counter()
        val cancelled = CancellationException("stopped")
        val thrown = assertFailsWith<CancellationException> {
            collectConversationListInvalidations(
                twoBumps(),
                reload = { reloads.increment() },
                prewarm = {
                    prewarms.increment()
                    if (prewarms.value == 1) throw cancelled
                },
            )
        }
        assertSame(cancelled, thrown)
        assertEquals(1, reloads.value)
        assertEquals(1, prewarms.value)
    }

    private fun twoBumps() = flow {
        emit(Unit)
        emit(Unit)
    }
}

private class Counter {
    var value: Int = 0
        private set

    fun increment() {
        value += 1
    }
}
