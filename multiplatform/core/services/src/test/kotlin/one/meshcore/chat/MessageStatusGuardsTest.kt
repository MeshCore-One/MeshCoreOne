package one.meshcore.chat

import one.meshcore.model.ContactType
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.MessageStatus.DELIVERED
import one.meshcore.model.MessageStatus.FAILED
import one.meshcore.model.MessageStatus.PENDING
import one.meshcore.model.MessageStatus.RETRYING
import one.meshcore.model.MessageStatus.SENDING
import one.meshcore.model.MessageStatus.SENT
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
    private fun ack(current: MessageStatus, incoming: MessageStatus) =
        MessageStatusGuards.allowsAckWrite(current, incoming)

    private fun inPlace(current: MessageStatus, incoming: MessageStatus, userInitiated: Boolean) =
        MessageStatusGuards.allowsInPlaceUpdate(current, incoming, userInitiated)

    @Test
    fun `allowsUnlessDelivered blocks only a delivered row`() {
        assertFalse(MessageStatusGuards.allowsUnlessDelivered(DELIVERED))
        for (status in MessageStatus.entries.filter { it != DELIVERED }) {
            assertTrue(MessageStatusGuards.allowsUnlessDelivered(status), "should allow over $status")
        }
    }

    @Test
    fun `allowsClearRetryingToSent blocks terminal rows only`() {
        assertFalse(MessageStatusGuards.allowsClearRetryingToSent(DELIVERED))
        assertFalse(MessageStatusGuards.allowsClearRetryingToSent(FAILED))
        for (status in listOf(PENDING, SENDING, SENT, RETRYING)) {
            assertTrue(MessageStatusGuards.allowsClearRetryingToSent(status), "should allow from $status")
        }
    }

    @Test
    fun `allowsRetryStatus blocks terminal rows only`() {
        assertFalse(MessageStatusGuards.allowsRetryStatus(DELIVERED))
        assertFalse(MessageStatusGuards.allowsRetryStatus(FAILED))
        assertTrue(MessageStatusGuards.allowsRetryStatus(PENDING))
        assertTrue(MessageStatusGuards.allowsRetryStatus(SENT))
    }

    @Test
    fun `allowsAckWrite permits the sent to delivered upgrade but no terminal change`() {
        assertTrue(ack(SENT, DELIVERED))
        assertFalse(ack(DELIVERED, SENT))
        assertTrue(ack(DELIVERED, DELIVERED))
        assertFalse(ack(FAILED, DELIVERED))
        assertTrue(ack(FAILED, FAILED))
    }

    @Test
    fun `allowsInPlaceUpdate blocks a delivered downgrade unless userInitiated`() {
        assertFalse(inPlace(DELIVERED, PENDING, userInitiated = false))
        assertFalse(inPlace(DELIVERED, SENT, userInitiated = false))
        assertTrue(inPlace(DELIVERED, PENDING, userInitiated = true))
        assertTrue(inPlace(DELIVERED, DELIVERED, userInitiated = false))
    }

    @Test
    fun `allowsInPlaceUpdate blocks failed to pending unless userInitiated`() {
        assertFalse(inPlace(FAILED, PENDING, userInitiated = false))
        assertTrue(inPlace(FAILED, PENDING, userInitiated = true))
        assertTrue(inPlace(FAILED, SENT, userInitiated = false))
    }

    @Test
    fun `allowsInPlaceUpdate permits ordinary forward transitions`() {
        assertTrue(inPlace(SENT, DELIVERED, userInitiated = false))
        assertTrue(inPlace(PENDING, SENT, userInitiated = false))
    }

    @Test
    fun `clearsFailureSeen only on a new failed write`() {
        assertTrue(MessageStatusGuards.clearsFailureSeen(SENT, FAILED))
        assertFalse(MessageStatusGuards.clearsFailureSeen(FAILED, FAILED))
        assertFalse(MessageStatusGuards.clearsFailureSeen(SENT, SENT))
        assertFalse(MessageStatusGuards.failureSeenAfterWrite(SENT, FAILED, previouslySeen = true))
        assertTrue(MessageStatusGuards.failureSeenAfterWrite(FAILED, FAILED, previouslySeen = true))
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
