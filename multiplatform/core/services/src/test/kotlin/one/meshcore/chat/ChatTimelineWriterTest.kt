package one.meshcore.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustChatThreadStore
import one.meshcore.rustffi.toFfiBytes
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.testDeviceDto
import uniffi.mc1_ffi.contentBasedDedupKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatTimelineWriterTest {

    @Test
    fun interactiveBindAlwaysSucceedsAndRevokesThePriorWriter() = runTest {
        val coordinator = coordinator()
        val ownerA = WriterOwner()
        val ownerB = WriterOwner()

        val writerA = assertNotNull(coordinator.bindWriter(ownerA, ChatWriterRole.INTERACTIVE))
        assertTrue(writerA.isCurrent)

        val writerB = assertNotNull(coordinator.bindWriter(ownerB, ChatWriterRole.INTERACTIVE))
        assertTrue(writerB.isCurrent)
        assertFalse(writerA.isCurrent)
    }

    @Test
    fun releaseWriterVacatesTheSlotForALaterPrimeBind() = runTest {
        val coordinator = coordinator()
        val owner = WriterOwner()
        val primeOwner = WriterOwner()

        val writer = assertNotNull(coordinator.bindWriter(owner, ChatWriterRole.INTERACTIVE))
        assertNull(coordinator.bindWriter(primeOwner, ChatWriterRole.PRIME))

        coordinator.releaseWriter(owner)

        val primeWriter = assertNotNull(coordinator.bindWriter(primeOwner, ChatWriterRole.PRIME))
        assertTrue(primeWriter.isCurrent)
        assertFalse(writer.isCurrent)
    }

    @Test
    fun releaseWriterFromASupersededOwnerDoesNotEvictTheSuccessor() = runTest {
        val coordinator = coordinator()
        val ownerA = WriterOwner()
        val ownerB = WriterOwner()
        val primeOwner = WriterOwner()

        coordinator.bindWriter(ownerA, ChatWriterRole.INTERACTIVE)
        val writerB = assertNotNull(coordinator.bindWriter(ownerB, ChatWriterRole.INTERACTIVE))

        coordinator.releaseWriter(ownerA)

        assertNull(coordinator.bindWriter(primeOwner, ChatWriterRole.PRIME))
        assertTrue(writerB.isCurrent)
    }

    @Test
    fun staleWriterReplaceAllNoOps() = runTest {
        val coordinator = coordinator()
        val ownerA = WriterOwner()
        val ownerB = WriterOwner()
        val seeded = ChatFixtures.dmMessage(timestamp = 1_000)

        val writerA = assertNotNull(coordinator.bindWriter(ownerA, ChatWriterRole.INTERACTIVE))
        writerA.replaceAll(listOf(seeded))
        assertEquals(1, coordinator.messages.size)

        coordinator.bindWriter(ownerB, ChatWriterRole.INTERACTIVE)
        val renderStateIDBefore = coordinator.renderStateID
        writerA.replaceAll(emptyList())
        assertEquals(renderStateIDBefore, coordinator.renderStateID)
        assertEquals(seeded.id, coordinator.messages.single().id)
    }

    @Test
    fun primeBindIsDeniedWhileAnInteractiveOwnerIsAlive() = runTest {
        val coordinator = coordinator()
        val interactive = assertNotNull(
            coordinator.bindWriter(WriterOwner(), ChatWriterRole.INTERACTIVE),
        )
        assertNull(coordinator.bindWriter(WriterOwner(), ChatWriterRole.PRIME))
        assertTrue(interactive.isCurrent)
    }

    @Test
    fun primeBindSucceedsOverAVacantSlotAndAPriorPrime() = runTest {
        val coordinator = coordinator()
        val primeA = assertNotNull(coordinator.bindWriter(WriterOwner(), ChatWriterRole.PRIME))
        val primeB = assertNotNull(coordinator.bindWriter(WriterOwner(), ChatWriterRole.PRIME))
        assertFalse(primeA.isCurrent)
        assertTrue(primeB.isCurrent)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun primingIsDeniedWhenTheOpenThreadHoldsTheWriter() = runTest {
        TestRustRuntime("mc1-writer-prime-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = ChatFixtures.RADIO, publicKey = ByteArray(32) { 0x01 })),
                contacts = listOf(ChatFixtures.contact(name = "Pat", id = ChatFixtures.CONTACT)),
                messages = listOf(ChatFixtures.dmMessage(timestamp = 2_000, createdAt = 2_000.0)),
            )
            val store = RustChatThreadStore({ ChatFixtures.RADIO }, runtime.hostProvider)
            val registry = ChatCoordinatorRegistry(store, backgroundScope)
            val id = ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT)
            val coordinator = registry.coordinator(id)
            coordinator.bindWriter(WriterOwner(), ChatWriterRole.INTERACTIVE)
            val conversation = Conversation.Direct(ChatFixtures.contact(name = "Pat", id = ChatFixtures.CONTACT))

            ChatTimelinePrimer(
                ChatTimelinePrimer.Hooks(
                    registry = { registry },
                    store = { store },
                    isConversationActive = { false },
                    unknownLabel = { "Unknown" },
                ),
            ).prime(conversation)

            assertTrue(coordinator.messages.isEmpty())
        }
    }

    @Test
    fun currentWriterUpdateRenderStateApplies() = runTest {
        val coordinator = coordinator()
        val writer = assertNotNull(coordinator.bindWriter(WriterOwner(), ChatWriterRole.INTERACTIVE))

        writer.updateRenderState { it.copy(isLoadingOlder = true, totalFetchedCount = 7) }

        assertTrue(coordinator.renderState.isLoadingOlder)
        assertEquals(7, coordinator.renderState.totalFetchedCount)
    }

    @Test
    fun staleWriterUpdateRenderStateNoOps() = runTest {
        val coordinator = coordinator()
        val writerA = assertNotNull(coordinator.bindWriter(WriterOwner(), ChatWriterRole.INTERACTIVE))
        coordinator.bindWriter(WriterOwner(), ChatWriterRole.INTERACTIVE)
        val before = coordinator.renderState

        writerA.updateRenderState { it.copy(isLoadingOlder = true) }

        assertEquals(before, coordinator.renderState)
    }

    @Test
    fun windowOperationsDoNotInterleave() = runTest {
        val coordinator = coordinator()
        val order = mutableListOf<Int>()
        val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val firstMayFinish = kotlinx.coroutines.CompletableDeferred<Unit>()
        val first = launch {
            coordinator.performWindowOperation {
                firstStarted.complete(Unit)
                firstMayFinish.await()
                order.add(1)
            }
        }
        firstStarted.await()
        val second = launch {
            coordinator.performWindowOperation { order.add(2) }
        }
        firstMayFinish.complete(Unit)
        first.join()
        second.join()
        assertEquals(listOf(1, 2), order)
    }

    private fun TestScope.coordinator(): ChatCoordinator {
        val emptyStore = object : ChatCoordinatorStore {
            override suspend fun fetchMessage(id: Uuid) = null
            override suspend fun fetchDirectMessages(contactID: Uuid, limit: Int, offset: Int) =
                emptyList<one.meshcore.backup.MessageDto>()
            override suspend fun fetchChannelMessages(radioID: Uuid, channelIndex: Int, limit: Int, offset: Int) =
                emptyList<one.meshcore.backup.MessageDto>()
        }
        return ChatCoordinatorRegistry(emptyStore, backgroundScope)
            .coordinator(ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT))
    }

    private class WriterOwner
}

