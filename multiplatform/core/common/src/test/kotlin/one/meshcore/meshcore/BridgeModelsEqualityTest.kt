package one.meshcore.meshcore

import one.meshcore.model.TraceHopEntry
import one.meshcore.remotenode.LPPDataPoint
import one.meshcore.remotenode.LPPSensorType
import one.meshcore.remotenode.LPPValue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class BridgeModelsEqualityTest {
    @Test
    fun immutableBytesCopiesDefensivelyAndUsesValueEquality() {
        val source = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())
        val first = source.toImmutableBytes()
        val second = ImmutableBytes.of(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()))

        source[0] = 0x00
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertEquals("DEADBEEF", first.toUppercaseHex())
        assertEquals("deadbeef", first.toHexString())
        assertTrue(first.contentEquals(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())))
        assertTrue(first.startsWith(byteArrayOf(0xDE.toByte(), 0xAD.toByte())))
        assertFalse(first.startsWith(byteArrayOf(0x00)))

        val exported = first.toByteArray()
        exported[1] = 0x00
        assertEquals(0xAD.toByte(), first[1])

        assertSame(ImmutableBytes.EMPTY, ByteArray(0).toImmutableBytes())
        assertNull((null as ByteArray?).toImmutableBytesOrNull())
    }

    @Test
    fun bridgeModelsCompareStructurallyByValueAndIsolateSourceArrays() {
        val keyA = ByteArray(32) { 0x11 }
        val keyB = ByteArray(32) { 0x11 }
        val infoA = SelfInfo(
            advertisementType = 1,
            txPower = 22,
            maxTxPower = 30,
            publicKey = keyA.toImmutableBytes(),
            latitude = 47.6,
            longitude = -122.3,
            multiAcks = 1,
            advertisementLocationPolicy = 0,
            telemetryModeEnvironment = 1,
            telemetryModeLocation = 1,
            telemetryModeBase = 1,
            manualAddContacts = false,
            radioFrequency = 910.525,
            radioBandwidth = 62.5,
            radioSpreadingFactor = 7,
            radioCodingRate = 5,
            name = "Relay",
        )
        val infoB = infoA.copy(publicKey = keyB.toImmutableBytes())
        keyA[0] = 0x99.toByte()

        assertEquals(infoA, infoB)
        assertEquals(infoA.hashCode(), infoB.hashCode())
        assertNotEquals(infoA, infoA.copy(publicKey = ByteArray(32) { 0x22 }.toImmutableBytes()))

        val sentA = TraceSentInfo(byteArrayOf(1, 2, 3, 4).toImmutableBytes(), 5_000L)
        val sentB = TraceSentInfo(byteArrayOf(1, 2, 3, 4).toImmutableBytes(), 5_000L)
        assertEquals(sentA, sentB)
        assertEquals(sentA.hashCode(), sentB.hashCode())

        val traceNode = TraceNode(byteArrayOf(0xAA.toByte()).toImmutableBytes(), 6.5)
        val traceInfo = TraceInfo(1L, 2L, 0, 1, listOf(traceNode, TraceNode(null, 4.0)))
        assertEquals(traceNode, TraceNode(byteArrayOf(0xAA.toByte()).toImmutableBytes(), 6.5))
        val hops = traceInfo.hopEntries
        assertEquals(2, hops.size)
        assertContentEquals(byteArrayOf(0xAA.toByte()), (hops[0] as TraceHopEntry.Intermediate).hopHash)
        assertEquals(TraceHopEntry.LocalReceiverSnr(4.0), hops[1])

        val pathA = PathInfo(
            publicKeyPrefix = byteArrayOf(1, 2, 3, 4, 5, 6).toImmutableBytes(),
            outPathLength = 1,
            outPath = byteArrayOf(0x42).toImmutableBytes(),
            inPathLength = 1,
            inPath = byteArrayOf(0x43).toImmutableBytes(),
        )
        assertEquals(pathA, pathA.copy(outPath = byteArrayOf(0x42).toImmutableBytes()))
        assertNotEquals(pathA, pathA.copy(outPath = byteArrayOf(0x44).toImmutableBytes()))

        val tailA = StatusTail.Unresolved(byteArrayOf(0x01, 0x02).toImmutableBytes())
        val tailB = StatusTail.Unresolved(byteArrayOf(0x01, 0x02).toImmutableBytes())
        assertEquals(tailA, tailB)
        assertEquals(tailA.hashCode(), tailB.hashCode())

        val statusA = StatusResponse(
            layout = "repeater",
            publicKeyPrefix = byteArrayOf(1, 2, 3, 4, 5, 6).toImmutableBytes(),
            battery = 3900,
            txQueueLength = 0,
            noiseFloor = -115,
            lastRSSI = -80,
            packetsReceived = 10,
            packetsSent = 5,
            airtime = 100,
            uptime = 3600,
            sentFlood = 2,
            sentDirect = 3,
            receivedFlood = 4,
            receivedDirect = 6,
            fullEvents = 0,
            lastSNR = 7.5,
            directDuplicates = 0,
            floodDuplicates = 0,
            rxAirtime = 50,
            receiveErrors = 1,
            tail = tailA,
        )
        assertEquals(statusA, statusA.copy(publicKeyPrefix = byteArrayOf(1, 2, 3, 4, 5, 6).toImmutableBytes()))

        val telemetryA = TelemetryResponse(
            publicKeyPrefix = byteArrayOf(1, 2, 3, 4, 5, 6).toImmutableBytes(),
            tag = byteArrayOf(9, 8, 7, 6).toImmutableBytes(),
            rawData = byteArrayOf(0x01, 0x74, 0x01, 0x90.toByte()).toImmutableBytes(),
            points = listOf(LPPDataPoint(1, LPPSensorType.VOLTAGE, LPPValue.FloatValue(4.0))),
        )
        assertEquals(telemetryA, telemetryA.copy(tag = byteArrayOf(9, 8, 7, 6).toImmutableBytes()))

        val neighbourA = Neighbour(byteArrayOf(0x10, 0x20, 0x30, 0x40).toImmutableBytes(), 15L, 5.25)
        val neighboursA = NeighboursResponse(
            publicKeyPrefix = byteArrayOf(1, 2, 3, 4, 5, 6).toImmutableBytes(),
            tag = byteArrayOf(1, 2, 3, 4).toImmutableBytes(),
            totalCount = 1,
            neighbours = listOf(neighbourA),
        )
        assertEquals(neighboursA, neighboursA.copy(neighbours = listOf(neighbourA.copy())))

        val discoverA = DiscoverResponse(
            nodeType = 2,
            snrIn = 5.0,
            snr = 6.0,
            rssi = -85,
            pathLength = 1,
            tag = byteArrayOf(1, 2, 3, 4).toImmutableBytes(),
            publicKey = ByteArray(32) { 0x5A }.toImmutableBytes(),
        )
        assertEquals(discoverA, discoverA.copy(publicKey = ByteArray(32) { 0x5A }.toImmutableBytes()))
    }
}
