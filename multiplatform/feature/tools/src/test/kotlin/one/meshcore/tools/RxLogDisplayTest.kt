package one.meshcore.tools

import one.meshcore.chat.pathdetail.PathEncoding
import one.meshcore.map.SnrQuality
import one.meshcore.model.RouteType
import one.meshcore.model.Uuid
import one.meshcore.tools.ui.rxLogIsLive
import one.meshcore.tools.ui.rxLogLiveStatusAnnouncement
import one.meshcore.tools.ui.rxLogPayloadTypePreview
import one.meshcore.tools.ui.rxLogRssiVisibleText
import one.meshcore.ui.filledBarCount
import one.meshcore.uitesting.timestampTestFormatter
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LongParameterList")
class RxLogDisplayTest {
    private val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000001")

    @Test
    fun groupCountsAndDedupeKeepNewestFirst() {
        val a1 = entry(hash = "AAAA", idSuffix = "1")
        val a2 = entry(hash = "AAAA", idSuffix = "2")
        val b1 = entry(hash = "BBBB", idSuffix = "3")
        val all = listOf(a1, a2, b1)
        assertEquals(mapOf("AAAA" to 2, "BBBB" to 1), rxLogGroupCounts(all))
        val deduped = displayRxLogEntries(all, groupDuplicates = true)
        assertEquals(listOf(a1, b1), deduped)
        assertEquals(all, displayRxLogEntries(all, groupDuplicates = false))
    }

    @Test
    fun pathHashSizeAndHopCountFromEncodedPathLength() {
        val encoded = PathEncoding.encodePathLen(hashSize = 2, hopCount = 3)
        val row = entry(hash = "X", pathLength = encoded)
        assertEquals(2, row.pathHashSize)
        assertEquals(3, row.hopCount)
    }

    @Test
    fun rawPayloadHexIsUppercaseAndByteSeparated() {
        val row = entry(hash = "H", raw = byteArrayOf(0x0A, 0xFF.toByte(), 0x10))
        assertEquals("0A FF 10", row.rawPayloadHex())
    }

    @Test
    fun payloadTypeRendersItsWireName() {
        assertEquals("GROUP_TEXT", entry(hash = "T", payloadType = RxLogPayloadType.GROUP_TEXT).payloadTypeName)
        assertEquals("TEXT_MSG", entry(hash = "T", payloadType = RxLogPayloadType.TEXT_MESSAGE).payloadTypeName)
        assertEquals("TRACE", entry(hash = "T", payloadType = RxLogPayloadType.TRACE).payloadTypeName)
        assertEquals("UNKNOWN", entry(hash = "T", payloadType = RESERVED_PAYLOAD_TYPE).payloadTypeName)
    }

    @Test
    fun dmPrefixesAndYouLabel() {
        val payload = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0x00, 0x00)
        val row = entry(
            hash = "DM",
            routeType = 2,
            payloadType = RxLogPayloadType.TEXT_MESSAGE,
            packetPayload = payload,
        )
        assertTrue(row.isDirectTextMessage)
        assertEquals(byteArrayOf(0xBB.toByte()).toList(), row.senderPrefix!!.toList())
        assertEquals(byteArrayOf(0xAA.toByte()).toList(), row.recipientPrefix!!.toList())