class ComposerStateTest {
    private val emoji = "😀"

    @Test
    fun byteCountMeasuresUtf8BytesNotCharacters() {
        val state = ComposerState(text = emoji, maxBytes = 150)
        assertEquals(2, state.text.length)
        assertEquals(4, state.byteCount)
    }

    @Test
    fun textExactlyAtTheByteLimitIsNotOverLimit() {
        val state = ComposerState(text = emoji, maxBytes = 4)
        assertFalse(state.isOverLimit)
        assertTrue(state.canSend(isReady = true))
    }

    @Test
    fun oneByteOverTheLimitBlocksSend() {
        val state = ComposerState(text = emoji + emoji, maxBytes = 4)
        assertEquals(8, state.byteCount)
        assertTrue(state.isOverLimit)
        assertFalse(state.canSend(isReady = true))
    }

    @Test
    fun readyGateBlocksSendWhenNotReady() {
        val state = ComposerState(text = "hello", maxBytes = 150)
        assertFalse(state.canSend(isReady = false))
        assertTrue(state.canSend(isReady = true))
    }

    @Test
    fun cooldownBlocksSend() {
        val state = ComposerState(text = "hello", maxBytes = 150, isCoolingDown = true)
        assertFalse(state.canSend(isReady = true))
    }

    @Test
    fun whitespaceOnlyTextCannotSend() {
        val state = ComposerState(text = "   \n ", maxBytes = 150)
        assertFalse(state.canSend(isReady = true))
    }

