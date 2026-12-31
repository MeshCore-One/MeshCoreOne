package one.meshcore.chat.reactions

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.MessageDto
import one.meshcore.backup.ReactionDto
import one.meshcore.backup.ReactionStatus
import one.meshcore.backup.ReactionSummary
import one.meshcore.chat.MessageService
import one.meshcore.chat.MessageServiceIdentity
import one.meshcore.chat.MessageStatusEvent
import one.meshcore.chat.deleteReaction
import one.meshcore.chat.enqueueReaction
import one.meshcore.chat.retryReaction
import one.meshcore.chat.statusEvents
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.rust.ConnectedRadioIdentity
import one.meshcore.rust.HostServicesRuntime
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toFfiRadioId
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.stores.RustChatThreadStore
import one.meshcore.rust.stores.RustReactionStore
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.testDeviceDto
import uniffi.mc1_app.PushEvent
import uniffi.mc1_ffi.FfiSessionAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import uniffi.mc1_store.ReactionStatus as RustReactionStatus

@OptIn(ExperimentalCoroutinesApi::class)
class ReactionMessageServiceSendTest {
    private data class RecordedReaction(val targetMessageId: Uuid, val emoji: String, val senderName: String)

    private class ObservingReactionRecorder(private val sendError: (() -> Throwable)? = null) {
        val reactions = mutableListOf<RecordedReaction>()
        val retried = mutableListOf<Uuid>()
        val deleted = mutableListOf<Uuid>()

        fun dispatch(action: FfiSessionAction) {
            when (action) {
                is FfiSessionAction.EnqueueReaction -> {
                    sendError?.invoke()?.let { throw it }
                    reactions += RecordedReaction(action.targetMessageId.toMc1Uuid(), action.emoji, action.senderName)
                }
                is FfiSessionAction.RetryReaction -> retried += action.reactionId.toMc1Uuid()
                is FfiSessionAction.DeleteReaction -> deleted += action.reactionId.toMc1Uuid()
                else -> Unit
            }
        }
    }

    @Test
    fun channelAndDirectReactionsEnqueueInRustSendQueueAndReportFailures() = runTest {
        TestRustRuntime("mc1-rxn-send-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            val reactionStore = RustReactionStore(runtime.hostProvider)
            val messageStore = RustChatThreadStore({ ChatFixtures.RADIO }, runtime.hostProvider)

            fun sender(recorder: ObservingReactionRecorder): MessageServiceReactionSender {
                val messages = MessageService(
                    store = messageStore,
                    dispatchSessionAction = recorder::dispatch,
                    prepareChannelMessageAction = { radioId, text, forceGroupText, senderNameOverride ->
                        runtime.host.runBlockingIo {
                            it.prepareChannelMessage(radioId, text, forceGroupText, senderNameOverride)
                        }
                    },
                    sendDirectMessageAction = { _, _, _, _, _, _, _ ->
                        throw AssertionError("unexpected direct message send in reaction test")
                    },
                    sendChannelMessageAction = { _, _, _, _, _, _ ->
                        throw AssertionError("unexpected channel message send in reaction test")
                    },
                    sendChannelDatagramAction = { _, _, _, _, _ ->
                        throw AssertionError("unexpected channel datagram send in reaction test")
                    },
                    activeRadioId = { ChatFixtures.RADIO },
                    identity = MessageServiceIdentity(
                        now = { TARGET_TIMESTAMP.toDouble() },
                        newMessageId = Uuid::random,
                    ),
                )
                return MessageServiceReactionSender { messages }
            }

            val channelMsg = channelMessage()
            val channelRecorder = ObservingReactionRecorder()
            val chResult = ReactionService().react(
                CHANNEL_EMOJI,
                channelMsg,
                LOCAL_NODE,
                reactionStore,
                sender(channelRecorder),
            )
            assertIs<ReactionSendResult.Queued>(chResult)
            assertEquals(RecordedReaction(channelMsg.id, CHANNEL_EMOJI, LOCAL_NODE), channelRecorder.reactions.single())

            val directMsg = ChatFixtures.message(
                text = "Hey there",
                timestamp = TARGET_TIMESTAMP,
                direction = MessageDirection.INCOMING,
                status = MessageStatus.Received,
                contactID = ChatFixtures.CONTACT,
            )
            val dmRecorder = ObservingReactionRecorder()
            val dmResult = ReactionService().react(
                DIRECT_EMOJI,
                directMsg,
                LOCAL_NODE,
                reactionStore,
                sender(dmRecorder),
            )
            assertIs<ReactionSendResult.Queued>(dmResult)
            assertEquals(RecordedReaction(directMsg.id, DIRECT_EMOJI, LOCAL_NODE), dmRecorder.reactions.single())

            val failRecorder = ObservingReactionRecorder(
                sendError = { IllegalStateException("radio offline") },
            )
            val failResult = ReactionService().react(
                CHANNEL_EMOJI,
                channelMsg,
                LOCAL_NODE,
                reactionStore,
                sender(failRecorder),
            )
            assertIs<ReactionSendResult.Failed>(failResult)
            assertTrue(failRecorder.reactions.isEmpty())

            val retryDeleteRecorder = ObservingReactionRecorder()
            val reactionSender = sender(retryDeleteRecorder)
            val rxnId = ChatFixtures.freshUuid()
            reactionSender.retryReaction(rxnId)
            reactionSender.deleteReaction(rxnId)
            assertEquals(listOf(rxnId), retryDeleteRecorder.retried)
            assertEquals(listOf(rxnId), retryDeleteRecorder.deleted)
        }
    }

