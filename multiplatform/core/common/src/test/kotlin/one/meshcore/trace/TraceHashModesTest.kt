package one.meshcore.trace

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TraceHashModesTest {
    @Test
    fun routingHashWidthMaxHopsMatchesFirmwarePathLimits() {
        assertEquals(63, RoutingHashWidth.ONE_BYTE.maxHops)
        assertEquals(32, RoutingHashWidth.TWO_BYTE.maxHops)
        assertEquals(21, RoutingHashWidth.THREE_BYTE.maxHops)
    }

    @Test
    fun traceHashWidthSupportsEightByteAndMapsWireValues() {
        assertEquals(8, TraceHashWidth.EIGHT_BYTE.byteCount)
        assertEquals(3, TraceHashWidth.EIGHT_BYTE.wireFlags)
        assertEquals(TraceHashWidth.EIGHT_BYTE, TraceHashWidth.fromByteCount(8))
        assertEquals(TraceHashWidth.EIGHT_BYTE, TraceHashWidth.fromWireFlags(3))
        assertEquals(TraceHashWidth.EIGHT_BYTE, inferredTraceHashWidth("0102030405060708, AABBCCDDEEFF0011"))
        assertNull(TraceHashWidth.fromByteCount(3))
        assertNull(TraceHashWidth.fromWireFlags(4))
        assertNull(RoutingHashWidth.THREE_BYTE.matchingTraceHashWidth())
        assertEquals(
            TraceHashWidth.ONE_BYTE,
            effectiveTraceHashWidth(override = null, deviceRoutingWidth = RoutingHashWidth.THREE_BYTE),
        )
        assertEquals(
            TraceHashWidth.EIGHT_BYTE,
            effectiveTraceHashWidth(
                override = TraceHashWidth.EIGHT_BYTE,
                deviceRoutingWidth = RoutingHashWidth.THREE_BYTE,
            ),
        )
    }
}
