package one.meshcore.notification

import one.meshcore.model.Uuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConversationKeyTargetTest {
    private val radio = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
    private val contact = Uuid.normalized("BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB")
    private val session = Uuid.normalized("CCCCCCCC-CCCC-CCCC-CCCC-CCCCCCCCCCCC")
    private val channel = Uuid.normalized("DDDDDDDD-DDDD-DDDD-DDDD-DDDDDDDDDDDD")

    @Test
    fun `direct key decodes to its contact`() {
        val target = ConversationKey.direct(contact).target()
        assertEquals(ConversationTarget.Direct(contact), target)
    }

    @Test
    fun `channel key decodes to its radio and channel id`() {
        val target = ConversationKey.channel(radio, channel).target()
        assertEquals(ConversationTarget.Channel(radio, channel), target)
    }

    @Test
    fun `room key decodes to its session`() {
        val target = ConversationKey.room(session).target()
        assertEquals(ConversationTarget.Room(session), target)
    }

    @Test
    fun `an unknown prefix decodes to null`() {
        assertNull(ConversationKey("map-1-2").target())
    }

    @Test
    fun `a channel key without a channel id decodes to null`() {
        assertNull(ConversationKey("channel-${radio.value}").target())
    }

    @Test
    fun `a legacy slot channel key or malformed uuid decodes to null`() {
        assertNull(ConversationKey("channel-${radio.value}-0").target())
        assertNull(ConversationKey("channel-${radio.value}:not-a-uuid").target())
    }

    @Test
    fun `a dm reaction taps into the contact conversation`() {
        val key = reaction(contactID = contact, channelID = null).conversationKey()
        assertEquals(ConversationTarget.Direct(contact), key?.target())
    }

    @Test
    fun `a channel reaction taps into the channel conversation`() {
        val key = reaction(contactID = null, channelID = channel).conversationKey()
        assertEquals(ConversationTarget.Channel(radio, channel), key?.target())
    }

    @Test
    fun `a reaction with neither target has no tap key`() {
        assertNull(reaction(contactID = null, channelID = null).conversationKey())
    }

    @Test
    fun `only a direct conversation carries failed-reply actions`() {
        assertTrue(ConversationKey.direct(contact).carriesDirectMessageActions())
        assertFalse(ConversationKey.channel(radio, channel).carriesDirectMessageActions())
        assertFalse(ConversationKey.room(session).carriesDirectMessageActions())
    }

    private fun reaction(contactID: Uuid?, channelID: Uuid?) = ReactionNotification(
        reactorName = "Bob",
        emoji = "👍",
        messagePreview = "hi",
        messageID = session,
        contactID = contactID,
        channelID = channelID,
        radioID = radio,
        playSound = true,
    )
}