    @Test
    fun counterAppearsWithinTwentyBytesOfTheLimit() {
        assertFalse(ComposerState(text = "a".repeat(129), maxBytes = 150).shouldShowCharacterCount)
        assertTrue(ComposerState(text = "a".repeat(130), maxBytes = 150).shouldShowCharacterCount)
        assertTrue(ComposerState(text = "a".repeat(160), maxBytes = 150).shouldShowCharacterCount)
    }
}

class ConversationFilterTest {
    @Test
    fun directConversationMapsMuteToNotificationLevel() {
        val muted = Conversation.Direct(ChatFixtures.contact(name = "Alice", isMuted = true))
        val unmuted = Conversation.Direct(ChatFixtures.contact(name = "Bob", isMuted = false))
        assertEquals(NotificationLevel.MUTED, muted.notificationLevel)
        assertTrue(muted.isMuted)
        assertEquals(NotificationLevel.ALL, unmuted.notificationLevel)
        assertFalse(unmuted.isMuted)
    }

    @Test
    fun directDisplayNamePrefersNickname() {
        val withNickname = Conversation.Direct(ChatFixtures.contact(name = "Alice", nickname = "Ally"))
        val withoutNickname = Conversation.Direct(ChatFixtures.contact(name = "Bob"))
        assertEquals("Ally", withNickname.displayName)
        assertEquals("Bob", withoutNickname.displayName)
    }

    @Test
    fun channelAndRoomAccessorsPassThrough() {
        val channel = Conversation.Channel(
            ChatFixtures.channel(
                name = "General",
                notificationLevel = NotificationLevel.MENTIONS_ONLY,
                isPinned = true,
            ),
        )
        val room = Conversation.Room(ChatFixtures.room(name = "Ops", unreadCount = 4))
        assertEquals("General", channel.displayName)
        assertEquals(NotificationLevel.MENTIONS_ONLY, channel.notificationLevel)
        assertTrue(channel.isPinned)
        assertFalse(channel.isMuted)
        assertEquals(4, room.unreadCount)
    }

    @Test
    fun filterAllReturnsEverything() {
        val conversations = sampleConversations()
        assertEquals(conversations.size, conversations.filtered(ChatFilter.ALL, "", ::unnamedChannelName).size)
    }

    @Test
    fun unreadFilterKeepsAMentionWhenTheNumericCountIsZero() {
        val mentionOnly = Conversation.Direct(
            ChatFixtures.contact(name = "Ada", unreadCount = 0, unreadMentionCount = 1),
        )
        val mutedMention = Conversation.Direct(
            ChatFixtures.contact(
                name = "Muted Mention",
                unreadCount = 0,
                unreadMentionCount = 1,
                isMuted = true,
            ),
        )
        val channelMention = Conversation.Channel(
            ChatFixtures.channel(name = "Mentions", unreadCount = 0, unreadMentionCount = 1),
        )
        val mutedChannel = Conversation.Channel(
            ChatFixtures.channel(
                name = "Quiet",
                unreadCount = 0,
                unreadMentionCount = 1,
                notificationLevel = NotificationLevel.MUTED,
            ),
        )
        val loudRoom = Conversation.Room(ChatFixtures.room(name = "Loud", unreadCount = 1))
        val silentRoom = Conversation.Room(
            ChatFixtures.room(name = "Silent", unreadCount = 1, notificationLevel = NotificationLevel.MUTED),
        )
        val names = listOf(mentionOnly, mutedMention, channelMention, mutedChannel, loudRoom, silentRoom)
            .filtered(ChatFilter.UNREAD, "", ::unnamedChannelName)
            .map { it.displayName }
        assertEquals(listOf("Ada", "Mentions", "Loud"), names)
    }

