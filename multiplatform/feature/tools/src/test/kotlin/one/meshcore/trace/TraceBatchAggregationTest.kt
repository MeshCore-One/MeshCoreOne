package one.meshcore.trace

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TraceBatchAggregationTest {
    private fun startHop() =
        TraceHop(hashBytes = null, resolvedName = "Me", snr = 0.0, isStartNode = true, isEndNode = false)

    private fun intermediate(snr: Double) =
        TraceHop(hashBytes = byteArrayOf(0x31), resolvedName = "R", snr = snr, isStartNode = false, isEndNode = false)

    private fun result(durationMs: Int, success: Boolean, hopSnrs: List<Double>): TraceResult {
        val hops = listOf(startHop()) + hopSnrs.map { intermediate(it) }
        return TraceResult(
            hops,
            durationMs,
            success,
            errorMessage = null,
            tracedPathBytes = byteArrayOf(0x31),
            hashSize = 1,
        )
    }

    @Test
    fun successfulResultsKeepsOnlySuccessfulTraces() {
        fun trace(durationMs: Int, success: Boolean, errorMessage: String?) = TraceResult(
            hops = emptyList(),
            durationMs = durationMs,
            success = success,
            errorMessage = errorMessage,
            tracedPathBytes = byteArrayOf(PATH_PREFIX),
            hashSize = HASH_SIZE,
        )
        val success = trace(durationMs = SUCCESS_DURATION_MS, success = true, errorMessage = null)
        val failed = trace(durationMs = FAILED_DURATION_MS, success = false, errorMessage = TIMEOUT_MESSAGE)

        val kept = successfulResults(listOf(success, failed, success))

        assertEquals(KEPT_SUCCESS_COUNT, kept.size)
        assertEquals(listOf(success, success), kept)
        assertTrue(kept.all { it.success })
    }

    @Test
    fun successCountReturnsTheNumberOfSuccessfulTraces() {
        fun trace(durationMs: Int, success: Boolean, errorMessage: String?) = TraceResult(
            hops = emptyList(),
            durationMs = durationMs,
            success = success,
            errorMessage = errorMessage,
            tracedPathBytes = byteArrayOf(PATH_PREFIX),
            hashSize = HASH_SIZE,
        )
        val success = trace(durationMs = SUCCESS_DURATION_MS, success = true, errorMessage = null)
        val failed = trace(durationMs = FAILED_DURATION_MS, success = false, errorMessage = TIMEOUT_MESSAGE)

        assertEquals(KEPT_SUCCESS_COUNT, successCount(listOf(success, failed, success)))
    }

    @Test
    fun rttAggregatesAverageOneHundredTwoHundredAndOneHundredFifty() {
        val results = listOf(
            result(FIRST_SAMPLE_MS, success = true, hopSnrs = listOf(SAMPLE_HOP_SNR)),
            result(SECOND_SAMPLE_MS, success = true, hopSnrs = listOf(SAMPLE_HOP_SNR)),
            result(THIRD_SAMPLE_MS, success = true, hopSnrs = listOf(SAMPLE_HOP_SNR)),
        )

        assertEquals(MEAN_SAMPLE_MS, averageRtt(results))
        assertEquals(FIRST_SAMPLE_MS, minRtt(results))
        assertEquals(SECOND_SAMPLE_MS, maxRtt(results))
    }

    @Test
    fun rttAggregatesLeaveAFailedTraceOutOfOneHundredAndTwoHundred() {
        val results = listOf(
            result(FIRST_SAMPLE_MS, success = true, hopSnrs = listOf(SAMPLE_HOP_SNR)),
            result(FAILED_DURATION_MS, success = false, hopSnrs = emptyList()),
            result(SECOND_SAMPLE_MS, success = true, hopSnrs = listOf(SAMPLE_HOP_SNR)),
        )

        assertEquals(MEAN_SAMPLE_MS, averageRtt(results))
        assertEquals(FIRST_SAMPLE_MS, minRtt(results))
        assertEquals(SECOND_SAMPLE_MS, maxRtt(results))
    }

    @Test
    fun rttAggregatesIgnoreFailedRuns() {
        val results = listOf(
            result(100, success = true, hopSnrs = listOf(5.0)),
            result(0, success = false, hopSnrs = emptyList()),
            result(300, success = true, hopSnrs = listOf(3.0)),
        )
        assertEquals(200, averageRtt(results))
        assertEquals(100, minRtt(results))
        assertEquals(300, maxRtt(results))
    }

    @Test
    fun rttAggregatesAreNullWhenNoRunSucceeds() {
        val results = listOf(result(0, success = false, hopSnrs = emptyList()))
        assertNull(averageRtt(results))
        assertNull(minRtt(results))
        assertNull(maxRtt(results))
    }

    @Test
    fun hopStatsAverageTwoIntermediateHops() {
        val results = listOf(
            result(
                SUCCESS_DURATION_MS,
                success = true,
                hopSnrs = listOf(FIRST_HOP_SAMPLE_A, SECOND_HOP_SAMPLE_A),
            ),
            result(
                SUCCESS_DURATION_MS,
                success = true,
                hopSnrs = listOf(FIRST_HOP_SAMPLE_B, SECOND_HOP_SAMPLE_B),
            ),
            result(
                SUCCESS_DURATION_MS,
                success = true,
                hopSnrs = listOf(FIRST_HOP_SAMPLE_C, SECOND_HOP_SAMPLE_C),
            ),
        )

        assertEquals(
            HopSnrStats(avg = FIRST_HOP_AVERAGE, min = FIRST_HOP_MINIMUM, max = FIRST_HOP_MAXIMUM),
            hopStats(results, index = FIRST_INTERMEDIATE_INDEX),
        )
        assertEquals(
            HopSnrStats(avg = SECOND_HOP_AVERAGE, min = SECOND_HOP_MINIMUM, max = SECOND_HOP_MAXIMUM),
            hopStats(results, index = SECOND_INTERMEDIATE_INDEX),
        )
    }

    @Test
    fun hopStatsIsNullForStartNodeIndex() {
        val results = listOf(result(100, success = true, hopSnrs = listOf(5.0)))
        assertNull(hopStats(results, index = 0))
    }

    @Test
    fun hopStatsAggregatesReceivedSnrAcrossSuccesses() {
        val results = listOf(
            result(100, success = true, hopSnrs = listOf(2.0)),
            result(0, success = false, hopSnrs = listOf(99.0)),
            result(200, success = true, hopSnrs = listOf(8.0)),
        )
        val stats = hopStats(results, index = 1)
        assertEquals(HopSnrStats(avg = 5.0, min = 2.0, max = 8.0), stats)
    }

    @Test
    fun latestHopSnrReadsSevenFromTheSecondSuccess() {
        val results = listOf(
            result(SUCCESS_DURATION_MS, success = true, hopSnrs = listOf(EARLIER_HOP_SNR)),
            result(SUCCESS_DURATION_MS, success = true, hopSnrs = listOf(LATEST_HOP_SNR)),
        )

        assertEquals(LATEST_HOP_SNR, latestHopSnr(results, index = LATEST_HOP_INDEX))
    }

    @Test
    fun latestHopSnrReadsMostRecentSuccess() {
        val results = listOf(
            result(100, success = true, hopSnrs = listOf(2.0)),
            result(200, success = true, hopSnrs = listOf(7.0)),
            result(0, success = false, hopSnrs = emptyList()),
        )
        assertEquals(7.0, latestHopSnr(results, index = 1))
        assertNull(latestHopSnr(results, index = 5))
    }

    @Test
    fun batchSuccessPercentUsesIntegerDivisionLikeIos() {
        assertEquals(0, batchSuccessPercent(successCount = 0, batchSize = 0))
        assertEquals(0, batchSuccessPercent(successCount = 0, batchSize = 3))
        assertEquals(66, batchSuccessPercent(successCount = 2, batchSize = 3))
        assertEquals(100, batchSuccessPercent(successCount = 3, batchSize = 3))
    }
}

