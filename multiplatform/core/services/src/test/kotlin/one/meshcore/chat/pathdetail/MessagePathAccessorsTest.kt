package one.meshcore.chat.pathdetail

import one.meshcore.chat.hopCount
import one.meshcore.chat.isDirectRouted
import one.meshcore.chat.isFloodRouted
import one.meshcore.chat.pathNodesHex
import one.meshcore.chat.pathString
import one.meshcore.chat.pathStringForClipboard
import one.meshcore.model.RouteType
import one.meshcore.testing.chat.ChatFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChannelMessageFormatTest {
    @Test
    fun validFormatReturnsSenderAndMessage() {
        val result = ChannelMessageFormat.parse("NodeName: Hello world")
        assertEquals("NodeName", result?.senderName)
        assertEquals("Hello world", result?.messageText)
    }

    @Test
    fun noColonReturnsNull() {
        assertNull(ChannelMessageFormat.parse("No colon here"))
    }

    @Test
    fun colonAtStartReturnsNull() {
        assertNull(ChannelMessageFormat.parse(": Message without sender"))
    }

    @Test
    fun emptyMessageReturnsEmptyBody() {
        val result = ChannelMessageFormat.parse("Sender:")
        assertEquals("Sender", result?.senderName)
        assertEquals("", result?.messageText)
    }

    @Test
    fun onlyFirstColonSplits() {
        val result = ChannelMessageFormat.parse("Sender: Time is 10:30:00")
        assertEquals("Sender", result?.senderName)
        assertEquals("Time is 10:30:00", result?.messageText)
    }

    @Test
    fun bodyWhitespaceIsTrimmed() {
        val result = ChannelMessageFormat.parse("Node:   Padded message   ")
        assertEquals("Padded message", result?.messageText)
    }

    @Test
    fun senderSpacesPreserved() {
        val result = ChannelMessageFormat.parse("Node With Spaces: Message")
        assertEquals("Node With Spaces", result?.senderName)
    }

    @Test
    fun senderWhitespaceIsTrimmed() {
        val result = ChannelMessageFormat.parse("Alice : hello")
        assertEquals("Alice", result?.senderName)
        assertEquals("hello", result?.messageText)
    }
}

class MessagePathAccessorsTest {
    private val floodSentinel = 0xFF

    @Test
    fun channelMessageIsAlwaysFloodRouted() {
        val message = ChatFixtures.message(channelID = ChatFixtures.CHANNEL).copy(
            pathLength = 3,
            routeType = RouteType.DIRECT,
        )
        assertTrue(message.isFloodRouted)
    }

    @Test
    fun routeTypeDecidesFloodForDirectMessages() {
        val dm = ChatFixtures.message(channelID = null)
        assertTrue(dm.copy(routeType = RouteType.FLOOD).isFloodRouted)
        assertTrue(dm.copy(routeType = RouteType.TC_FLOOD).isFloodRouted)
        assertFalse(dm.copy(routeType = RouteType.DIRECT).isFloodRouted)
        assertFalse(dm.copy(routeType = RouteType.TC_DIRECT).isFloodRouted)
    }

    @Test
    fun pathLengthSentinelDecidesFloodWhenRouteTypeAbsent() {
        val dm = ChatFixtures.message(channelID = null).copy(routeType = null)
        assertTrue(dm.copy(pathLength = 3).isFloodRouted)
        assertFalse(dm.copy(pathLength = floodSentinel).isFloodRouted)
    }

    @Test
    fun hopCountDecodesFromPathLengthLowerBits() {
        val message = ChatFixtures.message().copy(pathLength = 0x43)
        assertEquals<Int?>(3, message.hopCount)
    }

    @Test
    fun directRoutedMessageStillCarriesHops() {
        val message = ChatFixtures.message(channelID = null)
            .copy(routeType = RouteType.DIRECT, pathLength = 0x02, pathNodes = byteArrayOf(0xA3.toByte(), 0x7F))
        assertTrue(message.isDirectRouted)
        assertEquals<Int?>(2, message.hopCount)
        assertEquals(listOf("A3", "7F"), message.pathNodesHex)
    }

    @Test
    fun reservedPathLengthHasNoHopCount() {
        val message = ChatFixtures.message().copy(pathLength = 0xFF)
        assertNull(message.hopCount)
        val encoded63 = PathEncoding.encodePathLen(hashSize = 1, hopCount = 63)
        assertEquals<Int?>(63, message.copy(pathLength = encoded63).hopCount)
    }

    @Test
    fun pathStringsRenderArrowAndCommaJoined() {
        val message = ChatFixtures.message()
            .copy(pathLength = 0x03, pathNodes = byteArrayOf(0xA3.toByte(), 0x7F, 0x42))
        assertEquals("A3 → 7F → 42", message.pathString)
        assertEquals("A3,7F,42", message.pathStringForClipboard)
    }

    @Test
    fun noPathNodesYieldEmptyPathStrings() {
        val message = ChatFixtures.message().copy(pathNodes = null)
        assertTrue(message.pathNodesHex.isEmpty())
        assertEquals("", message.pathString)
    }
}

