package one.meshcore.chat.mcoimg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.chat.ChatConstants
import one.meshcore.mcoimg.MCOImageEncodedRaster
import one.meshcore.mcoimg.MCOImageWireBudget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PixelPaintDraftTest {
    @Test
    fun paintInterpolatesAcrossDraggedCellsAndBreaksSegmentOutsideCanvas() {
        val draft = PixelPaintDraft()
        draft.paint(0, 0)
        draft.paint(3, 0)
        draft.paint(-1, 0)
        draft.paint(5, 0)
        draft.endStroke()

        val pixels = draft.current().pixels
        assertEquals(PixelPaintDraft.INITIAL_BRUSH, pixels[0])
        assertEquals(PixelPaintDraft.INITIAL_BRUSH, pixels[1])
        assertEquals(PixelPaintDraft.INITIAL_BRUSH, pixels[2])
        assertEquals(PixelPaintDraft.INITIAL_BRUSH, pixels[3])
        assertEquals(PixelPaintDraft.BACKGROUND, pixels[4])
        assertEquals(PixelPaintDraft.INITIAL_BRUSH, pixels[5])
        assertTrue(draft.current().canUndo)
    }

    @Test
    fun floodFillAndUndoRedoHistoryRespectLimit() {
        val draft = PixelPaintDraft()
        draft.selectColor(3)
        draft.fill(0, 0)
        assertTrue(draft.current().pixels.all { it == 3 })
        assertTrue(draft.current().canUndo)

        draft.undo()
        assertTrue(draft.current().isBlank)
        assertTrue(draft.current().canRedo)

        draft.redo()
        assertTrue(draft.current().pixels.all { it == 3 })

        repeat(PixelPaintDraft.HISTORY_LIMIT + 10) { step ->
            draft.selectColor(step % 7 + 1)
            draft.fill(0, 0)
        }
        assertEquals(PixelPaintDraft.HISTORY_LIMIT, draft.current().undoStack.size)
    }

    @Test
    fun selectingColorResetsEraserToBrush() {
        val draft = PixelPaintDraft()
        draft.selectTool(PixelPaintTool.ERASER)
        assertEquals(PixelPaintTool.ERASER, draft.current().tool)

        draft.selectColor(4)
        assertEquals(PixelPaintTool.BRUSH, draft.current().tool)
        assertEquals(4, draft.current().selectedColor)
    }

    @Test
    fun transportResolvesLimitsAndEncodedByteCounts() = runTest {
        val direct = PixelPaintTransport.resolve(isChannel = false, supportsChannelData = false)
        val channelText = PixelPaintTransport.resolve(isChannel = true, supportsChannelData = false)
        val channelData = PixelPaintTransport.resolve(isChannel = true, supportsChannelData = true)

        assertEquals(ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES, direct.byteLimit)
        assertEquals(ChatConstants.MAX_CHANNEL_MESSAGE_TOTAL_LENGTH_BYTES, channelText.byteLimit)
        assertEquals(MCOImageWireBudget.MAXIMUM_CHANNEL_DATA_BYTES, channelData.byteLimit)

        val draft = PixelPaintDraft()
        val senderBytes = "Alice".encodeToByteArray().size
        val directEncoded = encodePixelDrawing(
            image = draft.current().image,
            transport = direct,
            senderNameByteCount = senderBytes,
            dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        ) { 0 }
        val channelTextEncoded = encodePixelDrawing(
            image = draft.current().image,
            transport = channelText,
            senderNameByteCount = senderBytes,
            dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        ) { 0 }
        assertEquals(directEncoded.text.encodeToByteArray().size, directEncoded.wireByteCount)
        assertEquals(
            senderBytes + 2 + channelTextEncoded.text.encodeToByteArray().size,
            channelTextEncoded.wireByteCount,
        )

        draft.measure(channelData, "Alice") { image, t, nameBytes ->
            encodePixelDrawing(image, t, nameBytes, kotlinx.coroutines.Dispatchers.Unconfined) { 0 }
        }
        val measured = draft.current().encodedByteCount
        assertNotNull(measured)
        assertTrue(measured <= channelData.byteLimit)
    }

    @Test
    fun beginRunAdmitsValidDrawingAndResetsDraft() = runTest {
        val draft = PixelPaintDraft()
        draft.paint(1, 1)
        draft.endStroke()

        var ready = true
        val attempt = assertNotNull(draft.begin { ready })
        assertTrue(draft.current().isSubmitting)

        var willSendCalled = false
        var admittedCalled = false
        var sentText: String? = null
        draft.run(
            attempt = attempt,
            transport = PixelPaintTransport.DIRECT,
            senderName = { "Alice" },
            isReady = { ready },
            onSend = { text ->
                sentText = text
                true
            },
            onWillSend = { willSendCalled = true },
            onAdmitted = { admittedCalled = true },
            encode = { _, _, _ -> MCOImageEncodedRaster("im3:g/5WjAL`NA", "im3:g/5WjAL`NA".length) },
        )

        assertTrue(willSendCalled)
        assertTrue(admittedCalled)
        assertEquals("im3:g/5WjAL`NA", sentText)
        assertTrue(draft.current().isBlank)
        assertFalse(draft.current().isSubmitting)
        assertNull(draft.current().errorMessage)
    }

    @Test
    fun runRejectsOverBudgetAndRemoveCancelsInFlightSubmission() = runTest {
        val draft = PixelPaintDraft()
        val messages = PixelPaintErrorMessages(
            tooLargeTitle = "Too Large",
            tooLargeDirect = { bytes, limit -> "over $bytes/$limit" },
        )
        val firstAttempt = assertNotNull(draft.begin { true })
        val oversized = "im3:" + "A".repeat(ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES)
        draft.run(
            attempt = firstAttempt,
            transport = PixelPaintTransport.DIRECT,
            senderName = { "Alice" },
            isReady = { true },
            onSend = { true },
            onWillSend = {},
            onAdmitted = { error("must not admit over budget") },
            messages = messages,
            encode = { _, _, _ -> MCOImageEncodedRaster(oversized, oversized.length) },
        )
        assertEquals("Too Large", draft.current().errorTitle)
        assertNotNull(draft.current().errorMessage)
        assertFalse(draft.current().isSubmitting)

        val gate = CompletableDeferred<Boolean>()
        val secondAttempt = assertNotNull(draft.begin { true })
        var admittedAfterRemove = false
        val job = launch {
            draft.run(
                attempt = secondAttempt,
                transport = PixelPaintTransport.DIRECT,
                senderName = { "Alice" },
                isReady = { true },
                onSend = { gate.await() },
                onWillSend = {},
                onAdmitted = { admittedAfterRemove = true },
                encode = { _, _, _ -> MCOImageEncodedRaster("im3:g/5WjAL`NA", "im3:g/5WjAL`NA".length) },
            )
        }
        draft.track(job)
        runCurrent()
        assertTrue(draft.current().isAdmitting)
        draft.remove()
        gate.complete(true)
        runCurrent()

        assertFalse(admittedAfterRemove)
        assertFalse(draft.current().isSubmitting)
        assertFalse(draft.current().isAdmitting)
    }
}