private const val SUCCESS_DURATION_MS = 100
private const val FAILED_DURATION_MS = 0
private const val TIMEOUT_MESSAGE = "Timeout"
private const val KEPT_SUCCESS_COUNT = 2
private const val HASH_SIZE = 1
private val PATH_PREFIX = 0xAA.toByte()
private const val FIRST_SAMPLE_MS = 100
private const val SECOND_SAMPLE_MS = 200
private const val THIRD_SAMPLE_MS = 150
private const val MEAN_SAMPLE_MS = 150
private const val SAMPLE_HOP_SNR = 5.0
private const val FIRST_HOP_SAMPLE_A = 5.0
private const val SECOND_HOP_SAMPLE_A = 3.0
private const val FIRST_HOP_SAMPLE_B = 7.0
private const val SECOND_HOP_SAMPLE_B = 1.0
private const val FIRST_HOP_SAMPLE_C = 6.0
private const val SECOND_HOP_SAMPLE_C = 2.0
private const val FIRST_HOP_AVERAGE = 6.0
private const val FIRST_HOP_MINIMUM = 5.0
private const val FIRST_HOP_MAXIMUM = 7.0
private const val SECOND_HOP_AVERAGE = 2.0
private const val SECOND_HOP_MINIMUM = 1.0
private const val SECOND_HOP_MAXIMUM = 3.0
private const val FIRST_INTERMEDIATE_INDEX = 1
private const val SECOND_INTERMEDIATE_INDEX = 2
private const val EARLIER_HOP_SNR = 5.0
private const val LATEST_HOP_SNR = 7.0
private const val LATEST_HOP_INDEX = 1