class MessagePathDisplayTest {
    @Test
    fun noPathNodesYieldsUnavailable() {
        val message = ChatFixtures.message().copy(pathNodes = null)
        val display = MessagePathDisplay.build(
            message = message,
            resolution = MessagePathResolution(
                senderName = "Alice",
                senderNodeID = "A3",
                receiverName = "Me",
                resolveRepeaterName = { null },
            ),
        )
        assertFalse(display.available)
        assertTrue(display.rows.isEmpty())
        assertEquals(0, display.hopCount)
    }

    @Test
    fun buildsSenderIntermediateAndReceiverRows() {
        val message = ChatFixtures.message().copy(
            pathLength = 0x02,
            pathNodes = byteArrayOf(0xA3.toByte(), 0x7F),
            snr = 5.5,
        )
        val display = MessagePathDisplay.build(
            message = message,
            resolution = MessagePathResolution(
                senderName = "Alice",
                senderNodeID = "01",
                receiverName = "Me",
                resolveRepeaterName = { raw -> "repeater-${raw[0].toInt() and 0xFF}" },
            ),
        )

        assertTrue(display.available)
        assertEquals(4, display.rows.size)

        val sender = display.rows.first()
        assertEquals(PathHopType.Sender, sender.type)
        assertEquals("Alice", sender.nodeName)
        assertNull(sender.snr)

        assertEquals(PathHopType.Intermediate(1), display.rows[1].type)
        assertEquals("A3", display.rows[1].nodeID)
        assertEquals("repeater-163", display.rows[1].nodeName)
        assertNull(display.rows[1].snr)

        val receiver = display.rows.last()
        assertEquals(PathHopType.Receiver, receiver.type)
        assertEquals("Me", receiver.nodeName)
        assertEquals(5.5, receiver.snr)
        assertNull(receiver.nodeID)

        assertTrue(display.hasIntermediateHops)
        assertEquals(2, display.hopCount)
        assertEquals("A3 → 7F", display.pathString)
        assertEquals("A3,7F", display.pathStringForClipboard)
    }

    @Test
    fun zeroHopPathRendersSenderAndReceiverOnlyWithNoDirectRow() {
        val message = ChatFixtures.message().copy(pathLength = 0x00, pathNodes = byteArrayOf(), snr = null)
        val display = MessagePathDisplay.build(
            message = message,
            resolution = MessagePathResolution(
                senderName = "Alice",
                senderNodeID = "01",
                receiverName = "Me",
                resolveRepeaterName = { null },
            ),
        )

        assertTrue(display.available)
        assertEquals(listOf(PathHopType.Sender, PathHopType.Receiver), display.rows.map { it.type })
        assertFalse(display.hasIntermediateHops)
        assertEquals(0, display.hopCount)
    }

    @Test
    fun receiverRowCarriesRssiAndAReservedByteHidesTheMap() {
        val resolution = MessagePathResolution(
            senderName = "Alice",
            senderNodeID = "01",
            receiverName = "Me",
            resolveRepeaterName = { null },
        )
        val withRssi = ChatFixtures.message().copy(
            pathLength = 0x00,
            pathNodes = byteArrayOf(),
            snr = 6.2,
        )
        val shown = MessagePathDisplay.build(withRssi, resolution, receiverRssi = -70)
        assertEquals(-70, shown.rows.last().rssi)
        assertEquals(null, shown.rows.first().rssi)
        assertFalse(shown.suppressPathMap)

        val reserved = withRssi.copy(pathLength = 0xFF, pathNodes = byteArrayOf(0x11))
        val hidden = MessagePathDisplay.build(reserved, resolution, receiverRssi = -70)
        assertTrue(hidden.available)
        assertTrue(hidden.suppressPathMap)
        assertEquals(null, hidden.mapHopCount)
        assertEquals(-70, hidden.rows.last().rssi)

        val missing = withRssi.copy(pathLength = 0xFF, pathNodes = byteArrayOf())
        val unavailable = MessagePathDisplay.build(missing, resolution)
        assertFalse(unavailable.available)
    }

    @Test
    fun arrivalBuildPreservesRssiZeroHopAndReservedSuppression() {
        val resolution = MessagePathResolution(
            senderName = "Alice",
            senderNodeID = "01",
            receiverName = "Me",
            resolveRepeaterName = { "Hop" },
        )
        val zeroHop = MessagePathArrival(
            PathArrivalFacts(
                id = ChatFixtures.freshUuid(),
                pathNodes = ByteArray(0),
                pathLength = 0,
                snr = 5.5,
                rssi = -82,
                receivedAt = 100.0,
                isFirst = false,
            ),
        )
        val built = MessagePathDisplay.build(zeroHop, resolution)
        assertTrue(built.available)
        assertFalse(built.suppressPathMap)
        assertEquals(0, built.mapHopCount)
        assertEquals(-82, built.rows.last().rssi)
        assertEquals(5.5, built.rows.last().snr)

        val reservedWithNodes = MessagePathArrival(
            PathArrivalFacts(
                id = ChatFixtures.freshUuid(),
                pathNodes = byteArrayOf(0x11),
                pathLength = 0xFF,
                snr = 3.0,
                rssi = -90,
                receivedAt = 101.0,
                isFirst = false,
            ),
        )
        val suppressed = MessagePathDisplay.build(reservedWithNodes, resolution)
        assertTrue(suppressed.available)
        assertTrue(suppressed.suppressPathMap)
        assertNull(suppressed.mapHopCount)
    }
}
