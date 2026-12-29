package one.meshcore.chat

import one.meshcore.backup.MessagePayloadKind
import one.meshcore.chat.ChatConstants
import one.meshcore.model.MessageDirection
import one.meshcore.model.RouteType
import one.meshcore.testing.chat.ChatFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ChatMessageActionDetailsTest {
    @Test
    fun outgoingShowsSentAndOptionalRoundTripAndHeardRepeats() {
        val bare = ChatFixtures.message(direction = MessageDirection.OUTGOING)
        val bareLines = ChatMessageActionDetails.lines(bare)
        assertEquals(1, bareLines.size)
        assertIs<ChatMessageActionDetails.Line.Sent>(bareLines[0])

        val withExtras = ChatFixtures.message(direction = MessageDirection.OUTGOING).copy(
            roundTripTime = 500,
            heardRepeats = 2,
        )
        val lines = ChatMessageActionDetails.lines(withExtras)
        assertEquals(3, lines.size)
        assertIs<ChatMessageActionDetails.Line.Sent>(lines[0])
        val rtt = assertIs<ChatMessageActionDetails.Line.RoundTrip>(lines[1])
        assertEquals(500L, rtt.milliseconds)
        val heard = assertIs<ChatMessageActionDetails.Line.HeardRepeats>(lines[2])
        assertEquals(2, heard.count)
    }

    @Test
    fun incomingAlwaysShowsHopsSentAndReceived() {
        val message = ChatFixtures.message(direction = MessageDirection.INCOMING)
        val lines = ChatMessageActionDetails.lines(message)
        assertIs<ChatMessageActionDetails.Line.Hops>(lines.first())
        assertTrue(lines.any { it is ChatMessageActionDetails.Line.Sent })
        assertTrue(lines.any { it is ChatMessageActionDetails.Line.Received })
    }

    @Test
    fun incomingDirectRoutedHopsLineFlagsDirect() {
        val message = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            routeType = RouteType.DIRECT,
        )
        val hops = assertIs<ChatMessageActionDetails.Line.Hops>(ChatMessageActionDetails.lines(message).first())
        assertTrue(hops.isDirect)
    }

    @Test
    fun incomingTcFloodShowsFloodRegionLine() {
        val message = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            routeType = RouteType.TC_FLOOD,
            regionScope = "US915",
        )
        val lines = ChatMessageActionDetails.lines(message)
        val region = lines.filterIsInstance<ChatMessageActionDetails.Line.FloodRegion>().single()
        assertEquals(RegionMatchResult.Unique("US915"), region.match)
    }

    @Test
    fun incomingTcFloodPrefersAmbiguousMatchesOverStickyScope() {
        val message = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            routeType = RouteType.TC_FLOOD,
            regionScope = "Germany",
            regionScopeMatches = listOf("de-hh", "de-by"),
        )
        val region = ChatMessageActionDetails.lines(message)
            .filterIsInstance<ChatMessageActionDetails.Line.FloodRegion>()
            .single()
        assertEquals(RegionMatchResult.Ambiguous(listOf("de-by", "de-hh")), region.match)
    }

    @Test
    fun incomingFloodShowsUnscopedAndOmitsDirectOrUncorrelatedWithoutRegion() {
        val unscoped = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            routeType = RouteType.FLOOD,
            regionScope = "US915",
        )
        val unscopedLines = ChatMessageActionDetails.lines(unscoped)
        assertEquals(1, unscopedLines.count { it is ChatMessageActionDetails.Line.UnscopedFlood })
        assertTrue(unscopedLines.none { it is ChatMessageActionDetails.Line.FloodRegion })

        val tcUnknown = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            routeType = RouteType.TC_FLOOD,
            regionScope = null,
        )
        val tcUnknownRegion = ChatMessageActionDetails.lines(tcUnknown)
            .filterIsInstance<ChatMessageActionDetails.Line.FloodRegion>()
            .single()
        assertEquals(RegionMatchResult.None, tcUnknownRegion.match)

        val direct = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            routeType = RouteType.DIRECT,
            regionScope = "US915",
        )
        val tcDirect = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            routeType = RouteType.TC_DIRECT,
            pathLength = ChatConstants.FLOOD_PATH_SENTINEL,
            regionScope = "US915",
        )
        val uncorrelatedNoRegion = ChatFixtures.message(
            direction = MessageDirection.INCOMING,
            channelID = ChatFixtures.CHANNEL,
        ).copy(routeType = null, regionScope = null)
        val uncorrelatedDirect = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(
            channelID = null,
            pathLength = ChatConstants.FLOOD_PATH_SENTINEL,
            routeType = null,
            regionScope = "US915",
        )
        for (omitted in listOf(direct, tcDirect, uncorrelatedNoRegion, uncorrelatedDirect)) {
            val omittedLines = ChatMessageActionDetails.lines(omitted)
            assertTrue(omittedLines.none { it is ChatMessageActionDetails.Line.FloodRegion })
            assertTrue(omittedLines.none { it is ChatMessageActionDetails.Line.UnscopedFlood })
        }

        val storedFlood = ChatFixtures.message(
            direction = MessageDirection.INCOMING,
            channelID = ChatFixtures.CHANNEL,
        ).copy(routeType = null, regionScope = "Cascade")
        val storedRegion = ChatMessageActionDetails.lines(storedFlood)
            .filterIsInstance<ChatMessageActionDetails.Line.FloodRegion>()
            .single()
        assertEquals(RegionMatchResult.Unique("Cascade"), storedRegion.match)

        val storedAmbiguous = ChatFixtures.message(
            direction = MessageDirection.INCOMING,
            channelID = ChatFixtures.CHANNEL,
        ).copy(routeType = null, regionScopeMatches = listOf("North", "South"))
        val ambiguousRegion = ChatMessageActionDetails.lines(storedAmbiguous)
            .filterIsInstance<ChatMessageActionDetails.Line.FloodRegion>()
            .single()
        assertEquals(RegionMatchResult.Ambiguous(listOf("North", "South")), ambiguousRegion.match)
    }

    @Test
    fun incomingCorrectedTimestampAddsOriginalSendTimeLine() {
        val message = ChatFixtures.message(
            direction = MessageDirection.INCOMING,
            timestampCorrected = true,
            senderTimestamp = 1_650_000_000,
        ).copy(timestamp = 1_700_000_000)
        val lines = ChatMessageActionDetails.lines(message)
        val sent = lines.filterIsInstance<ChatMessageActionDetails.Line.Sent>().single()
        assertTrue(sent.adjusted)
        val original = lines.filterIsInstance<ChatMessageActionDetails.Line.OriginalSendTime>().single()
        assertEquals(1_650_000_000.0, original.epochSeconds)
    }

    @Test
    fun incomingUncorrectedTimestampOmitsOriginalSendTimeLine() {
        val message = ChatFixtures.message(direction = MessageDirection.INCOMING, timestampCorrected = false)
        val lines = ChatMessageActionDetails.lines(message)
        assertFalse(lines.any { it is ChatMessageActionDetails.Line.OriginalSendTime })
    }

    @Test
    fun incomingSnrPresentAddsSnrLine() {
        val message = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(snr = 4.5)
        val lines = ChatMessageActionDetails.lines(message)
        val snr = lines.filterIsInstance<ChatMessageActionDetails.Line.Snr>().single()
        assertEquals(4.5, snr.decibels)
    }

    @Test
    fun incomingRssiPresentAddsRssiLineAndOmitsWhenAbsent() {
        val withRssi = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(rssi = -82)
        val rssi = ChatMessageActionDetails.lines(withRssi)
            .filterIsInstance<ChatMessageActionDetails.Line.Rssi>()
            .single()
        assertEquals(-82, rssi.dbm)

        val withoutRssi = ChatFixtures.message(direction = MessageDirection.INCOMING).copy(rssi = null)
        assertTrue(ChatMessageActionDetails.lines(withoutRssi).none { it is ChatMessageActionDetails.Line.Rssi })
    }

    @Test
    fun decodedMecpAddsTheStoredWireLine() {
        val wire = "MECP/1/R03 15"
        val message = ChatFixtures.message(text = wire, direction = MessageDirection.INCOMING)
        val line = ChatMessageActionDetails.lines(message)
            .filterIsInstance<ChatMessageActionDetails.Line.Mecp>()
            .single()
        assertEquals(wire, line.storedText)
    }

    @Test
    fun textThatDoesNotDecodeOmitsTheMecpLine() {
        val message = ChatFixtures.message(text = "MECP/5/M01", direction = MessageDirection.INCOMING)
        assertTrue(ChatMessageActionDetails.lines(message).none { it is ChatMessageActionDetails.Line.Mecp })
    }

    @Test
    fun incomingDatagramMcoImageOmitsSentAndOriginalSendTime() {
        val raster = (
            one.meshcore.mcoimg.MCOImageCodec.content("im3:g/5WjAL`NA")
                as one.meshcore.mcoimg.MCOImageContent.Raster
            ).image
        val sampleIm4 = one.meshcore.mcoimg.MCOImageCodec.encodeRaster(
            image = raster,
            transport = one.meshcore.mcoimg.MCOImageRasterTransport.CHANNEL_DATA,
            nonce = 0,
        ).text
        val message = ChatFixtures.message(
            text = sampleIm4,
            direction = MessageDirection.INCOMING,
            channelID = ChatFixtures.CHANNEL,
            senderNodeName = "Alice",
            senderTimestamp = 0L,
            timestampCorrected = true,
        ).copy(
            deduplicationKey = "channel-mcoimg:unique",
            payloadKind = MessagePayloadKind.MCO_IMAGE,
            hasWireSendTime = false,
        )
        val lines = ChatMessageActionDetails.lines(message)
        assertTrue(lines.none { it is ChatMessageActionDetails.Line.Sent })
        assertTrue(lines.none { it is ChatMessageActionDetails.Line.OriginalSendTime })
        assertTrue(lines.any { it is ChatMessageActionDetails.Line.Received })
    }
}
