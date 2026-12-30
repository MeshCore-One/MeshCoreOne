package one.meshcore.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.avatar.avatarMemoryCacheKey
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.chat.reactions.ReactionParser
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustChatThreadStore
import one.meshcore.rustffi.PublicKey
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatTimelinePrimerTest {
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
        block: suspend (TestRustRuntime, ObservingStore, ChatCoordinatorRegistry) -> Unit,
    ) {
        TestRustRuntime("mc1-primer-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = ChatFixtures.RADIO, publicKey = ByteArray(32) { 0x01 })),
                contacts = listOf(ChatFixtures.contact(name = "Pat", id = ChatFixtures.CONTACT)),
                channels = channelID?.let { listOf(ChatFixtures.channel(name = "ops", id = it)) } ?: emptyList(),
                messages = messages,
            )
            val store = ObservingStore(RustChatThreadStore({ ChatFixtures.RADIO }, runtime.hostProvider))
            val registry = ChatCoordinatorRegistry(store, backgroundScope)
            block(runtime, store, registry)
        }
    }

    @Test
    fun primingADirectChatLoadsPageZeroIntoANewCoordinator() = runTest {
        val page = listOf(ChatFixtures.dmMessage(timestamp = 2_000, createdAt = 2_000.0))
        withStore(messages = page) { _, store, registry ->
            val conversation = Conversation.Direct(ChatFixtures.contact(name = "Pat", id = ChatFixtures.CONTACT))

            ChatTimelinePrimer(hooks(registry, store)).prime(conversation)

            val coordinator = registry.existingCoordinator(
                ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT),
            )
            assertTrue(coordinator != null)
            assertEquals(ChatRenderState.LoadPhase.LOADED, coordinator!!.renderState.phase)
            assertEquals(page.map { it.id }, coordinator.messages.map { it.id })
            assertEquals(page.size, coordinator.renderState.totalFetchedCount)
            assertFalse(coordinator.renderState.hasMoreMessages)
            assertFalse(coordinator.renderState.isLoadingOlder)
            assertEquals(page.map { it.id }, coordinator.renderState.items.map { it.id })
        }
    }

    @Test
    fun primingHidesASentOutgoingReactionFromBakedItems() = runTest {
        val visible = ChatFixtures.dmMessage(timestamp = 1_000, createdAt = 1_000.0)
        val sentReaction = ChatFixtures.message(
            text = ReactionParser.buildDmReactionText("👍", "meet", 1_700_000_000L),
            timestamp = 2_000,
            createdAt = 2_000.0,
            direction = MessageDirection.OUTGOING,
            status = MessageStatus.DM_SENT,
            contactID = ChatFixtures.CONTACT,
        )
        withStore(messages = listOf(visible, sentReaction)) { _, store, registry ->
            val conversation = Conversation.Direct(ChatFixtures.contact(name = "Pat", id = ChatFixtures.CONTACT))

            ChatTimelinePrimer(hooks(registry, store)).prime(conversation)

            val coordinator = registry.existingCoordinator(
                ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT),
            )!!
            assertEquals(listOf(visible.id), coordinator.messages.map { it.id })
            assertEquals(listOf(visible.id), coordinator.renderState.items.map { it.id })
            assertEquals(1, coordinator.renderState.totalFetchedCount)
        }

        val unfilteredStore = object : ChatCoordinatorStore {
            override suspend fun fetchMessage(id: Uuid): MessageDto? =
                listOf(visible, sentReaction).firstOrNull { it.id == id }
            override suspend fun fetchDirectMessages(contactID: Uuid, limit: Int, offset: Int): List<MessageDto> =
                listOf(visible, sentReaction)
            override suspend fun fetchChannelMessages(
                radioID: Uuid,
                channelID: Uuid,
                limit: Int,
                offset: Int,
            ): List<MessageDto> = emptyList()
        }
        val registry = ChatCoordinatorRegistry(unfilteredStore, backgroundScope)
        val conversation = Conversation.Direct(ChatFixtures.contact(name = "Pat", id = ChatFixtures.CONTACT))
        ChatTimelinePrimer(hooks(registry, unfilteredStore)).prime(conversation)
        val coordinator = registry.existingCoordinator(
            ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT),
        )!!
        assertEquals(listOf(visible.id), coordinator.messages.map { it.id })
        assertEquals(listOf(visible.id), coordinator.renderState.items.map { it.id })
        assertEquals(2, coordinator.renderState.totalFetchedCount)
    }

    @Test
    fun prefetchLeavesALoadedCoordinatorAloneWhilePrimeReplacesTail() = runTest {
        val old = ChatFixtures.dmMessage(timestamp = 1_000, createdAt = 1_000.0)
        val fresh = ChatFixtures.dmMessage(timestamp = 2_000, createdAt = 2_000.0)
        withStore(messages = listOf(old, fresh)) { _, store, registry ->
            val id = ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT)
            registry.coordinator(id).replaceAll(listOf(old))
            val conversation = Conversation.Direct(ChatFixtures.contact(name = "Pat", id = ChatFixtures.CONTACT))

            ChatTimelinePrimer(hooks(registry, store)).prefetch(conversation)
            assertEquals(listOf(old.id), registry.existingCoordinator(id)!!.messages.map { it.id })

            ChatTimelinePrimer(hooks(registry, store)).prime(conversation)
            assertEquals(listOf(old.id, fresh.id), registry.existingCoordinator(id)!!.messages.map { it.id })
        }
    }

    @Test
    fun primeSizesThePageFromUnreadCountAndSkipsActiveOrRoomConversations() = runTest {
        val msg = ChatFixtures.dmMessage(timestamp = 2_000, createdAt = 2_000.0)
        withStore(messages = listOf(msg)) { _, store, registry ->
            val unread = 80
            val conversation = Conversation.Direct(
                ChatFixtures.contact(name = "Pat", id = ChatFixtures.CONTACT, unreadCount = unread),
            )

            ChatTimelinePrimer(hooks(registry, store, options = HookOptions(isActive = { true }))).prime(conversation)
            assertNull(registry.existingCoordinator(ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT)))

            ChatTimelinePrimer(hooks(registry, store)).prime(Conversation.Room(ChatFixtures.room(name = "Ops")))
            assertNull(registry.existingCoordinator(ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT)))

            ChatTimelinePrimer(hooks(registry, store)).prime(conversation)
            assertEquals(ChatCoordinator.initialPageSize(unread), store.lastDirectLimit)
        }
    }

    @Test
    fun primingAChannelWarmsSenderTablesAvatarHashesAndUnknownLabel() = runTest {
        ChannelSenderTableStore.withIsolatedStorageSuspending {
            val chMsg = ChatFixtures.channelMessage(timestamp = 2_000, createdAt = 2_000.0)
            withStore(messages = listOf(chMsg), channelID = ChatFixtures.CHANNEL) { _, store, registry ->
                val contact = ChatFixtures.contact(name = "Maya", id = ChatFixtures.CONTACT)
                    .copy(avatarImageData = JPEG, avatarCacheKey = avatarMemoryCacheKey(JPEG))
                val conversation = Conversation.Channel(ChatFixtures.channel(name = "ops", id = ChatFixtures.CHANNEL))

                ChatTimelinePrimer(
                    hooks(
                        registry,
                        store,
                        options = HookOptions(loadContacts = { listOf(contact) }, unknownLabel = { "Unknown" }),
                    ),
                ).prime(conversation)

                val tables = ChannelSenderTableStore.tables(ChatFixtures.RADIO)
                assertEquals(contact.id, tables.contacts.single().id)
                assertEquals(contact.id, tables.contactsByPublicKey[PublicKey(contact.publicKey.copyOf())]?.id)
                assertEquals(contact.id, tables.incomingAvatars["maya"]?.matchedContactID)
                assertEquals(avatarMemoryCacheKey(JPEG), tables.incomingAvatars["maya"]?.avatarHash)
                val item = registry.existingCoordinator(
                    ChatConversationID.channel(ChatFixtures.RADIO, ChatFixtures.CHANNEL),
                )!!.renderState.items.single()
                assertEquals("Unknown", item.envelope.senderName)
            }
        }
    }

    @Test
    fun primingBakesPathLabelsFromEnvInputs() = runTest {
        val msg = ChatFixtures.dmMessage(timestamp = 2_000, createdAt = 2_000.0)
        withStore(messages = listOf(msg)) { _, store, registry ->
            val conversation = Conversation.Direct(ChatFixtures.contact(name = "Pat", id = ChatFixtures.CONTACT))
            val env = EnvInputs(
                currentUserName = "OpsRadio",
                showIncomingSendTime = false,
                incomingPathLabels = MessagePathLabels(direct = "Directo", flood = "Inundación"),
            )

            ChatTimelinePrimer(hooks(registry, store, options = HookOptions(envInputs = { env }))).prime(conversation)

            val item = registry.existingCoordinator(
                ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT),
            )!!.renderState.items.single()
            assertEquals("Inundación", item.footer.formattedPath)
        }
    }

    @Test
    fun primingBakesTheUnreadDividerOntoTheWarmPage() = runTest {
        val page = (0 until 20).map {
            ChatFixtures.dmMessage(
                timestamp = 1_000L + it,
                createdAt = (1_000L + it).toDouble(),
                admittedSeq = (it + 1).toLong(),
            )
        }
        withStore(messages = page) { _, store, registry ->
            val unread = 12
            val conversation = Conversation.Direct(
                ChatFixtures.contact(
                    name = "Pat",
                    id = ChatFixtures.CONTACT,
                    unreadCount = unread,
                ).copy(lastReadWatermark = 8L),
            )

            ChatTimelinePrimer(hooks(registry, store)).prime(conversation)

            val items = registry.existingCoordinator(
                ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT),
            )!!.renderState.items
            val dividerId = computeNewMessagesDivider(
                page,
                lastReadWatermark = 8L,
                unreadCount = unread,
                isDM = true,
            )
            assertEquals(page[8].id, dividerId)
            assertEquals(dividerId, items.first { it.grouping.showNewMessagesDivider }.id)
            assertEquals(1, items.count { it.grouping.showNewMessagesDivider })
        }
    }

    @Test
    fun coldOpenWithTwoThousandUnreadRowsCapsWindowAtTwoHundredAndAnchorsDivider() = runTest {
        val total = 2_000
        val seeded = (0 until total).map {
            ChatFixtures.dmMessage(
                timestamp = 1_000L + it,
                createdAt = (1_000L + it).toDouble(),
                admittedSeq = (it + 1).toLong(),
            )
        }
        withStore(messages = seeded) { _, store, registry ->
            val conversation = Conversation.Direct(
                ChatFixtures.contact(
                    name = "Pat",
                    id = ChatFixtures.CONTACT,
                    unreadCount = total,
                ).copy(lastReadWatermark = 0L),
            )

            ChatTimelinePrimer(hooks(registry, store)).prime(conversation)

            val coordinator = registry.existingCoordinator(
                ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT),
            )!!
            assertEquals(ChatCoordinator.MAX_INITIAL_PAGE_SIZE, store.lastDirectLimit)
            assertEquals(ChatCoordinator.MAX_INITIAL_PAGE_SIZE, coordinator.messages.size)
            assertTrue(coordinator.messages.size <= ChatCoordinator.MAX_INITIAL_PAGE_SIZE)
            assertTrue(coordinator.renderState.hasMoreMessages)
            val oldestLoaded = coordinator.messages.first()
            assertEquals(seeded[total - ChatCoordinator.MAX_INITIAL_PAGE_SIZE].id, oldestLoaded.id)
            val dividerItems = coordinator.renderState.items.filter { it.grouping.showNewMessagesDivider }
            assertEquals(1, dividerItems.size)
            assertEquals(oldestLoaded.id, dividerItems.single().id)
        }
    }

    private data class HookOptions(
        val isActive: (ChatConversationID) -> Boolean = { false },
        val loadContacts: suspend (Uuid) -> List<ContactDto> = { emptyList() },
        val envInputs: suspend () -> EnvInputs = { EnvInputs.DEFAULT },
        val unknownLabel: suspend () -> String = { "Unknown" },
    )

    private fun hooks(
        registry: ChatCoordinatorRegistry,
        store: ChatCoordinatorStore,
        options: HookOptions = HookOptions(),
    ) = ChatTimelinePrimer.Hooks(
        registry = { registry },
        store = { store },
        isConversationActive = options.isActive,
        loadContacts = options.loadContacts,
        envInputs = options.envInputs,
        unknownLabel = options.unknownLabel,
    )

    private companion object {
        val JPEG = byteArrayOf(1, 2, 3, 4)
    }
}