        val local = byteArrayOf(0xBB.toByte(), 0x11, 0x22)
        assertEquals(
            "You",
            resolveHashLabel(row.senderPrefix!!, local, emptyMap(), youLabel = "You"),
        )
        assertEquals(
            "AA",
            resolveHashLabel(row.recipientPrefix!!, local, emptyMap(), youLabel = "You"),
        )
        assertEquals(
            "Alice",
            resolveHashLabel(
                row.recipientPrefix!!,
                localPublicKeyPrefix = null,
                nodeNames = mapOf("AA" to "Alice"),
                youLabel = "You",
            ),
        )
    }

    @Test
    fun floodIsNotDirectText() {
        val row = entry(
            hash = "F",
            routeType = 1,
            payloadType = RxLogPayloadType.TEXT_MESSAGE,
            packetPayload = byteArrayOf(1, 2),
        )
        assertFalse(row.isDirectTextMessage)
        assertContentEquals(byteArrayOf(2), row.senderPrefix)
        assertContentEquals(byteArrayOf(1), row.recipientPrefix)
    }

    @Test
    fun signalBarsMatchQualityBuckets() {
        assertEquals(4, SnrQuality.EXCELLENT.filledBarCount)
        assertEquals(0, SnrQuality.UNKNOWN.filledBarCount)
    }

    @Test
    fun pathHopLabelsReplaceLocalPrefixWithYou() {
        val pathNodes = byteArrayOf(0x11, 0x22)
        val row = entry(
            hash = "P",
            pathLength = PathEncoding.encodePathLen(1, 2),
            pathNodes = pathNodes,
        )
        val labels = row.pathHopLabels(
            localPublicKeyPrefix = byteArrayOf(0x11, 0x99.toByte()),
            youLabel = "You",
        )
        assertEquals(listOf("You", "22"), labels)
    }

    @Test
    fun tracePayloadWithPathSizeZeroExtractsThreeOneByteHashes() {
        val headerLength = 9
        val flagsIndex = 8
        val pathSizeZero = 0
        val payload = ByteArray(headerLength)
        payload[flagsIndex] = pathSizeZero.toByte()
        val hashes = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())
        val row = entry(
            hash = "TRACE",
            payloadType = RxLogPayloadType.TRACE,
            packetPayload = payload + hashes,
        )
        val extracted = requireNotNull(row.traceTargetHashes())
        assertEquals(3, extracted.size)
        assertContentEquals(byteArrayOf(0xAA.toByte()), extracted[0])
        assertContentEquals(byteArrayOf(0xBB.toByte()), extracted[1])
        assertContentEquals(byteArrayOf(0xCC.toByte()), extracted[2])
    }

    @Test
    fun tracePayloadWithPathSizeOneExtractsTwoTwoByteHashes() {
        val headerLength = 9
        val flagsIndex = 8
        val pathSizeOne = 1
        val payload = ByteArray(headerLength)
        payload[flagsIndex] = pathSizeOne.toByte()
        val hashes = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte())
        val row = entry(
            hash = "TRACE2",
            payloadType = RxLogPayloadType.TRACE,
            packetPayload = payload + hashes,
        )
        val extracted = requireNotNull(row.traceTargetHashes())
        assertEquals(2, extracted.size)
        assertContentEquals(byteArrayOf(0xAA.toByte(), 0xBB.toByte()), extracted[0])
        assertContentEquals(byteArrayOf(0xCC.toByte(), 0xDD.toByte()), extracted[1])
    }

    @Test
    fun nonTracePayloadReturnsNoTraceHashes() {
        val headerLength = 12
        val flagsIndex = 8
        val payload = ByteArray(headerLength)
        payload[flagsIndex] = 0
        val row = entry(
            hash = "TEXT",
            payloadType = RxLogPayloadType.TEXT_MESSAGE,
            packetPayload = payload,
        )
        assertNull(row.traceTargetHashes())
    }

    @Test
    fun shortTracePayloadReturnsNoTraceHashes() {
        val shortLength = 8
        val row = entry(
            hash = "SHORT",
            payloadType = RxLogPayloadType.TRACE,
            packetPayload = ByteArray(shortLength),
        )
        assertNull(row.traceTargetHashes())
    }

    @Test
    fun unevenTraceHashBytesReturnNoTraceHashes() {
        val headerLength = 9
        val flagsIndex = 8
        val pathSizeOne = 1
        val payload = ByteArray(headerLength)
        payload[flagsIndex] = pathSizeOne.toByte()
        val leftover = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())
        val row = entry(
            hash = "UNEVEN",
            payloadType = RxLogPayloadType.TRACE,
            packetPayload = payload + leftover,
        )
        assertNull(row.traceTargetHashes())
    }

    @Test
    fun directTextWithPathLengthOneReturnsSenderAndRecipient() {
        val pathLengthOneHop = 0x01
        val payload = byteArrayOf(0xDD.toByte(), 0xAA.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val row = entry(
            hash = "DM1",
            routeType = RouteType.DIRECT.raw,
            payloadType = RxLogPayloadType.TEXT_MESSAGE,
            pathLength = pathLengthOneHop,
            packetPayload = payload,
        )
        assertContentEquals(byteArrayOf(0xAA.toByte()), row.senderPrefix)
        assertContentEquals(byteArrayOf(0xDD.toByte()), row.recipientPrefix)
    }

    @Test
    fun pathHashSizeTwoKeepsOneByteSenderAndRecipient() {
        val pathLengthHashSizeTwo = 0x41
        val payload = byteArrayOf(0xDD.toByte(), 0xAA.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val row = entry(
            hash = "DM2",
            routeType = RouteType.DIRECT.raw,
            payloadType = RxLogPayloadType.TEXT_MESSAGE,
            pathLength = pathLengthHashSizeTwo,
            packetPayload = payload,
        )
        assertEquals(2, row.pathHashSize)
        assertContentEquals(byteArrayOf(0xAA.toByte()), row.senderPrefix)
        assertContentEquals(byteArrayOf(0xDD.toByte()), row.recipientPrefix)
    }

    @Test
    fun pathHashSizeThreeKeepsOneByteSenderAndRecipient() {
        val pathLengthHashSizeThree = 0x81
        val payload = byteArrayOf(0xDD.toByte(), 0xAA.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val row = entry(
            hash = "DM3",
            routeType = RouteType.DIRECT.raw,
            payloadType = RxLogPayloadType.TEXT_MESSAGE,
            pathLength = pathLengthHashSizeThree,
            packetPayload = payload,
        )
        assertEquals(3, row.pathHashSize)
        assertContentEquals(byteArrayOf(0xAA.toByte()), row.senderPrefix)
        assertContentEquals(byteArrayOf(0xDD.toByte()), row.recipientPrefix)
    }

    @Test
    fun floodTextWithPathLengthOneReturnsPrefixes() {
        val pathLengthOneHop = 0x01
        val payload = byteArrayOf(0xDD.toByte(), 0xAA.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val row = entry(
            hash = "FLOOD",
            routeType = RouteType.FLOOD.raw,
            payloadType = RxLogPayloadType.TEXT_MESSAGE,
            pathLength = pathLengthOneHop,
            packetPayload = payload,
        )
        assertFalse(row.isDirectTextMessage)
        assertContentEquals(byteArrayOf(0xAA.toByte()), row.senderPrefix)
        assertContentEquals(byteArrayOf(0xDD.toByte()), row.recipientPrefix)
    }

    @Test
    fun directTracePayloadReturnsNoSender() {
        val pathLengthOneHop = 0x01
        val payload = byteArrayOf(0xDD.toByte(), 0xAA.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val row = entry(
            hash = "TRACE",
            routeType = RouteType.DIRECT.raw,
            payloadType = RxLogPayloadType.TRACE,
            pathLength = pathLengthOneHop,
            packetPayload = payload,
        )
        assertNull(row.senderPrefix)
    }

    private fun entry(
        hash: String,
        idSuffix: String = "0",
        pathLength: Int = 0,
        routeType: Int = 1,
        payloadType: Int = 0,
        packetPayload: ByteArray = ByteArray(0),
        pathNodes: ByteArray = ByteArray(0),
        raw: ByteArray = ByteArray(0),
    ): RxLogEntry {
        val decoded = PathEncoding.decodePathLen(pathLength)
        val sender = if (payloadType == RxLogPayloadType.TEXT_MESSAGE && packetPayload.size >= 2) {
            byteArrayOf(packetPayload[1])
        } else {
            null
        }
        val recipient = if (payloadType == RxLogPayloadType.TEXT_MESSAGE && packetPayload.size >= 2) {
            byteArrayOf(packetPayload[0])
        } else {
            null
        }
        val advert = if (payloadType == RxLogPayloadType.ADVERT && packetPayload.size >= 32) {
            packetPayload.copyOf(32)
        } else {
            null
        }
        val traceTargets = if (payloadType == RxLogPayloadType.TRACE && packetPayload.size > 9) {
            val hashSize = 1 shl (packetPayload[8].toInt() and 0x03)
            val bytes = packetPayload.copyOfRange(9, packetPayload.size)
            if (bytes.isNotEmpty() && bytes.size % hashSize == 0) {
                (0 until bytes.size / hashSize).map { i -> bytes.copyOfRange(i * hashSize, (i + 1) * hashSize) }
            } else {
                null
            }
        } else {
            null
        }
        return RxLogEntry(
            id = Uuid.normalized("B0000000-0000-0000-0000-00000000000$idSuffix"),
            radioID = radio,
            receivedAtEpochMs = 0L,
            snr = null,
            rssi = null,
            routeType = routeType,
            payloadType = payloadType,
            pathLength = pathLength,
            packetHash = hash,
            packetPayloadSize = packetPayload.size,
            rawPayload = raw,
            packetPayload = packetPayload,
            pathNodes = pathNodes,
            summary = RxLogPacketSummary(
                pathHashSize = decoded?.hashSize ?: 1,
                hopCount = decoded?.hopCount ?: 0,
                senderPrefix = sender,
                recipientPrefix = recipient,
                advertPublicKey = advert,
                traceTargetHashes = traceTargets,
            ),
        )
    }

    @Test
    fun regionLabelUsesUniqueNameAmbiguousJoinAndUnresolved() {
        assertEquals("Germany", rxLogRegionLabel("Germany", listOf("Germany"), unresolved = "Unknown"))
        assertEquals("de-by, de-hh", rxLogRegionLabel(null, listOf("de-hh", "de-by"), unresolved = "Unknown"))
        assertEquals("Unknown", rxLogRegionLabel(null, emptyList(), unresolved = "Unknown"))
    }

    @Test
    fun receivedLabelReflectsThePacketArrivalTime() {
        val base = 1_753_600_000_000L
        val label = rxLogReceivedLabel(base, formatter = timestampTestFormatter)
        assertTrue(label.isNotBlank(), "the collapsed row shows when the packet arrived")
        assertNotEquals(
            label,
            rxLogReceivedLabel(base + 90 * 60 * 1000L, formatter = timestampTestFormatter),
            "a packet 90 minutes later reads as a different time",
        )
        assertEquals(
            label,
            rxLogReceivedLabel(base, formatter = timestampTestFormatter),
            "the label is derived from the entry, not from now",
        )
    }

    @Test
    fun aLastRadioStoreIsNotLive() {
        assertFalse(rxLogIsLive(storePresent = true, isRadioReady = false))
        assertFalse(rxLogIsLive(storePresent = false, isRadioReady = true))
        assertTrue(rxLogIsLive(storePresent = true, isRadioReady = true))
    }

    @Test
    fun liveStatusTalkBackJoinsThePillAndPacketCount() {
        assertEquals("Live, 42 packets", rxLogLiveStatusAnnouncement("Live", "42 packets"))
    }

    @Test
    fun receivedLabelSeparatesPacketsWithinTheSameMinute() {
        val base = 1_753_600_000_000L
        assertNotEquals(
            rxLogReceivedLabel(base, formatter = timestampTestFormatter),
            rxLogReceivedLabel(base + 1_000L, formatter = timestampTestFormatter),
            "repeated packets arrive seconds apart, and ordering them is what the log is for",
        )
    }

    @Test
    fun rssiAndPayloadPreviewUseInjectedUnitsAndDropTheMiddot() {
        assertEquals("-70 дБм", rxLogRssiVisibleText(-70, unit = "дБм"))
        assertEquals(
            "GROUP_TEXT v2, 12 bytes",
            rxLogPayloadTypePreview(
                typeName = "GROUP_TEXT",
                version = 2,
                size = 12,
                bytesLabel = "bytes",
            ),
        )
        assertEquals(
            "TRACE, 4 bytes",
            rxLogPayloadTypePreview(
                typeName = "TRACE",
                version = 0,
                size = 4,
                bytesLabel = "bytes",
            ),
        )
    }

    @Test
    fun searchMatchesEvenAndOddHexPrefixesAcrossHops() {
        val hopAA11 = entry(
            hash = "9999",
            idSuffix = "1",
            pathLength = PathEncoding.encodePathLen(2, 1),
            pathNodes = byteArrayOf(0xAA.toByte(), 0x11),
        )
        val hopAA1122 = entry(
            hash = "8888",
            idSuffix = "2",
            pathLength = PathEncoding.encodePathLen(3, 1),
            pathNodes = byteArrayOf(0xAA.toByte(), 0x11, 0x22),
        )
        val hopAA22 = entry(
            hash = "7777",
            idSuffix = "3",
            pathLength = PathEncoding.encodePathLen(2, 1),
            pathNodes = byteArrayOf(0xAA.toByte(), 0x22),
        )
        val entries = listOf(hopAA11, hopAA1122, hopAA22)

        fun matchedIds(query: String) = entries.filter { RxLogSearch(query).matches(it) }.map { it.id }.toSet()

        assertEquals(setOf(hopAA11.id, hopAA1122.id), matchedIds("AA1"))
        assertEquals(setOf(hopAA11.id, hopAA1122.id), matchedIds("aa11"))
        assertEquals(setOf(hopAA1122.id), matchedIds("AA1122"))
        assertEquals(setOf(hopAA11.id, hopAA1122.id), matchedIds("  AA11\n"))
        assertFalse(RxLogSearch("AA1").matches(hopAA22))
    }

    @Test
    fun searchMatchesTraceTargetsDmEndpointsAndAdvertKeysByHexPrefix() {
        val trace2Payload = ByteArray(8) + byteArrayOf(0x01, 0xAB.toByte(), 0xCD.toByte(), 0x12, 0x34)
        val trace2 = entry(
            hash = "1111",
            idSuffix = "1",
            payloadType = RxLogPayloadType.TRACE,
            pathLength = 0x01,
            pathNodes = byteArrayOf(0xDE.toByte()),
            packetPayload = trace2Payload,
        )
        val trace4Payload = ByteArray(8) + byteArrayOf(0x02, 0x77, 0x88.toByte(), 0x99.toByte(), 0x00)
        val trace4 = entry(
            hash = "2222",
            idSuffix = "2",
            payloadType = RxLogPayloadType.TRACE,
            pathLength = 0x01,
            pathNodes = byteArrayOf(0xDE.toByte()),
            packetPayload = trace4Payload,
        )
        val direct = entry(
            hash = "3333",
            idSuffix = "3",
            routeType = RouteType.DIRECT.raw,
            payloadType = RxLogPayloadType.TEXT_MESSAGE,
            packetPayload = byteArrayOf(0xEF.toByte(), 0xDE.toByte(), 0x00, 0x00),
        )
        val advert = entry(
            hash = "4444",
            idSuffix = "4",
            payloadType = RxLogPayloadType.ADVERT,
            packetPayload = byteArrayOf(0x9A.toByte(), 0xBC.toByte(), 0xDE.toByte()) + ByteArray(29),
        )
        val entries = listOf(trace2, trace4, direct, advert)

        assertEquals(listOf(trace2.id), entries.filter { RxLogSearch("ab").matches(it) }.map { it.id })
        assertEquals(listOf(trace2.id), entries.filter { RxLogSearch("abcd").matches(it) }.map { it.id })
        assertEquals(listOf(trace4.id), entries.filter { RxLogSearch("778899").matches(it) }.map { it.id })
        assertEquals(listOf(direct.id), entries.filter { RxLogSearch("de").matches(it) }.map { it.id })
        assertEquals(listOf(direct.id), entries.filter { RxLogSearch("ef").matches(it) }.map { it.id })
        assertEquals(listOf(advert.id), entries.filter { RxLogSearch("9abc").matches(it) }.map { it.id })
    }

    @Test
    fun searchMatchesSavedContactNamesAcrossHopsDmTraceTargetsAndAdverts() {
        val aliceKey = byteArrayOf(0xAA.toByte(), 0x11, 0x33, 0x44) + ByteArray(28) { 0x01 }
        val nodeNames = mapOf(
            "AA11" to "Alice",
            "AA1133" to "Alice",
            "AA22" to "Twin",
            "AA2255" to "Twin",
            "BB" to "Alice",
        )
        val aliceHop = entry(
            hash = "1111",
            idSuffix = "1",
            pathLength = 0x41,
            pathNodes = byteArrayOf(0xAA.toByte(), 0x11),
            packetPayload = byteArrayOf(0x01),
        )
        val ambiguous1Byte = entry(
            hash = "2222",
            idSuffix = "2",
            pathLength = 0x01,
            pathNodes = byteArrayOf(0xAA.toByte()),
            packetPayload = byteArrayOf(0x02),
        )
        val aliceAdvert = entry(
            hash = "3333",
            idSuffix = "3",
            payloadType = RxLogPayloadType.ADVERT,
            packetPayload = aliceKey,
        )
        val aliceTrace = entry(
            hash = "4444",
            idSuffix = "4",
            payloadType = RxLogPayloadType.TRACE,
            pathLength = 0x01,
            pathNodes = byteArrayOf(0x01),
            packetPayload = ByteArray(8) + byteArrayOf(0x02, 0xAA.toByte(), 0x11, 0x33, 0x44),
        )
        val directToAlice = entry(
            hash = "5555",
            idSuffix = "5",
            routeType = RouteType.DIRECT.raw,
            payloadType = RxLogPayloadType.TEXT_MESSAGE,
            packetPayload = byteArrayOf(0xBB.toByte(), 0x99.toByte(), 0x00, 0x00),
        )
        val entries = listOf(aliceHop, ambiguous1Byte, aliceAdvert, aliceTrace, directToAlice)

        val search = RxLogSearch("ali", nodeNames)
        assertEquals(
            setOf(aliceHop.id, aliceAdvert.id, aliceTrace.id, directToAlice.id),
            entries.filter { search.matches(it) }.map { it.id }.toSet(),
        )
        assertFalse(search.matches(ambiguous1Byte))
    }

    private companion object {
        const val RESERVED_PAYLOAD_TYPE = 13
    }
}
