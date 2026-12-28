package one.meshcore.chat.reactions

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.MessageDto
import one.meshcore.backup.ReactionDto
import one.meshcore.chat.MessageService
import one.meshcore.chat.MessageServiceIdentity
import one.meshcore.chat.MessageStatusEvent
import one.meshcore.chat.statusEvents
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.rust.ConnectedRadioIdentity
import one.meshcore.rust.HostServicesRuntime
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustMessageStore
import one.meshcore.rust.stores.RustReactionStore
import one.meshcore.rustffi.toFfiBytes
import one.meshcore.rustffi.toMc1Uuid
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.testDeviceDto
import uniffi.mc1_app.PushEvent
import uniffi.mc1_ffi.FfiSessionAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ReactionMessageServiceSendTest {
    private data class RecordedReaction(val targetMessageId: Uuid, val emoji: String, val senderName: String)

    private class ObservingReactionRecorder(private val sendError: (() -> Throwable)? = null) {
        val reactions = mutableListOf<RecordedReaction>()

        fun dispatch(action: FfiSessionAction) {
            if (action is FfiSessionAction.EnqueueReaction) {
                sendError?.invoke()?.let { throw it }
                reactions += RecordedReaction(action.targetMessageId.toMc1Uuid(), action.emoji, action.senderName)
            }
        }
    }

    @Test
    fun channelAndDirectReactionsEnqueueInRustSendQueueAndReportFailures() = runTest {
        TestRustRuntime("mc1-rxn-send-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            val reactionStore = RustReactionStore(runtime.hostProvider)
            val messageStore = RustMessageStore(runtime.hostProvider)

            fun sender(recorder: ObservingReactionRecorder): MessageServiceReactionSender {
                val messages = MessageService(
                    store = messageStore,
                    dispatchSessionAction = recorder::dispatch,
                    prepareChannelMessageAction = { radioId, text, forceGroupText, senderNameOverride ->
                        runtime.host.runBlockingIo {
                            it.prepareChannelMessage(radioId, text, forceGroupText, senderNameOverride)
                        }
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
                status = MessageStatus.DELIVERED,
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
        }
    }

    private fun channelMessage() = ChatFixtures.message(
        text = "Hello world",
        timestamp = TARGET_TIMESTAMP,
        direction = MessageDirection.INCOMING,
        status = MessageStatus.DELIVERED,
        contactID = null,
        channelIndex = CHANNEL_INDEX,
        senderNodeName = "Alice",
    )

    private companion object {
        const val TARGET_TIMESTAMP = 1_704_067_200L
        const val CHANNEL_INDEX = 3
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
            status = MessageStatus.DELIVERED,
            contactID = null,
            channelIndex = 3,
            senderNodeName = sender,
        )

    @Test
    fun alreadyReactedShortCircuitsWithoutSending() = runTest {
        val message = channelMessage(sender = "Alice")
        TestRustRuntime("mc1-rxn-dup-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = message.radioID, publicKey = ByteArray(32) { 0x01 })),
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
                        channelIndex = 3,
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
                        radioId = ChatFixtures.freshUuid().toFfiBytes(),
                        messageId = foreignMessageId.toFfiBytes(),
                        summary = "🔥:1",
                        contactId = null,
                        channelIndex = 0u,
                    ),
                )
                services.dispatchRustEvent(
                    PushEvent.ReactionCommitted(
                        radioId = ChatFixtures.RADIO.toFfiBytes(),
                        messageId = activeMessageId.toFfiBytes(),
                        summary = "👍:1",
                        contactId = null,
                        channelIndex = 0u,
                    ),
                )
                runCurrent()

                assertEquals(
                    listOf<MessageStatusEvent>(MessageStatusEvent.ReactionCommitted(activeMessageId, "👍:1")),
                    observed,
                )
                collectJob.cancel()
            } finally {
                services.close()
            }
        }
    }

    private companion object {
        const val NOW = 1_704_067_500.0
    }
}
