package one.meshcore.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.testing.chat.ChatFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class ChatThreadRetryPersistenceTest {
    private companion object {
        const val CHANNEL_INDEX = 0
    }

    private class Harness(
        val viewModel: ChatThreadViewModel,
        val stepper: RecordingRustEngineStepper,
        val messageID: Uuid,
        val contact: ContactDto,
    )

    private suspend fun TestScope.harness(): Harness {
        val stepper = RecordingRustEngineStepper()
        val contact = ChatFixtures.contact(name = "Bob", id = ChatFixtures.CONTACT)
        val ids = SequentialIds()
        val failed = ChatFixtures.message(
            id = ids.next(),
            text = "hi",
            status = MessageStatus.DM_FAILED,
            contactID = contact.id,
        )
        val store = FakeChatThreadStore(rows = listOf(failed))
        val messageService = testMessageService(store.asMessageStore(), stepper, ids = ids)
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            currentContact = { contact },
            messageService = { messageService },
        )
        viewModel.loadInitial()
        runCurrent()
        return Harness(viewModel, stepper, failed.id, contact)
    }

    @Test
    fun `retry enqueues DM resend to Rust and flips bubble to pending`() = runTest {
        val harness = harness()

        harness.viewModel.retryMessage(harness.messageID)

        val input = assertIs<RecordedRustSend.Dm>(harness.stepper.sends.single())
        assertEquals(harness.messageID, input.messageId)
        assertEquals(harness.contact.id, input.contactId)
        assertEquals(false, input.isResend, "failed-bubble Retry is a first-send retry, not Send Again")
        assertEquals(MessageStatus.DM_PENDING, harness.viewModel.renderState.value.items.single().footer.status)
    }

    @Test
    fun `dm send again of a delivered row does not drop it to pending`() = runTest {
        val stepper = RecordingRustEngineStepper()
        val ids = SequentialIds()
        val contact = ChatFixtures.contact(name = "Bob", id = ChatFixtures.CONTACT)
        val delivered = ChatFixtures.message(
            id = ids.next(),
            text = "dm delivered",
            status = MessageStatus.DM_DELIVERED,
            contactID = contact.id,
        )
        val store = FakeChatThreadStore(rows = listOf(delivered))
        val messageService = testMessageService(store.asMessageStore(), stepper, ids = ids)
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            currentContact = { contact },
            messageService = { messageService },
        )

        viewModel.loadInitial()
        runCurrent()
        viewModel.retryMessage(delivered.id, isResend = true)
        runCurrent()

        assertEquals(MessageStatus.DM_DELIVERED, viewModel.renderState.value.items.single().footer.status)
        val input = assertIs<RecordedRustSend.Dm>(stepper.sends.single())
        assertEquals(true, input.isResend)
    }

    @Test
    fun `send again of a failed DM enqueues a resend`() = runTest {
        val harness = harness()
        harness.viewModel.retryMessage(harness.messageID, isResend = true)
        val input = assertIs<RecordedRustSend.Dm>(harness.stepper.sends.single())
        assertEquals(true, input.isResend)
    }

    @Test
    fun `channel retry enqueues channel resend to Rust and flips bubble to pending`() = runTest {
        val stepper = RecordingRustEngineStepper()
        val ids = SequentialIds()
        val failed = ChatFixtures.message(
            id = ids.next(),
            text = "chan",
            status = MessageStatus.CHANNEL_FAILED,
            contactID = null,
            channelID = ChatFixtures.CHANNEL,
        )
        val store = FakeChatThreadStore(rows = listOf(failed))
        val messageService = testMessageService(store.asMessageStore(), stepper, ids = ids)
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            conversationID = ChatConversationID.channel(ChatFixtures.RADIO, ChatFixtures.CHANNEL),
            messageService = { messageService },
        )

        viewModel.loadInitial()
        runCurrent()
        viewModel.retryMessage(failed.id)
        runCurrent()

        val input = assertIs<RecordedRustSend.Channel>(stepper.sends.single())
        assertEquals(failed.id, input.messageId)
        assertEquals(true, input.isResend)
        assertEquals(MessageStatus.CHANNEL_PENDING, viewModel.renderState.value.items.single().footer.status)
    }

    @Test
    fun `channel send again of a sent row does not drop it to pending`() = runTest {
        val stepper = RecordingRustEngineStepper()
        val ids = SequentialIds()
        val sent = ChatFixtures.message(
            id = ids.next(),
            text = "chan",
            status = MessageStatus.CHANNEL_SENT,
            contactID = null,
            channelID = ChatFixtures.CHANNEL,
        )
        val store = FakeChatThreadStore(rows = listOf(sent))
        val messageService = testMessageService(store.asMessageStore(), stepper, ids = ids)
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            conversationID = ChatConversationID.channel(ChatFixtures.RADIO, ChatFixtures.CHANNEL),
            messageService = { messageService },
        )

        viewModel.loadInitial()
        runCurrent()
        viewModel.retryMessage(sent.id, isResend = true)
        runCurrent()

        assertEquals(
            MessageStatus.CHANNEL_SENT,
            viewModel.renderState.value.items.single().footer.status,
            "Send Again must not clobber terminal .sent so a later drain cannot fail an already-broadcast packet",
        )
        val input = assertIs<RecordedRustSend.Channel>(stepper.sends.single())
        assertEquals(true, input.isResend)
    }

    @Test
    fun `channel send again without a send queue reports unable to send`() = runTest {
        val sent = ChatFixtures.message(
            status = MessageStatus.CHANNEL_SENT,
            contactID = null,
            channelID = ChatFixtures.CHANNEL,
        )
        val store = FakeChatThreadStore(rows = listOf(sent))
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            conversationID = ChatConversationID.channel(ChatFixtures.RADIO, ChatFixtures.CHANNEL),
            messageService = { null },
        )
        viewModel.loadInitial()
        runCurrent()
        viewModel.retryMessage(sent.id, isResend = true)
        runCurrent()

        assertEquals(MessageStatus.CHANNEL_SENT, viewModel.renderState.value.items.single().footer.status)
        assertEquals(
            ChatErrorMessages.developerEnglish().unableToSend,
            viewModel.renderState.value.sendErrorMessage,
        )
    }

    @Test
    fun `retry without a live send queue leaves the failed DM unparked`() = runTest {
        val failed = ChatFixtures.message(
            status = MessageStatus.DM_FAILED,
            contactID = ChatFixtures.CONTACT,
        )
        val store = FakeChatThreadStore(rows = listOf(failed))
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            currentContact = { ChatFixtures.contact(name = "Bob", id = ChatFixtures.CONTACT) },
            messageService = { null },
        )
        viewModel.loadInitial()
        runCurrent()
        viewModel.retryMessage(failed.id)
        runCurrent()

        assertEquals(0, store.retriedPendingSends.size)
        assertEquals(MessageStatus.DM_FAILED, viewModel.renderState.value.items.single().footer.status)
        assertEquals(null, viewModel.renderState.value.sendErrorMessage)
    }

    @Test
    fun `send again without a live send queue leaves the failed DM unparked`() = runTest {
        val failed = ChatFixtures.message(
            status = MessageStatus.DM_FAILED,
            contactID = ChatFixtures.CONTACT,
        )
        val store = FakeChatThreadStore(rows = listOf(failed))
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            currentContact = { ChatFixtures.contact(name = "Bob", id = ChatFixtures.CONTACT) },
            messageService = { null },
        )
        viewModel.loadInitial()
        runCurrent()
        viewModel.retryMessage(failed.id, isResend = true)
        runCurrent()

        assertEquals(0, store.retriedPendingSends.size)
        assertEquals(MessageStatus.DM_FAILED, viewModel.renderState.value.items.single().footer.status)
        assertEquals(
            ChatErrorMessages.developerEnglish().unableToSend,
            viewModel.renderState.value.sendErrorMessage,
        )
    }

    @Test
    fun `retry without a live send queue leaves the failed channel unparked`() = runTest {
        val failed = ChatFixtures.message(
            status = MessageStatus.CHANNEL_FAILED,
            contactID = null,
            channelID = ChatFixtures.CHANNEL,
        )
        val store = FakeChatThreadStore(rows = listOf(failed))
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            conversationID = ChatConversationID.channel(ChatFixtures.RADIO, ChatFixtures.CHANNEL),
            messageService = { null },
        )
        viewModel.loadInitial()
        runCurrent()
        viewModel.retryMessage(failed.id)
        runCurrent()

        assertEquals(0, store.retriedPendingSends.size)
        assertEquals(MessageStatus.CHANNEL_FAILED, viewModel.renderState.value.items.single().footer.status)
        assertEquals(null, viewModel.renderState.value.sendErrorMessage)
    }

    @Test
    fun `a second retry while the first is in flight is ignored`() = runTest {
        val failed = ChatFixtures.message(
            status = MessageStatus.DM_FAILED,
            contactID = ChatFixtures.CONTACT,
        )
        val contact = ChatFixtures.contact(name = "Bob", id = ChatFixtures.CONTACT)
        val store = FakeChatThreadStore(rows = listOf(failed))
        val gate = CompletableDeferred<Unit>()
        var stepCalls = 0
        val stepper = RecordingRustEngineStepper(
            beforeSend = {
                stepCalls += 1
                gate.await()
            },
        )
        val messageService = testMessageService(store.asMessageStore(), stepper)
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            currentContact = { contact },
            messageService = { messageService },
        )
        viewModel.loadInitial()

        val first = async { viewModel.retryMessage(failed.id) }
        runCurrent()
        val second = async { viewModel.retryMessage(failed.id) }
        runCurrent()
        assertEquals(1, stepCalls)
        gate.complete(Unit)
        first.await()
        second.await()
        assertEquals(1, stepCalls)
    }

    @Test
    fun `retry persist fault keeps failed and reports error`() = runTest {
        val failed = ChatFixtures.message(
            status = MessageStatus.DM_FAILED,
            contactID = ChatFixtures.CONTACT,
        )
        val contact = ChatFixtures.contact(name = "Bob", id = ChatFixtures.CONTACT)
        val store = FakeChatThreadStore(rows = listOf(failed))
        var stepCalls = 0
        val stepper = RecordingRustEngineStepper(
            beforeSend = { stepCalls += 1 },
            sendError = { MessageServiceException.PersistenceError(IllegalStateException("rust store down")) },
        )
        val messageService = testMessageService(store.asMessageStore(), stepper)
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            currentContact = { contact },
            messageService = { messageService },
        )
        viewModel.loadInitial()
        runCurrent()
        viewModel.retryMessage(failed.id)
        runCurrent()

        assertEquals(1, stepCalls)
        assertEquals(MessageStatus.DM_FAILED, viewModel.renderState.value.items.single().footer.status)
        assertEquals(
            ChatErrorMessages.developerEnglish().sendQueuePersistFailed,
            viewModel.renderState.value.sendErrorMessage,
        )
    }
}
