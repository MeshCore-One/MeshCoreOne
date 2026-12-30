package one.meshcore.trace

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TraceHashSizeTest {
    @Test
    fun traceHashSizeIsPowerOfTwoAcrossModes() {
        assertEquals(1, traceHashSize(0))
        assertEquals(2, traceHashSize(1))
        assertEquals(4, traceHashSize(2))
        assertEquals(8, traceHashSize(3))
    }

    @Test
    fun routingHashSizeIsLinearAcrossModes() {
        assertEquals(1, routingHashSize(0))
        assertEquals(2, routingHashSize(1))
        assertEquals(3, routingHashSize(2))
    }

    @Test
    fun traceAndRoutingAgreeAtLowModesButDivergeAtModeTwo() {
        assertEquals(traceHashSize(0), routingHashSize(0))
        assertEquals(traceHashSize(1), routingHashSize(1))
        assertTrue(traceHashSize(2) != routingHashSize(2))
        assertEquals(4, traceHashSize(2))
        assertEquals(3, routingHashSize(2))
    }

    @Test
    fun validTraceHashSizesArePowersOfTwo() {
        assertEquals(listOf(1, 2, 4, 8), VALID_TRACE_HASH_SIZES)
    }

    @Test
    fun traceHashModeForSizeInvertsTraceHashSize() {
        for (mode in MIN_TRACE_HASH_MODE..MAX_TRACE_HASH_MODE) {
            assertEquals(mode, traceHashModeForSize(traceHashSize(mode)))
        }
    }

    @Test
    fun inferredTraceHashModeReadsUniformWidth() {
        assertEquals(0, inferredTraceHashMode("31,4F,A7"))
        assertEquals(1, inferredTraceHashMode("31A7,4F09"))
        assertEquals(2, inferredTraceHashMode("31A74F09,1122AABB"))
        assertEquals(3, inferredTraceHashMode("31A74F091122AABB,AABBCCDD11223344"))
    }

    @Test
    fun uniformOneByteCodesInferModeZero() {
        assertEquals(MIN_TRACE_HASH_MODE, inferredTraceHashMode("1A,2B"))
    }

    @Test
    fun uniformTwoByteCodesInferModeOne() {
        assertEquals(1, inferredTraceHashMode("1A2B,3C4D"))
    }

    @Test
    fun uniformFourByteCodesInferModeTwo() {
        assertEquals(2, inferredTraceHashMode("AABBCCDD,11223344"))
    }

    @Test
    fun uniformEightByteCodesInferModeThree() {
        assertEquals(MAX_TRACE_HASH_MODE, inferredTraceHashMode("AABBCCDD11223344,5566778899AABBCC"))
    }

    @Test
    fun whitespaceAroundOneByteCodesInfersModeZero() {
        assertEquals(MIN_TRACE_HASH_MODE, inferredTraceHashMode(" 1A , 2B "))
    }

    @Test
    fun mixedWidthsInferNothing() {
        assertNull(inferredTraceHashMode("1A,2B3C"))
    }

    @Test
    fun oddLengthCodeInfersNothing() {
        assertNull(inferredTraceHashMode("1A,2"))
    }

    @Test
    fun nonHexCodeInfersNothing() {
        assertNull(inferredTraceHashMode("1A,ZZ"))
    }

    @Test
    fun threeByteWidthInfersNothing() {
        assertNull(inferredTraceHashMode("1A2B3C,4D5E6F"))
    }

    @Test
    fun emptyAndSeparatorOnlyInputInferNothing() {
        assertNull(inferredTraceHashMode(""))
        assertNull(inferredTraceHashMode(","))
    }

    @Test
    fun inferredTraceHashModeTrimsAndDropsEmptyTokens() {
        assertEquals(1, inferredTraceHashMode(" 31A7 , 4F09 ,"))
    }

    @Test
    fun inferredTraceHashModeRejectsMixedOddNonHexAndEmptyAndInvalidWidth() {
        assertNull(inferredTraceHashMode("31,4F09"))
        assertNull(inferredTraceHashMode("31A"))
        assertNull(inferredTraceHashMode("ZZ"))
        assertNull(inferredTraceHashMode(""))
        assertNull(inferredTraceHashMode("  ,  "))
        assertNull(inferredTraceHashMode("31A74F"))
    }

    @Test
    fun effectiveTraceModeFollowsTheRadioUntilOverridden() {
        assertEquals(0, effectiveTraceMode(override = null, devicePathHashMode = 0))
        assertEquals(1, effectiveTraceMode(override = null, devicePathHashMode = 1))
        assertEquals(0, effectiveTraceMode(override = null, devicePathHashMode = 2))
        assertEquals(0, effectiveTraceMode(override = null, devicePathHashMode = null))
        assertEquals(0, effectiveTraceMode(override = 0, devicePathHashMode = 2))
        assertEquals(2, effectiveTraceMode(override = 2, devicePathHashMode = 0))
        assertEquals(3, effectiveTraceMode(override = 3, devicePathHashMode = 0))
        assertEquals(0, effectiveTraceMode(override = null, devicePathHashMode = 3))
        assertEquals(0, effectiveTraceMode(override = null, devicePathHashMode = 4))
    }

    @Test
    fun effectiveTraceHashWidthFallsBackToOneByteForThreeByteRouting() {
        assertEquals(
            TraceHashWidth.ONE_BYTE,
            effectiveTraceHashWidth(override = null, deviceRoutingWidth = RoutingHashWidth.ONE_BYTE),
        )
        assertEquals(
            TraceHashWidth.TWO_BYTE,
            effectiveTraceHashWidth(override = null, deviceRoutingWidth = RoutingHashWidth.TWO_BYTE),
        )
        assertEquals(
            TraceHashWidth.ONE_BYTE,
            effectiveTraceHashWidth(override = null, deviceRoutingWidth = RoutingHashWidth.THREE_BYTE),
        )
        assertEquals(
            TraceHashWidth.FOUR_BYTE,
            effectiveTraceHashWidth(
                override = TraceHashWidth.FOUR_BYTE,
                deviceRoutingWidth = RoutingHashWidth.THREE_BYTE,
            ),
        )
        assertEquals(
            TraceHashWidth.EIGHT_BYTE,
            effectiveTraceHashWidth(
                override = TraceHashWidth.EIGHT_BYTE,
                deviceRoutingWidth = RoutingHashWidth.THREE_BYTE,
            ),
        )
    }

    @Test
    fun effectiveTraceHashSizeIsPowerOfTwo() {
        assertEquals(2, traceHashSize(effectiveTraceMode(override = null, devicePathHashMode = 1)))
        assertEquals(1, traceHashSize(effectiveTraceMode(override = null, devicePathHashMode = 2)))
        assertEquals(4, traceHashSize(effectiveTraceMode(override = 2, devicePathHashMode = 2)))
        assertEquals(8, traceHashSize(effectiveTraceMode(override = 3, devicePathHashMode = 0)))
    }
}