    @Test
    fun filterUnreadKeepsOnlyUnmutedWithUnread() {
        val unreadChannel = Conversation.Channel(ChatFixtures.channel(name = "Hot", unreadCount = 3))
        val mutedUnread = Conversation.Direct(ChatFixtures.contact(name = "Muted", isMuted = true, unreadCount = 5))
        val readContact = Conversation.Direct(ChatFixtures.contact(name = "Quiet", unreadCount = 0))
        val result = listOf(unreadChannel, mutedUnread, readContact)
            .filtered(ChatFilter.UNREAD, "", ::unnamedChannelName)
        assertEquals(listOf(unreadChannel.id), result.map { it.id })
    }

    @Test
    fun kindFiltersKeepOnlyTheirCase() {
        val conversations = sampleConversations()
        assertTrue(
            conversations.filtered(ChatFilter.DIRECT_MESSAGES, "", ::unnamedChannelName).all {
                it is Conversation.Direct
            },
        )
        assertTrue(
            conversations.filtered(ChatFilter.CHANNELS, "", ::unnamedChannelName).all {
                it is Conversation.Channel
            },
        )
        assertTrue(
            conversations.filtered(ChatFilter.ROOMS, "", ::unnamedChannelName).all {
                it is Conversation.Room
            },
        )
    }

    @Test
    fun searchIgnoresFilterAndMatchesDisplayNameCaseInsensitively() {
        val alice = Conversation.Direct(ChatFixtures.contact(name = "Alice"))
        val bob = Conversation.Direct(ChatFixtures.contact(name = "Bob"))
        val result = listOf(alice, bob).filtered(ChatFilter.ROOMS, "ALI", ::unnamedChannelName)
        assertEquals(listOf(alice.id), result.map { it.id })
    }

    @Test
    fun searchMatchesDisplayNameIgnoringDiacritics() {
        val jose = Conversation.Direct(ChatFixtures.contact(name = "José"))
        val bob = Conversation.Direct(ChatFixtures.contact(name = "Bob"))
        val result = listOf(jose, bob).filtered(ChatFilter.ALL, "jose", ::unnamedChannelName)
        assertEquals(listOf(jose.id), result.map { it.id })
    }

    @Test
    fun searchMatchesLocalizedUnnamedChannelFallback() {
        val unnamed = Conversation.Channel(ChatFixtures.channel(name = "", index = 4))
        val named = Conversation.Channel(ChatFixtures.channel(name = "Ops"))
        val result = listOf(unnamed, named).filtered(
            ChatFilter.ALL,
            searchText = "canal 4",
            unnamedChannelName = ::unnamedChannelName,
        )
        assertEquals(listOf(unnamed.id), result.map { it.id })
    }

    private fun sampleConversations(): List<Conversation> = listOf(
        Conversation.Direct(ChatFixtures.contact(name = "Alice")),
        Conversation.Channel(ChatFixtures.channel(name = "General")),
        Conversation.Room(ChatFixtures.room(name = "Ops")),
    )

    private fun unnamedChannelName(index: Int): String = "Canal $index"
}
class DeduplicationKeyTest {
    @Test
    fun dmScopeUsesExpectedPrefix() {
        val key = contentBasedDedupKey(
            contactId = Uuid.normalized("AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE").toFfiBytes(),
            channelIndex = null,
            senderNodeName = null,
            timestamp = 1000u,
            content = "hello",
        )
        assertTrue(key.startsWith("dm-AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE-1000-"))
    }

    @Test
    fun channelScopeWithSenderUsesExpectedPrefix() {
        val key = contentBasedDedupKey(
            contactId = null,
            channelIndex = 3u,
            senderNodeName = "Alice",
            timestamp = 2000u,
            content = "test",
        )
        assertTrue(key.startsWith("ch-3-2000-Alice-"))
    }

