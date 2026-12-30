package one.meshcore.chat

import one.meshcore.model.BroadcastDeliveryStatus
import one.meshcore.model.ContactType
import one.meshcore.model.DmDeliveryStatus
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.testing.chat.ChatFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MessageDomainTest {
    @Test
    fun wireSentDatePrefersSenderTimestampWhenCorrected() {
        val corrected = ChatFixtures.message(
            timestamp = 1_700_000_000,
            senderTimestamp = 100,
            timestampCorrected = true,
        )
        assertEquals(100.0, corrected.wireSentDateEpochSeconds)

        val uncorrected = ChatFixtures.message(timestamp = 1_700_000_000, senderTimestamp = null)
        assertEquals(1_700_000_000.0, uncorrected.wireSentDateEpochSeconds)
    }

    @Test
    fun reactionTimestampPrefersSenderTimestamp() {
        assertEquals(100, ChatFixtures.message(timestamp = 5000, senderTimestamp = 100).reactionTimestamp)
        assertEquals(5000, ChatFixtures.message(timestamp = 5000, senderTimestamp = null).reactionTimestamp)
    }
}

class MessagePathFormatterTest {
    private fun message(pathLength: Int, pathNodes: ByteArray?) = ChatFixtures.message(
        direction = MessageDirection.INCOMING,
    ).copy(pathLength = pathLength, pathNodes = pathNodes)

    @Test
    fun `direct-routed message formats as the direct label`() {
        val message = message(pathLength = ChatConstants.FLOOD_PATH_SENTINEL, pathNodes = null)
        assertEquals("Direct", MessagePathFormatter.format(message, "Direct", "Flood"))
    }

    @Test
    fun `single destination-marker byte formats as the direct label`() {
        val message = message(pathLength = 0x01, pathNodes = byteArrayOf(0xFF.toByte()))
        assertEquals("Direct", MessagePathFormatter.format(message, "Direct", "Flood"))
    }

    @Test
    fun `flood-routed message with no path nodes formats as the flood label`() {
        val message = message(pathLength = 0, pathNodes = null)
        assertEquals("Flood", MessagePathFormatter.format(message, "Direct", "Flood"))
    }

    @Test
    fun `short hop chain joins hex nodes with commas`() {
        val message = message(pathLength = 0x03, pathNodes = byteArrayOf(0xA3.toByte(), 0x7F, 0x42))
        assertEquals("A3,7F,42", MessagePathFormatter.format(message, "Direct", "Flood"))
    }

    @Test
    fun `four hop chain is shown in full`() {
        val nodes = byteArrayOf(0xA3.toByte(), 0x7F, 0x42, 0xB2.toByte())
        val message = message(pathLength = 0x04, pathNodes = nodes)
        assertEquals("A3,7F,42,B2", MessagePathFormatter.format(message, "Direct", "Flood"))
    }

    @Test
    fun `five hop chain collapses to two hops at each end`() {
        val nodes = byteArrayOf(0xA3.toByte(), 0x7F, 0x42, 0xB2.toByte(), 0xC1.toByte())
        val message = message(pathLength = 0x05, pathNodes = nodes)
        assertEquals("A3,7F…B2,C1", MessagePathFormatter.format(message, "Direct", "Flood"))
    }

    @Test
    fun `six hop chain collapses to the first two and last two`() {
        val nodes = byteArrayOf(0xA3.toByte(), 0x7F, 0x42, 0xB2.toByte(), 0xC1.toByte(), 0xD0.toByte())
        val message = message(pathLength = 0x06, pathNodes = nodes)
        assertEquals("A3,7F…C1,D0", MessagePathFormatter.format(message, "Direct", "Flood"))
    }
}

class MessageStatusGuardsTest {
    private val dmPending = MessageStatus.DmOutgoing(DmDeliveryStatus.PENDING)
    private val dmSent = MessageStatus.DmOutgoing(DmDeliveryStatus.SENT)
    private val dmDelivered = MessageStatus.DmOutgoing(DmDeliveryStatus.DELIVERED)
    private val dmFailed = MessageStatus.DmOutgoing(DmDeliveryStatus.FAILED)
    private val chPending = MessageStatus.ChannelOutgoing(BroadcastDeliveryStatus.PENDING)
    private val chSent = MessageStatus.ChannelOutgoing(BroadcastDeliveryStatus.SENT)
    private val chFailed = MessageStatus.ChannelOutgoing(BroadcastDeliveryStatus.FAILED)

    private fun ack(current: MessageStatus, incoming: MessageStatus) =
        MessageStatusGuards.allowsAckWrite(current, incoming)

    private fun inPlace(current: MessageStatus, incoming: MessageStatus, userInitiated: Boolean) =
        MessageStatusGuards.allowsInPlaceUpdate(current, incoming, userInitiated)

    @Test
    fun `allowsUnlessDelivered blocks only a delivered DM row`() {
        assertFalse(MessageStatusGuards.allowsUnlessDelivered(dmDelivered))
        for (status in listOf(MessageStatus.Received, dmPending, dmSent, dmFailed, chPending, chSent, chFailed)) {
            assertTrue(MessageStatusGuards.allowsUnlessDelivered(status), "should allow over $status")
        }
    }

    @Test
    fun `allowsRetryStatus blocks received and terminal rows`() {
        assertFalse(MessageStatusGuards.allowsRetryStatus(MessageStatus.Received))
        assertFalse(MessageStatusGuards.allowsRetryStatus(dmDelivered))
        assertFalse(MessageStatusGuards.allowsRetryStatus(dmFailed))
        assertFalse(MessageStatusGuards.allowsRetryStatus(chFailed))
        assertTrue(MessageStatusGuards.allowsRetryStatus(dmPending))
        assertTrue(MessageStatusGuards.allowsRetryStatus(dmSent))
        assertTrue(MessageStatusGuards.allowsRetryStatus(chPending))
        assertTrue(MessageStatusGuards.allowsRetryStatus(chSent))
    }

