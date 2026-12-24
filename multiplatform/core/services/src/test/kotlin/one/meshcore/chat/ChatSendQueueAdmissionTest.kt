package one.meshcore.chat

import one.meshcore.backup.MessageDto
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.testing.chat.ChatFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NewMessagesDividerTest {
    private fun rows(count: Int): List<MessageDto> = (0 until count).map {
        ChatFixtures.dmMessage(timestamp = 1_000L + it, createdAt = ChatFixtures.BASE_EPOCH_SECONDS + it)
    }

    @Test
    fun `no divider without an unread backlog`() {
        assertNull(computeNewMessagesDivider(rows(20), unreadCount = 0, isDM = true))
    }

    @Test
    fun `divider shows for a single unread message`() {
        val messages = rows(20)
        assertEquals(messages[19].id, computeNewMessagesDivider(messages, unreadCount = 1, isDM = true))
    }

    @Test
    fun `divider shows for a backlog smaller than one screen`() {
        val messages = rows(20)
        assertEquals(messages[15].id, computeNewMessagesDivider(messages, unreadCount = 5, isDM = true))
    }

    @Test
    fun `divider lands on the first unread row of the recent block`() {
        val messages = rows(20)
        val id = computeNewMessagesDivider(messages, unreadCount = 12, isDM = true)
        assertEquals(messages[8].id, id)
    }

    @Test
    fun `divider shows at exactly eleven unread`() {
        val messages = rows(20)
        val id = computeNewMessagesDivider(messages, unreadCount = 11, isDM = true)
        assertEquals(messages[9].id, id)
    }

    @Test
    fun `divider clamps to the oldest loaded row when unread exceeds the page`() {
        val messages = rows(30)
        val id = computeNewMessagesDivider(messages, unreadCount = 50, isDM = true)
        assertEquals(messages[0].id, id)
    }

    @Test
    fun `divider advances past a hidden outgoing reaction at the boundary`() {
        val messages = rows(20).toMutableList()
        val boundary = 8
        messages[boundary] = ChatFixtures.message(
            id = messages[boundary].id,
            text = "👍",
            timestamp = 1_000L + boundary,
            createdAt = ChatFixtures.BASE_EPOCH_SECONDS + boundary,
            direction = MessageDirection.OUTGOING,
            status = MessageStatus.SENT,
        )
        val id = computeNewMessagesDivider(
            messages,
            unreadCount = 12,
            isDM = true,
            isHiddenReaction = { m, _ -> isHiddenOutgoingReaction(m) { it.text == "👍" } },
        )
        assertEquals(messages[boundary + 1].id, id)
    }

    @Test
    fun `hidden outgoing reaction keeps a failed reaction visible`() {
        val failed = ChatFixtures.message(
            text = "👍",
            direction = MessageDirection.OUTGOING,
            status = MessageStatus.FAILED,
        )
        assertEquals(false, isHiddenOutgoingReaction(failed) { true })
    }
}

class ParseChannelMessageTest {
    private fun parse(text: String) = parseChannelMessage(text)

    @Test
    fun parsesStandardNameTextFormat() {
        val (sender, text) = parse("NodeAlpha: Hello world")
        assertEquals("NodeAlpha", sender)
        assertEquals("Hello world", text)
    }

    @Test
    fun handlesMultipleColons() {
        val (sender, text) = parse("Node: time is 12:30:00")
        assertEquals("Node", sender)
        assertEquals("time is 12:30:00", text)
    }

    @Test
    fun returnsNullSenderForTextWithoutColon() {
        val (sender, text) = parse("just plain text")
        assertNull(sender)
        assertEquals("just plain text", text)
    }

    @Test
    fun returnsNullSenderForEmptyString() {
        val (sender, text) = parse("")
        assertNull(sender)
        assertEquals("", text)
    }

    @Test
    fun handlesColonOnly() {
        val (sender, text) = parse(":")
        assertNull(sender)
        assertEquals(":", text)
    }

    @Test
    fun trimsWhitespaceFromSenderAndText() {
        val (sender, text) = parse("  NodeName  :  hello there  ")
        assertEquals("NodeName", sender)
        assertEquals("hello there", text)
    }

    @Test
    fun handlesColonAtStart() {
        val (sender, text) = parse(": some text")
        assertNull(sender)
        assertEquals(": some text", text)
    }

    @Test
    fun handlesEmojiInName() {
        val (sender, text) = parse("Node🔥: hello")
        assertEquals("Node🔥", sender)
        assertEquals("hello", text)
    }

    @Test
    fun handlesUnicodeCharacters() {
        val (sender, text) = parse("Ñoño: café time")
        assertEquals("Ñoño", sender)
        assertEquals("café time", text)
    }

    @Test
    fun handlesSenderAndColonWithNoText() {
        val (sender, text) = parse("NodeName:")
        assertNull(sender)
        assertEquals("NodeName:", text)
    }
}
