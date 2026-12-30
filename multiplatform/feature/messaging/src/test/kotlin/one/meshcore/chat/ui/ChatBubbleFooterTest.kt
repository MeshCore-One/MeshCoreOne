package one.meshcore.chat.ui

import one.meshcore.chat.MessageFooter
import one.meshcore.model.MessageStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChatBubbleFooterTest {
    private fun footer(
        heardRepeats: Int = 0,
        sendCount: Int = 1,
        status: MessageStatus = MessageStatus.DM_SENT,
        isChannelMessage: Boolean = false,
        showStatusRow: Boolean = true,
        sendTime: Double? = SEND_TIME,
    ) = MessageFooter(
        showStatusRow = showStatusRow,
        status = status,
        isChannelMessage = isChannelMessage,
        heardRepeats = heardRepeats,
        retryAttempt = 0,
        maxRetryAttempts = 0,
        sendCount = sendCount,
        sendTimeToShowEpochSeconds = sendTime,
        sendTimeWasCorrected = false,
        showHop = false,
        hopCount = 0,
        formattedPath = null,
        regionToShow = null,
    )

    @Test
    fun outgoingFooterOrdersBadgesThenTimeThenStatusAndGatesOptionalSlots() {
        assertEquals(
            listOf(
                OutgoingFooterSegment.SEND_COUNT,
                OutgoingFooterSegment.HEARD,
                OutgoingFooterSegment.TIME,
                OutgoingFooterSegment.STATUS,
            ),
            outgoingFooterSegments(footer(heardRepeats = 3, sendCount = 2)),
        )
        assertEquals(
            listOf(OutgoingFooterSegment.TIME, OutgoingFooterSegment.STATUS),
            outgoingFooterSegments(footer(heardRepeats = 0, sendCount = 1)),
        )
        assertEquals(listOf(OutgoingFooterSegment.STATUS), outgoingFooterSegments(footer(sendTime = null)))
    }

    @Test
    fun showsNoReceiptOnlyForFailedOutgoingDirectMessagesWithRepeats() {
        assertTrue(footer(status = MessageStatus.DM_FAILED, heardRepeats = 1).showsNoReceipt)
        assertTrue(footer(status = MessageStatus.DM_FAILED, heardRepeats = 3).showsNoReceipt)
        assertFalse(footer(status = MessageStatus.DM_FAILED, heardRepeats = 0).showsNoReceipt)
        assertFalse(
            footer(
                status = MessageStatus.CHANNEL_FAILED,
                isChannelMessage = true,
                heardRepeats = 2,
            ).showsNoReceipt,
        )
        assertFalse(footer(status = MessageStatus.DM_FAILED, showStatusRow = false, heardRepeats = 2).showsNoReceipt)
        assertFalse(footer(status = MessageStatus.DM_SENT, heardRepeats = 2).showsNoReceipt)
        assertFalse(footer(status = MessageStatus.DM_DELIVERED, heardRepeats = 2).showsNoReceipt)
        assertFalse(footer(status = MessageStatus.DM_PENDING, heardRepeats = 2).showsNoReceipt)

        assertEquals(
            listOf(
                OutgoingFooterSegment.SEND_COUNT,
                OutgoingFooterSegment.NO_RECEIPT,
                OutgoingFooterSegment.HEARD,
                OutgoingFooterSegment.TIME,
                OutgoingFooterSegment.STATUS,
            ),
            outgoingFooterSegments(footer(status = MessageStatus.DM_FAILED, heardRepeats = 3, sendCount = 2)),
        )
        assertEquals(
            listOf(OutgoingFooterSegment.TIME, OutgoingFooterSegment.STATUS),
            outgoingFooterSegments(footer(status = MessageStatus.DM_FAILED, heardRepeats = 0)),
        )
        assertEquals(
            listOf(
                OutgoingFooterSegment.HEARD,
                OutgoingFooterSegment.TIME,
                OutgoingFooterSegment.STATUS,
            ),
            outgoingFooterSegments(
                footer(status = MessageStatus.CHANNEL_FAILED, isChannelMessage = true, heardRepeats = 2),
            ),
        )
    }

    @Test
    fun incomingFooterOrdersTimeThenChipsAndGatesEmptySlots() {
        val full = incomingFooter(
            showHop = true,
            hopCount = 0,
            formattedPath = "A > B",
            regionToShow = "on",
        )
        assertEquals(
            listOf(
                IncomingFooterSegment.TIME,
                IncomingFooterSegment.HOP,
                IncomingFooterSegment.PATH,
                IncomingFooterSegment.REGION,
            ),
            incomingFooterSegments(full),
        )
        assertEquals(
            emptyList(),
            incomingFooterSegments(
                incomingFooter(showHop = false, formattedPath = null, regionToShow = null, sendTime = null),
            ),
        )
        val sparse = incomingFooter(
            showHop = false,
            hopCount = 2,
            formattedPath = "",
            regionToShow = null,
            heardRepeats = 4,
        )
        assertEquals(listOf(IncomingFooterSegment.TIME), incomingFooterSegments(sparse))
        assertTrue(IncomingFooterSegment.HOP in incomingFooterSegments(incomingFooter(showHop = true, hopCount = 0)))
        assertFalse(IncomingFooterSegment.HOP in incomingFooterSegments(incomingFooter(showHop = false, hopCount = 3)))
    }

    private fun incomingFooter(
        showHop: Boolean = false,
        hopCount: Int = 0,
        formattedPath: String? = null,
        regionToShow: String? = null,
        heardRepeats: Int = 0,
        sendTime: Double? = SEND_TIME,
    ) = MessageFooter(
        showStatusRow = false,
        status = MessageStatus.Received,
        isChannelMessage = true,
        heardRepeats = heardRepeats,
        retryAttempt = 0,
        maxRetryAttempts = 0,
        sendCount = 1,
        sendTimeToShowEpochSeconds = sendTime,
        sendTimeWasCorrected = false,
        showHop = showHop,
        hopCount = hopCount,
        formattedPath = formattedPath,
        regionToShow = regionToShow,
    )

    private companion object {
        const val SEND_TIME = 1_700_000_000.0
    }
}