    @Test
    fun channelScopeWithoutSenderLeavesEmptySegment() {
        val key = contentBasedDedupKey(
            contactId = null,
            channelIndex = 0u,
            senderNodeName = null,
            timestamp = 500u,
            content = "msg",
        )
        assertTrue(key.startsWith("ch-0-500--"))
    }

    @Test
    fun dmScopeWithoutContactUsesUnknownPlaceholder() {
        val key = contentBasedDedupKey(
            contactId = null,
            channelIndex = null,
            senderNodeName = null,
            timestamp = 100u,
            content = "x",
        )
        assertTrue(key.startsWith("dm-unknown-100-"))
    }

    @Test
    fun keyHasEightCharHexHashSuffix() {
        val key = contentBasedDedupKey(
            contactId = Uuid.normalized("AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE").toFfiBytes(),
            channelIndex = null,
            senderNodeName = null,
            timestamp = 1000u,
            content = "hello",
        )
        val hashSuffix = key.substringAfterLast('-')
        assertEquals(EXPECTED_HASH_HEX_CHARS, hashSuffix.length)
    }

    @Test
    fun keyIsDeterministicAndDistinguishesContent() {
        val contactID = Uuid.normalized("AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE").toFfiBytes()
        val keyA1 = contentBasedDedupKey(contactID, null, null, 1u, "aaa")
        val keyA2 = contentBasedDedupKey(contactID, null, null, 1u, "aaa")
        val keyB = contentBasedDedupKey(contactID, null, null, 1u, "bbb")
        assertEquals(keyA1, keyA2)
        assertNotEquals(keyA1, keyB)
    }

    @Test
    fun emptyContentStillProducesWellFormedKey() {
        val key = contentBasedDedupKey(
            contactId = Uuid.normalized("AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE").toFfiBytes(),
            channelIndex = null,
            senderNodeName = null,
            timestamp = 0u,
            content = "",
        )
        assertTrue(key.startsWith("dm-"))
        assertTrue(key.length > MIN_WELL_FORMED_KEY_LENGTH)
    }

    @Test
    fun searchQueryNormalizesMecpMentionsSharesAndExcludesSequences() {
        val mecpHit = "MECP/1/R03 15"
        assertTrue(ChatSearchQuery("urgent eta").matches(mecpHit))
        assertTrue(ChatSearchQuery("Urgent ETA").matchesAnyMecpPhrase)

        val mentionText = "ping @[Alice Bob] check <${"aa".repeat(32)}:1:RelayAlpha>"
        val query = ChatSearchQuery("@alice relayalpha")
        assertEquals(listOf("relayalpha", "alice"), query.sqlFilterTokens)
        assertTrue(query.matches(mentionText))
        assertEquals(2, ChatSearchQuery.highlightRanges(listOf("ping", "check"), "Ping and CHECK").size)

        assertFalse(ChatSearchQuery("hello").matches("sq1:AAAA"))
        assertTrue(ChatSearchQuery("alert").matches("alert sq1:AAAA"))
    }

    @Test
    fun chatFilterSearchScopesExposeExpectedKinds() {
        assertEquals(
            listOf(ChatFilter.ALL, ChatFilter.DIRECT_MESSAGES, ChatFilter.CHANNELS, ChatFilter.ROOMS),
            ChatFilter.searchScopes,
        )
        assertTrue(ChatFilter.UNREAD.includesDirectMessages)
        assertTrue(ChatFilter.UNREAD.includesChannels)
        assertTrue(ChatFilter.UNREAD.includesRooms)
        assertTrue(
            ChatFilter.CHANNELS.matchesConversationKind(
                Conversation.Channel(ChatFixtures.channel(name = "Ops")),
            ),
        )
        assertFalse(
            ChatFilter.CHANNELS.matchesConversationKind(
                Conversation.Direct(ChatFixtures.contact(name = "Alice")),
            ),
        )
    }

    private companion object {
        const val EXPECTED_HASH_HEX_CHARS = 8
        const val MIN_WELL_FORMED_KEY_LENGTH = 10
    }
}