    @Test
    fun `allowsAckWrite permits the sent to delivered upgrade but no terminal change`() {
        assertTrue(ack(dmSent, dmDelivered))
        assertFalse(ack(dmDelivered, dmSent))
        assertTrue(ack(dmDelivered, dmDelivered))
        assertFalse(ack(dmFailed, dmDelivered))
        assertTrue(ack(dmFailed, dmFailed))
    }

    @Test
    fun `allowsInPlaceUpdate blocks a delivered downgrade unless userInitiated`() {
        assertFalse(inPlace(dmDelivered, dmPending, userInitiated = false))
        assertFalse(inPlace(dmDelivered, dmSent, userInitiated = false))
        assertTrue(inPlace(dmDelivered, dmPending, userInitiated = true))
        assertTrue(inPlace(dmDelivered, dmDelivered, userInitiated = false))
    }

    @Test
    fun `allowsInPlaceUpdate blocks failed to pending and received changes unless userInitiated`() {
        assertFalse(inPlace(dmFailed, dmPending, userInitiated = false))
        assertTrue(inPlace(dmFailed, dmPending, userInitiated = true))
        assertTrue(inPlace(dmFailed, dmSent, userInitiated = false))
        assertFalse(inPlace(chFailed, chPending, userInitiated = false))
        assertFalse(inPlace(MessageStatus.Received, dmPending, userInitiated = false))
    }

    @Test
    fun `allowsInPlaceUpdate permits ordinary forward transitions`() {
        assertTrue(inPlace(dmSent, dmDelivered, userInitiated = false))
        assertTrue(inPlace(dmPending, dmSent, userInitiated = false))
        assertTrue(inPlace(chPending, chSent, userInitiated = false))
    }

    @Test
    fun `clearsFailureSeen only on a new failed write`() {
        assertTrue(MessageStatusGuards.clearsFailureSeen(dmSent, dmFailed))
        assertTrue(MessageStatusGuards.clearsFailureSeen(chSent, chFailed))
        assertFalse(MessageStatusGuards.clearsFailureSeen(dmFailed, dmFailed))
        assertFalse(MessageStatusGuards.clearsFailureSeen(dmSent, dmSent))
        assertFalse(MessageStatusGuards.failureSeenAfterWrite(dmSent, dmFailed, previouslySeen = true))
        assertTrue(MessageStatusGuards.failureSeenAfterWrite(dmFailed, dmFailed, previouslySeen = true))
    }
}

class NewChatContactFilterTest {
    private fun repeater(name: String) = ChatFixtures.contact(name = name).copy(typeRawValue = ContactType.REPEATER.raw)

    private fun room(name: String) = ChatFixtures.contact(name = name).copy(typeRawValue = ContactType.ROOM.raw)

    @Test
    fun blankSearchReturnsEveryEligibleChatContact() {
        val alice = ChatFixtures.contact(name = "Alice")
        val bob = ChatFixtures.contact(name = "Bob")
        val result = NewChatContactFilter.eligibleContacts(listOf(alice, bob), searchText = "")
        assertEquals(listOf(alice.id, bob.id), result.map { it.id })
    }

    @Test
    fun blockedContactsAreExcluded() {
        val visible = ChatFixtures.contact(name = "Alice")
        val blocked = ChatFixtures.contact(name = "Blocked", isBlocked = true)
        val result = NewChatContactFilter.eligibleContacts(listOf(visible, blocked), searchText = "")
        assertEquals(listOf(visible.id), result.map { it.id })
    }

    @Test
    fun repeaterAndRoomContactsAreExcluded() {
        val chat = ChatFixtures.contact(name = "Chat")
        val result = NewChatContactFilter.eligibleContacts(
            listOf(chat, repeater("Repeater"), room("Room")),
            searchText = "",
        )
        assertEquals(listOf(chat.id), result.map { it.id })
    }

    @Test
    fun searchMatchesDisplayNameCaseInsensitively() {
        val alice = ChatFixtures.contact(name = "Alice")
        val bob = ChatFixtures.contact(name = "Bob")
        val result = NewChatContactFilter.eligibleContacts(listOf(alice, bob), searchText = "ali")
        assertEquals(listOf(alice.id), result.map { it.id })
    }

    @Test
    fun searchMatchesDisplayNameIgnoringDiacritics() {
        val jose = ChatFixtures.contact(name = "José")
        val bob = ChatFixtures.contact(name = "Bob")
        val result = NewChatContactFilter.eligibleContacts(listOf(jose, bob), searchText = "jose")
        assertEquals(listOf(jose.id), result.map { it.id })
    }

    @Test
    fun searchMatchesNicknameWhenSet() {
        val contact = ChatFixtures.contact(name = "rawname", nickname = "Zed")
        val result = NewChatContactFilter.eligibleContacts(listOf(contact), searchText = "zed")
        assertEquals(listOf(contact.id), result.map { it.id })
    }

    @Test
    fun searchWithNoMatchReturnsEmpty() {
        val alice = ChatFixtures.contact(name = "Alice")
        assertTrue(NewChatContactFilter.eligibleContacts(listOf(alice), searchText = "zzz").isEmpty())
    }

    @Test
    fun searchStillExcludesIneligibleContacts() {
        val result = NewChatContactFilter.eligibleContacts(listOf(repeater("Match")), searchText = "match")
        assertTrue(result.isEmpty())
    }
}
