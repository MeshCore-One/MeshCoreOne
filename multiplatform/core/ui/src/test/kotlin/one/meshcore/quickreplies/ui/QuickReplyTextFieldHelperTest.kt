package one.meshcore.quickreplies.ui

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class QuickReplyTextFieldHelperTest {
    @Test
    fun emptyEditorInsertsConsecutiveTokensAtCaret() {
        var value = initialQuickReplyTextFieldValue("")
        value = insertQuickReplyToken(value, "{path}")
        assertEquals("{path}", value.text)
        assertEquals(TextRange(6), value.selection)

        value = insertQuickReplyToken(value, "{snr}")
        assertEquals("{path}{snr}", value.text)
        assertEquals(TextRange(11), value.selection)
    }

    @Test
    fun existingTemplateAppendsAtEndAndHandlesMidTextAndRangeReplacement() {
        val initial = initialQuickReplyTextFieldValue("ack, {path}")
        assertEquals(TextRange(11), initial.selection)
        val appended = insertQuickReplyToken(initial, "{snr}")
        assertEquals("ack, {path}{snr}", appended.text)
        assertEquals(TextRange(16), appended.selection)

        val midCaret = TextFieldValue(text = "ack, {path}", selection = TextRange(4))
        val insertedMid = insertQuickReplyToken(midCaret, "{snr}")
        assertEquals("ack,{snr} {path}", insertedMid.text)
        assertEquals(TextRange(9), insertedMid.selection)

        val ranged = TextFieldValue(text = "ack,{snr} {path}", selection = TextRange(10, 16))
        val replaced = insertQuickReplyToken(ranged, "{time}")
        assertEquals("ack,{snr} {time}", replaced.text)
        assertEquals(TextRange(16), replaced.selection)
    }

    @Test
    fun surrogatePairEmojiAndOutOfBoundsSelectionDoNotSplitSurrogates() {
        val emoji = "\uD83D\uDCE1"
        val afterEmoji = TextFieldValue(text = "$emoji ", selection = TextRange(3))
        val inserted = insertQuickReplyToken(afterEmoji, "{path}")
        assertEquals("$emoji {path}", inserted.text)
        assertEquals(TextRange(9), inserted.selection)

        val midSurrogate = TextFieldValue(text = emoji, selection = TextRange(1))
        val safeInserted = insertQuickReplyToken(midSurrogate, "{path}")
        assertEquals("{path}$emoji", safeInserted.text)
        assertEquals(TextRange(6), safeInserted.selection)

        val midSurrogateRange = TextFieldValue(text = "${emoji}ok", selection = TextRange(1, 3))
        val replacedEmoji = insertQuickReplyToken(midSurrogateRange, "{snr}")
        assertEquals("{snr}k", replacedEmoji.text)
        assertEquals(TextRange(5), replacedEmoji.selection)

        val outOfBounds = TextFieldValue(text = "hi", selection = TextRange(99))
        val clamped = insertQuickReplyToken(outOfBounds, "{time}")
        assertEquals("hi{time}", clamped.text)
        assertEquals(TextRange(8), clamped.selection)
    }

    @Test
    fun activeCompositionIsCommittedClearedWhenInsertingToken() {
        val composing = TextFieldValue(
            text = "hi ni",
            selection = TextRange(5),
            composition = TextRange(3, 5),
        )
        val inserted = insertQuickReplyToken(composing, "{path}")
        assertEquals("hi ni{path}", inserted.text)
        assertEquals(TextRange(11), inserted.selection)
        assertNull(inserted.composition)
    }
}
