package one.meshcore.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.MessageDto
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.testing.chat.ChatFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatThreadSendFaultTest {
    @Test
    fun aDeleteExceptionKeepsTheRowAndReportsTheShippedSentence() = runTest {
        val messages = threadRows()
        val store = FakeChatThreadStore(rows = messages).apply {
            deleteFailure = IllegalStateException("db locked")
        }
        var notifications = 0
        val (viewModel, _) = makeThreadViewModel(
            store = store,
            onConversationsChanged = { notifications += 1 },
        )
        viewModel.loadInitial()
        runCurrent()
        notifications = 0

        viewModel.deleteMessage(messages[1].id)
        runCurrent()

        assertEquals(
            ChatErrorMessages.developerEnglish().deleteMessageFailed,
            viewModel.renderState.value.errorMessage,
        )
        assertEquals(messages.map { it.id }, viewModel.renderState.value.items.map { it.id })
        assertTrue(store.deletedIds.isEmpty())
        assertEquals(0, notifications)
    }

    @Test
    fun aCancelledDeletePropagatesAndKeepsTheRow() = runTest {
        val messages = threadRows()
        val stopped = CancellationException("superseded")
        val store = FakeChatThreadStore(rows = messages).apply {
            deleteFailure = stopped
        }
        val (viewModel, _) = makeThreadViewModel(store = store)
        viewModel.loadInitial()
        runCurrent()

        val cancelled = assertFailsWith<CancellationException> {
            viewModel.deleteMessage(messages[1].id)
        }

        assertSame(stopped, cancelled)
        assertNull(viewModel.renderState.value.errorMessage)
        assertEquals(messages.map { it.id }, viewModel.renderState.value.items.map { it.id })
        assertTrue(store.deletedIds.isEmpty())
    }

    @Test
    fun aPendingCreateExceptionReportsSendFailedAndShowsNoBubble() = runTest {
        val (viewModel, threadStore) = dmSender(createFailure = IllegalStateException("db locked"))
        viewModel.loadInitial()
        runCurrent()

        viewModel.sendMessage("hi")
        runCurrent()

        assertEquals(ChatErrorMessages.developerEnglish().sendFailed, viewModel.renderState.value.sendErrorMessage)
        assertTrue(viewModel.renderState.value.items.isEmpty())
        assertTrue(threadStore.failedIds.isEmpty())
    }

    @Test
    fun aCancelledPendingCreatePropagatesAndShowsNoBubble() = runTest {
        val stopped = CancellationException("superseded")
        val (viewModel, _) = dmSender(createFailure = stopped)
        viewModel.loadInitial()
        runCurrent()

        val cancelled = assertFailsWith<CancellationException> { viewModel.sendMessage("hi") }

        assertSame(stopped, cancelled)
        assertNull(viewModel.renderState.value.sendErrorMessage)
        assertTrue(viewModel.renderState.value.items.isEmpty())
    }

    @Test
    fun aCancelledPreEnqueuePropagatesAndMarksTheBubbleFailed() = runTest {
        val stopped = CancellationException("superseded")
        val (viewModel, threadStore) = dmSender(enqueueFailure = stopped)
        viewModel.loadInitial()
        runCurrent()
        threadStore.markFailedSendsSeenCalls = 0

        val cancelled = assertFailsWith<CancellationException> { viewModel.sendMessage("hi") }

        assertSame(stopped, cancelled)
        assertNull(viewModel.renderState.value.sendErrorMessage)
        val item = viewModel.renderState.value.items.single()
        assertEquals(MessageStatus.FAILED, item.footer.status)
        assertEquals(listOf(item.id), threadStore.failedIds)
        assertEquals(1, threadStore.markFailedSendsSeenCalls)
    }

    @Test
    fun aCancelledPostEnqueuePropagatesAndLeavesTheBubblePending() = runTest {
        val stopped = CancellationException("superseded")
        val (viewModel, threadStore) = dmSender(
            enqueueFailure = stopped,
            hasPendingSend = { true },
        )
        viewModel.loadInitial()
        runCurrent()
        threadStore.markFailedSendsSeenCalls = 0

        val cancelled = assertFailsWith<CancellationException> { viewModel.sendMessage("hi") }

        assertSame(stopped, cancelled)
        assertNull(viewModel.renderState.value.sendErrorMessage)
        assertEquals(MessageStatus.PENDING, viewModel.renderState.value.items.single().footer.status)
        assertTrue(threadStore.failedIds.isEmpty())
        assertEquals(0, threadStore.markFailedSendsSeenCalls)
    }
}

private fun threadRows(): List<MessageDto> = listOf(
    ChatFixtures.message(text = "one"),
    ChatFixtures.message(text = "two"),
    ChatFixtures.message(text = "three"),
)

private fun TestScope.dmSender(
    createFailure: Throwable? = null,
    enqueueFailure: Throwable? = null,
    hasPendingSend: (suspend (Uuid) -> Boolean)? = null,
): Pair<ChatThreadViewModel, FakeChatThreadStore> {
    val threadStore = FakeChatThreadStore().apply {
        extraHasPendingSend = hasPendingSend ?: { false }
    }
    val stepper = RecordingRustEngineStepper(sendError = enqueueFailure?.let { failure -> { failure } })
    val ids = SequentialIds()
    val messageService = testMessageService(
        store = threadStore.asMessageStore(),
        stepper = stepper,
        newMessageId = {
            createFailure?.let { throw it }
            ids.next()
        },
    )
    val contact = ChatFixtures.contact(name = "Bob", id = ChatFixtures.CONTACT)
    val (viewModel, _) = makeThreadViewModel(
        store = threadStore,
        currentContact = { contact },
        messageService = { messageService },
    )
    return viewModel to threadStore
}
