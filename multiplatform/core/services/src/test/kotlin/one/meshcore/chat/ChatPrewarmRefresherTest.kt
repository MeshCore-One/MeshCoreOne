package one.meshcore.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.avatar.avatarMemoryCacheKey
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustChatThreadStore
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatPrewarmRefresherTest {
    private class ObservingStore(private val delegate: ChatCoordinatorStore) : ChatCoordinatorStore by delegate {
        var lastDirectLimit: Int? = null

        override suspend fun fetchDirectMessages(contactID: Uuid, limit: Int, offset: Int): List<MessageDto> {
            lastDirectLimit = limit
            return delegate.fetchDirectMessages(contactID, limit, offset)
        }

        override suspend fun fetchMessageWindow(
            conversation: ChatConversationID,
            anchorSortDate: Double?,
            floorLimit: Int,
        ): MessageWindow {
            if (conversation.conversation is ChatConversationID.ConversationKey.Dm) {
                lastDirectLimit = floorLimit
            }
            return delegate.fetchMessageWindow(conversation, anchorSortDate, floorLimit)
        }
    }

    private suspend inline fun TestScope.withStore(
        messages: List<MessageDto> = emptyList(),
        channelID: Uuid? = null,
        block: suspend (ObservingStore, ChatCoordinatorRegistry) -> Unit,
    ) {
        TestRustRuntime("mc1-prewarm-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = ChatFixtures.RADIO, publicKey = ByteArray(32) { 0x01 })),
                contacts = listOf(ChatFixtures.contact(name = "Pat", id = ChatFixtures.CONTACT)),
                channels = channelID?.let { listOf(ChatFixtures.channel(name = "ops", id = it)) } ?: emptyList(),
                messages = messages,
            )
            val store = ObservingStore(RustChatThreadStore({ ChatFixtures.RADIO }, runtime.hostProvider))
            val registry = ChatCoordinatorRegistry(store, backgroundScope)
            block(store, registry)
        }
    }

    @Test
    fun existingCoordinatorIsAPureLookup() = runTest {
        withStore { _, registry ->
            val id = ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT)
            assertNull(registry.existingCoordinator(id))
            val created = registry.coordinator(id)
            assertTrue(registry.existingCoordinator(id) === created)
        }
    }

    @Test
    fun aDirectArrivalReplacesAWarmCoordinatorTailAndIgnoresColdOrActiveOrMissing() = runTest {
        val old = ChatFixtures.dmMessage(timestamp = 1_000, createdAt = 1_000.0)
        val fresh = ChatFixtures.dmMessage(timestamp = 2_000, createdAt = 2_000.0)
        withStore(messages = listOf(old, fresh)) { store, registry ->
            val id = ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT)

            val coldRefresher = ChatPrewarmRefresher(hooks(registry, store), backgroundScope, debounceMs = 0L)
            coldRefresher.noteDirectMessage(ChatFixtures.RADIO, ChatFixtures.CONTACT)
            runCurrent()
            assertNull(registry.existingCoordinator(id))

            val coordinator = registry.coordinator(id)
            coordinator.replaceAll(listOf(old))

            ChatPrewarmRefresher(
                hooks(registry, store, options = HookOptions(conversation = { null })),
                backgroundScope,
                debounceMs = 0L,
            ).noteDirectMessage(ChatFixtures.RADIO, ChatFixtures.CONTACT)
            ChatPrewarmRefresher(
                hooks(registry, store, options = HookOptions(isActive = { true })),
                backgroundScope,
                debounceMs = 0L,
            ).noteDirectMessage(ChatFixtures.RADIO, ChatFixtures.CONTACT)
            runCurrent()
            assertEquals(listOf(old.id), coordinator.messages.map { it.id })

            val unread = 80
            val env = EnvInputs(
                currentUserName = "OpsRadio",
                showIncomingSendTime = false,
                incomingPathLabels = MessagePathLabels(direct = "Directo", flood = "Inundación"),
            )
            val refresher = ChatPrewarmRefresher(
                hooks(registry, store, options = HookOptions(unreadCount = { unread }, envInputs = { env })),
                backgroundScope,
                debounceMs = 0L,
            )
            refresher.noteDirectMessage(ChatFixtures.RADIO, ChatFixtures.CONTACT)
            runCurrent()

            assertEquals(listOf(old.id, fresh.id), coordinator.messages.map { it.id })
            assertEquals(ChatCoordinator.initialPageSize(unread), store.lastDirectLimit)
            assertEquals("Inundación", coordinator.renderState.items.last().footer.formattedPath)
            assertTrue(refresher.inFlightIds().isEmpty())
        }
    }

    @Test
    fun aBackgroundArrivalEvictsAClosedWarmCoordinatorButKeepsTheOpenThread() = runTest {
        withStore { store, registry ->
            val closed = ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT)
            val open = ChatConversationID.channel(ChatFixtures.RADIO, OPEN_CHANNEL)
            registry.coordinator(closed).replaceAll(listOf(ChatFixtures.dmMessage(timestamp = 1_000)))
            val openCoordinator = registry.coordinator(open)
            openCoordinator.replaceAll(listOf(ChatFixtures.dmMessage(timestamp = 1_000)))

            val refresher = ChatPrewarmRefresher(
                hooks = hooks(
                    registry,
                    store,
                    options = HookOptions(isActive = { it == open }, isInForeground = { false }),
                ),
                scope = backgroundScope,
                debounceMs = 0L,
            )
            refresher.noteDirectMessage(ChatFixtures.RADIO, ChatFixtures.CONTACT)
            refresher.noteChannelMessage(ChatFixtures.RADIO, OPEN_CHANNEL)
            runCurrent()

            assertNull(registry.existingCoordinator(closed))
            assertTrue(registry.existingCoordinator(open) === openCoordinator)
            assertNull(store.lastDirectLimit)
        }
    }

    @Test
    fun aChannelArrivalReplacesWarmTailAndWarmsSenderTables() = runTest {
        ChannelSenderTableStore.withIsolatedStorageSuspending {
            val old = ChatFixtures.message(
                channelID = CHANNEL_ID,
                contactID = null,
                status = MessageStatus.CHANNEL_SENT,
                timestamp = 1_000,
                createdAt = 1_000.0,
            )
            val fresh = ChatFixtures.message(
                channelID = CHANNEL_ID,
                contactID = null,
                status = MessageStatus.CHANNEL_SENT,
                timestamp = 2_000,
                createdAt = 2_000.0,
            )
            withStore(messages = listOf(old, fresh), channelID = CHANNEL_ID) { store, registry ->
                val id = ChatConversationID.channel(ChatFixtures.RADIO, CHANNEL_ID)
                val coordinator = registry.coordinator(id)
                coordinator.replaceAll(listOf(old))
                val bytes = byteArrayOf(1, 2, 3, 4)
                val contact = ChatFixtures.contact(name = "Maya", id = ChatFixtures.CONTACT)
                    .copy(avatarImageData = bytes, avatarCacheKey = avatarMemoryCacheKey(bytes))

                val refresher = ChatPrewarmRefresher(
                    hooks = hooks(registry, store, options = HookOptions(loadContacts = { listOf(contact) })),
                    scope = backgroundScope,
                    debounceMs = 0L,
                )
                refresher.noteChannelMessage(ChatFixtures.RADIO, CHANNEL_ID)
                runCurrent()

                assertEquals(listOf(old.id, fresh.id), coordinator.messages.map { it.id })
                val tables = ChannelSenderTableStore.tables(ChatFixtures.RADIO)
                assertEquals(contact.id, tables.contacts.single().id)
                assertEquals(avatarMemoryCacheKey(bytes), tables.incomingAvatars["maya"]?.avatarHash)
            }
        }
    }

    @Test
    fun debounceCoalescesBurstAndCancelPendingStopsRefresh() = runTest {
        val old = ChatFixtures.dmMessage(timestamp = 1_000, createdAt = 1_000.0)
        val fresh = ChatFixtures.dmMessage(timestamp = 2_000, createdAt = 2_000.0)
        withStore(messages = listOf(old, fresh)) { store, registry ->
            val id = ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT)
            val coordinator = registry.coordinator(id)
            coordinator.replaceAll(listOf(old))
            val refresher = ChatPrewarmRefresher(hooks(registry, store), backgroundScope, debounceMs = 250L)

            refresher.noteDirectMessage(ChatFixtures.RADIO, ChatFixtures.CONTACT)
            refresher.noteDirectMessage(ChatFixtures.RADIO, ChatFixtures.CONTACT)
            runCurrent()
            assertEquals(setOf(id), refresher.inFlightIds())

            refresher.cancelPending()
            advanceTimeBy(250L)
            runCurrent()
            assertTrue(refresher.inFlightIds().isEmpty())
            assertEquals(listOf(old), coordinator.messages)

            refresher.noteDirectMessage(ChatFixtures.RADIO, ChatFixtures.CONTACT)
            advanceTimeBy(250L)
            runCurrent()
            assertTrue(refresher.inFlightIds().isEmpty())
            assertEquals(listOf(old.id, fresh.id), coordinator.messages.map { it.id })
        }
    }

    private data class HookOptions(
        val isActive: (ChatConversationID) -> Boolean = { false },
        val unreadCount: (ChatConversationID) -> Int = { 0 },
        val conversation: (suspend (ChatConversationID) -> Conversation?)? = null,
        val loadContacts: suspend (Uuid) -> List<ContactDto> = { emptyList() },
        val envInputs: suspend () -> EnvInputs = { EnvInputs.DEFAULT },
        val unknownLabel: suspend () -> String = { "Unknown" },
        val isInForeground: suspend () -> Boolean = { true },
    )

    private fun hooks(
        registry: ChatCoordinatorRegistry,
        store: ChatCoordinatorStore,
        options: HookOptions = HookOptions(),
    ) = ChatPrewarmRefresher.Hooks(
        registry = { registry },
        store = { store },
        isConversationActive = options.isActive,
        conversation = options.conversation ?: { id ->
            synthesizedConversation(id, options.unreadCount(id))
        },
        loadContacts = options.loadContacts,
        envInputs = options.envInputs,
        unknownLabel = options.unknownLabel,
        isInForeground = options.isInForeground,
    )

    private fun synthesizedConversation(id: ChatConversationID, unreadCount: Int): Conversation? =
        when (val key = id.conversation) {
            is ChatConversationID.ConversationKey.Dm ->
                Conversation.Direct(
                    ChatFixtures.contact(name = "Pat", id = key.contactID, unreadCount = unreadCount),
                )
            is ChatConversationID.ConversationKey.Channel ->
                Conversation.Channel(
                    ChatFixtures.channel(name = "ops", id = key.channelID, unreadCount = unreadCount),
                )
        }

    private companion object {
        val OPEN_CHANNEL = Uuid.normalized("C0000000-0000-0000-0000-000000000003")
        val CHANNEL_ID = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
    }
}