    private fun channelMessage() = ChatFixtures.message(
        text = "Hello world",
        timestamp = TARGET_TIMESTAMP,
        direction = MessageDirection.INCOMING,
        status = MessageStatus.Received,
        contactID = null,
        channelID = CHANNEL_ID,
        senderNodeName = "Alice",
    )

    private companion object {
        const val TARGET_TIMESTAMP = 1_704_067_200L
        val CHANNEL_ID = Uuid.normalized("C0000000-0000-0000-0000-000000000003")
        const val LOCAL_NODE = "Me"
        const val CHANNEL_EMOJI = "👍"
        const val DIRECT_EMOJI = "❤️"
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ReactionSendTest {
    private val ts = 1_704_067_200L

    private data class QueuedCall(val target: MessageDto, val emoji: String, val senderName: String)

    private class TestReactionSender(private val error: Throwable? = null, private val skip: Boolean = false) :
        ReactionSender {
        val queued = mutableListOf<QueuedCall>()

        override suspend fun queueReaction(target: MessageDto, emoji: String, senderName: String): Boolean {
            error?.let { throw it }
            if (skip) return false
            queued += QueuedCall(target, emoji, senderName)
            return true
        }
    }

    private fun channelMessage(sender: String? = "Alice", direction: MessageDirection = MessageDirection.INCOMING) =
        ChatFixtures.message(
            text = "Hello world",
            timestamp = ts,
            direction = direction,
            status = if (direction == MessageDirection.INCOMING) MessageStatus.Received else MessageStatus.CHANNEL_SENT,
            contactID = null,
            channelID = ChatFixtures.CHANNEL,
            senderNodeName = sender,
        )

    @Test
    fun alreadyReactedShortCircuitsWithoutSending() = runTest {
        val message = channelMessage(sender = "Alice")
        TestRustRuntime("mc1-rxn-dup-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = message.radioID, publicKey = ByteArray(32) { 0x01 })),
                channels = listOf(ChatFixtures.channel(name = "Ops", id = ChatFixtures.CHANNEL)),
                messages = listOf(message),
                reactions = listOf(
                    ReactionDto(
                        id = ChatFixtures.freshUuid(),
                        messageID = message.id,
                        emoji = "👍",
                        senderName = "Me",
                        messageHash = "x",
                        rawText = "",
                        receivedAt = NOW,
                        radioID = message.radioID,
                    ),
                ),
            )
            val store = RustReactionStore(runtime.hostProvider)
            val sender = TestReactionSender()

            assertIs<ReactionSendResult.AlreadyReacted>(ReactionService().react("👍", message, "Me", store, sender))
            assertTrue(sender.queued.isEmpty())
        }
    }

    @Test
    fun failureSkippedInFlightReleaseAndFallbackNodeNameBehaveCorrectly() = runTest {
        val message = channelMessage(sender = "Alice")
        TestRustRuntime("mc1-rxn-states-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            val store = RustReactionStore(runtime.hostProvider)
            val svc = ReactionService()

            assertIs<ReactionSendResult.Failed>(
                svc.react(
                    "👍",
                    message,
                    "Me",
                    store,
                    TestReactionSender(error = IllegalStateException("radio offline")),
                ),
            )
            assertIs<ReactionSendResult.Skipped>(
                svc.react("👍", message, "Me", store, TestReactionSender(skip = true)),
            )

            val sender = TestReactionSender()
            assertIs<ReactionSendResult.Queued>(svc.react("👍", message, "Me", store, sender))
            assertIs<ReactionSendResult.Queued>(svc.react("👍", message, "Me", store, sender))
            assertEquals(2, sender.queued.size)

            val blankSender = TestReactionSender()
            assertIs<ReactionSendResult.Queued>(
                svc.react("👍", message, reactionSenderName(localNodeName = ""), store, blankSender),
            )
            assertEquals(FALLBACK_REACTION_NODE_NAME, blankSender.queued.single().senderName)
        }
    }

    @Test
    fun aNullNodeNameStillAddressesTheReactionAsMe() {
        assertEquals(FALLBACK_REACTION_NODE_NAME, reactionSenderName(null))
        assertEquals(FALLBACK_REACTION_NODE_NAME, reactionSenderName(""))
        assertEquals(FALLBACK_REACTION_NODE_NAME, reactionSenderName("   ".trim()))
        assertEquals("Ops", reactionSenderName("Ops"))
    }

    @Test
    fun rustHostServicesRoutesReactionCommittedForActiveRadioOnly() = runTest {
        TestRustRuntime("mc1-rxn-event-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            val services = RustHostServices(
                host = runtime.host,
                runtime = HostServicesRuntime(scope = backgroundScope, nowEpochSeconds = { NOW }),
            )
            try {
                services.activateSession(
                    ConnectedRadioIdentity(
                        radioId = ChatFixtures.RADIO,
                        selfPublicKey = ByteArray(32) { 0x01 },
                        selfNodeName = "Me",
                    ),
                )
                val observed = mutableListOf<MessageStatusEvent>()
                val collectJob = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    services.messageService.statusEvents().collect { observed += it }
                }
                val activeMessageId = ChatFixtures.freshUuid()
                val foreignMessageId = ChatFixtures.freshUuid()

                services.dispatchRustEvent(
                    PushEvent.ReactionCommitted(
                        radioId = ChatFixtures.freshUuid().toFfiRadioId(),
                        messageId = foreignMessageId.toFfiBytes(),
                        summary = "🔥:1",
                        contactId = null,
                        channelId = ChatFixtures.CHANNEL.toFfiBytes(),
                    ),
                )
                services.dispatchRustEvent(
                    PushEvent.ReactionCommitted(
                        radioId = ChatFixtures.RADIO.toFfiRadioId(),
                        messageId = activeMessageId.toFfiBytes(),
                        summary = "👍:1",
                        contactId = null,
                        channelId = ChatFixtures.CHANNEL.toFfiBytes(),
                    ),
                )
                runCurrent()

                assertEquals(
                    listOf<MessageStatusEvent>(MessageStatusEvent.ReactionCommitted(activeMessageId, "👍:1")),
                    observed,
                )

                val rxnId = ChatFixtures.freshUuid()
                services.dispatchRustEvent(
                    PushEvent.ReactionStatusResolved(
                        radioId = ChatFixtures.RADIO.toFfiRadioId(),
                        reactionId = rxnId.toFfiBytes(),
                        messageId = activeMessageId.toFfiBytes(),
                        status = RustReactionStatus.OUTGOING_FAILED,
                        summary = null,
                        contactId = null,
                        channelId = ChatFixtures.CHANNEL.toFfiBytes(),
                    ),
                )
                services.dispatchRustEvent(
                    PushEvent.ReactionDeleted(
                        radioId = ChatFixtures.RADIO.toFfiRadioId(),
                        reactionId = rxnId.toFfiBytes(),
                        messageId = activeMessageId.toFfiBytes(),
                        summary = "🔥:1",
                        contactId = null,
                        channelId = ChatFixtures.CHANNEL.toFfiBytes(),
                    ),
                )
                runCurrent()

                val resolved = assertIs<MessageStatusEvent.ReactionStatusResolved>(observed[1])
                assertEquals(rxnId, resolved.reactionID)
                assertEquals(ReactionStatus.OUTGOING_FAILED, resolved.status)
                val deleted = assertIs<MessageStatusEvent.ReactionDeleted>(observed[2])
                assertEquals(rxnId, deleted.reactionID)
                assertEquals(listOf(ReactionSummary("🔥", 1)), deleted.entries)
                collectJob.cancel()
            } finally {
                services.close()
            }
        }
    }

    @Test
    fun structuredReactionsTrackActiveOutgoingRetryDeleteAndSummaryViaRust() = runTest {
        val device = testDeviceDto(radioID = ChatFixtures.RADIO, publicKey = ByteArray(32) { 0x41 }, nodeName = "Me")
        val secret = ByteArray(16) { 0x33 }
        val channel = ChatFixtures.channel(name = "Ops", id = ChatFixtures.CHANNEL, slotIndex = 1).copy(secret = secret)
        val target = channelMessage(sender = "Alice")
        val link = TestMeshLink(
            publicKey = device.publicKey,
            nodeName = "Me",
            firmwareVersion = 11,
            initialChannels = mapOf(1 to ("Ops" to secret)),
        )
        TestRustRuntime(
            "mc1-rxn-channel-",
            initialDevices = listOf(device),
        ).use { runtime ->
            runtime.seedBackup(channels = listOf(channel), messages = listOf(target))
            assertEquals(ChatFixtures.RADIO, runtime.connectLink(link))

            val reactionStore = RustReactionStore(runtime.hostProvider)
            val messageStore = RustChatThreadStore({ ChatFixtures.RADIO }, runtime.hostProvider)
            val messageService = MessageService(
                store = messageStore,
                host = runtime.host,
                activeRadioId = { ChatFixtures.RADIO },
                identity = MessageServiceIdentity(now = { NOW }, newMessageId = Uuid::random),
            )
            val reactionId = ChatFixtures.freshUuid()
            val failedObserved = CompletableDeferred<Unit>()
            val committedObserved = CompletableDeferred<Unit>()
            val deletedObserved = CompletableDeferred<Unit>()
            val watchJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                runtime.host.events.collect { event ->
                    when (event) {
                        is PushEvent.ReactionStatusResolved -> {
                            if (event.reactionId.toMc1Uuid() == reactionId) {
                                when (event.status) {
                                    RustReactionStatus.OUTGOING_FAILED -> failedObserved.complete(Unit)
                                    RustReactionStatus.OUTGOING_SENT,
                                    RustReactionStatus.OUTGOING_DELIVERED,
                                    -> committedObserved.complete(Unit)
                                    RustReactionStatus.OUTGOING_PENDING,
                                    RustReactionStatus.INCOMING,
                                    -> Unit
                                }
                            }
                        }
                        is PushEvent.ReactionCommitted -> {
                            if (event.messageId.toMc1Uuid() == target.id) committedObserved.complete(Unit)
                        }
                        is PushEvent.ReactionDeleted -> {
                            if (event.reactionId.toMc1Uuid() == reactionId) deletedObserved.complete(Unit)
                        }
                        else -> Unit
                    }
                }
            }
            try {
                link.commandInterceptor = { cmd, _ ->
                    if (cmd == 0x03 || cmd == 0x3E) {
                        listOf(byteArrayOf(0x01, 0x06))
                    } else {
                        null
                    }
                }
                assertTrue(messageService.enqueueReaction(target, "🔥", "Me", reactionID = reactionId))

                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { failedObserved.await() }
                }
                val activeBeforeRetry = reactionStore.fetchActiveOutgoingReactions(ChatFixtures.RADIO)
                assertEquals(1, activeBeforeRetry.size)
                assertEquals(reactionId, activeBeforeRetry.single().id)
                assertEquals(ReactionStatus.OUTGOING_FAILED, activeBeforeRetry.single().status)
                assertTrue(reactionStore.fetchReactionSummary(target.id).isEmpty())

                link.commandInterceptor = null
                messageService.retryReaction(reactionId)

                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { committedObserved.await() }
                }
                val summary = reactionStore.fetchReactionSummary(target.id)
                assertEquals(listOf(ReactionSummary("🔥", 1)), summary)
                assertEquals(listOf(ReactionSummary("🔥", 1)), messageStore.fetchMessage(target.id)?.reactionSummaries)
                assertTrue(reactionStore.fetchActiveOutgoingReactions(ChatFixtures.RADIO).isEmpty())

                messageService.deleteReaction(reactionId)
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { deletedObserved.await() }
                }
                assertTrue(reactionStore.fetchReactionSummary(target.id).isEmpty())
            } finally {
                watchJob.cancel()
            }
        }
    }

    private companion object {
        const val NOW = 1_704_067_500.0
    }
}
