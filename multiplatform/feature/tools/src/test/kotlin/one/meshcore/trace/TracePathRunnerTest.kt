package one.meshcore.trace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.runTest
import one.meshcore.meshcore.TraceInfo
import one.meshcore.meshcore.TraceNode
import one.meshcore.meshcore.TraceObservation
import one.meshcore.meshcore.TraceSentInfo
import one.meshcore.meshcore.toImmutableBytes
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TracePathRunnerTest {
    @Test
    fun buildTraceResultHopsStartMidEnd() {
        val path = listOf(
            TraceNode(hashBytes = byteArrayOf(0x11).toImmutableBytes(), snr = 3.5),
            TraceNode(hashBytes = byteArrayOf(0x22).toImmutableBytes(), snr = 1.0),
        )
        val hops = buildTraceResultHops(path, deviceName = "Me") { bytes ->
            if (bytes.contentEquals(byteArrayOf(0x11))) "R1" else null
        }
        assertEquals(4, hops.size)
        assertTrue(hops.first().isStartNode)
        assertEquals("Me", hops.first().resolvedName)
        assertEquals(0.0, hops.first().snr)
        assertEquals("R1", hops[1].resolvedName)
        assertEquals(3.5, hops[1].snr)
        assertTrue(hops.last().isEndNode)
        assertEquals(1.0, hops.last().snr)
    }

    @Test
    fun sanitizedFloodTimeoutScalesAddsGraceThenClamps() {
        assertEquals(30_000L, sanitizedFloodTimeoutMs(0))
        assertEquals(11_600L, sanitizedFloodTimeoutMs(3_000))
        assertEquals(14_000L, sanitizedFloodTimeoutMs(5_000))
        assertEquals(60_000L, sanitizedFloodTimeoutMs(120_000))
    }

    @Test
    fun runTracePathSuccessBuildsResult() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val pathBytes = byteArrayOf(0x11)
        val result = runTracePath(
            TracePathRequest(
                pathBytes = pathBytes,
                hashSize = 1,
                flags = 0,
                events = events,
                sendTrace = { sentTag, _, _ ->
                    events.tryEmit(
                        TraceObservation.Data(
                            TraceInfo(
                                tag = sentTag,
                                authCode = 0,
                                flags = 0,
                                pathLength = 1,
                                path = listOf(TraceNode(hashBytes = byteArrayOf(0x11).toImmutableBytes(), snr = 4.0)),
                            ),
                        ),
                    )
                    TraceSentInfo(expectedAck = ByteArray(0).toImmutableBytes(), suggestedTimeoutMs = 5_000)
                },
                deviceName = "Radio",
                failureMessages = TraceFailureMessages("fail", "send fail"),
                nowMs = { 1_000L },
                randomTag = { 42L },
            ),
        )
        assertTrue(result.success)
        assertEquals(3, result.hops.size)
        assertEquals(4.0, result.hops[1].snr)
        assertEquals("Radio", result.hops.first().resolvedName)
    }

    @Test
    fun oneRepeaterTraceResponseBuildsStartRepeaterAndEndHops() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val result = runTracePath(
            TracePathRequest(
                pathBytes = byteArrayOf(0xAB.toByte()),
                hashSize = 1,
                flags = 0,
                events = events,
                sendTrace = { sentTag, _, _ ->
                    events.tryEmit(
                        TraceObservation.Data(
                            TraceInfo(
                                tag = sentTag,
                                authCode = 0,
                                flags = 0,
                                pathLength = 1,
                                path = listOf(
                                    TraceNode(hashBytes = byteArrayOf(0xAB.toByte()).toImmutableBytes(), snr = 5.0),
                                    TraceNode(hashBytes = null, snr = 3.0),
                                ),
                            ),
                        ),
                    )
                    TraceSentInfo(expectedAck = ByteArray(0).toImmutableBytes(), suggestedTimeoutMs = 5_000)
                },
                deviceName = "Radio",
                failureMessages = TraceFailureMessages("fail", "send fail"),
                nowMs = { 1_000L },
                randomTag = { 42L },
            ),
        )
        assertTrue(result.success)
        assertEquals(3, result.hops.size)
        val start = result.hops[0]
        assertTrue(start.isStartNode)
        assertTrue(!start.isEndNode)
        assertNull(start.hashBytes)
        assertEquals(0.0, start.snr)
        val repeater = result.hops[1]
        assertTrue(!repeater.isStartNode)
        assertTrue(!repeater.isEndNode)
        assertTrue(repeater.hashBytes.contentEquals(byteArrayOf(0xAB.toByte())))
        assertEquals(5.0, repeater.snr)
        val end = result.hops[2]
        assertTrue(end.isEndNode)
        assertTrue(!end.isStartNode)
        assertNull(end.hashBytes)
        assertEquals(3.0, end.snr)
    }

    @Test
    fun multiByteHashKeepsFullBytesAndNoResolvedName() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val hash = byteArrayOf(0xAB.toByte(), 0xCD.toByte())
        val result = runTracePath(
            TracePathRequest(
                pathBytes = hash,
                hashSize = 2,
                flags = 0,
                events = events,
                sendTrace = { sentTag, _, _ ->
                    events.tryEmit(
                        TraceObservation.Data(
                            TraceInfo(
                                tag = sentTag,
                                authCode = 0,
                                flags = 0,
                                pathLength = 1,
                                path = listOf(
                                    TraceNode(hashBytes = hash.toImmutableBytes(), snr = 5.0),
                                    TraceNode(hashBytes = null, snr = 3.0),
                                ),
                            ),
                        ),
                    )
                    TraceSentInfo(expectedAck = ByteArray(0).toImmutableBytes(), suggestedTimeoutMs = 5_000)
                },
                deviceName = "Radio",
                failureMessages = TraceFailureMessages("fail", "send fail"),
                nowMs = { 1_000L },
                randomTag = { 42L },
            ),
        )
        assertTrue(result.success)
        val repeater = result.hops[1]
        assertTrue(repeater.hashBytes.contentEquals(hash))
        assertNull(repeater.resolvedName)
        assertEquals("ABCD", repeater.hashDisplayString)
    }

    @Test
    fun singleByteHashStoresAbAndDisplaysAb() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val hash = byteArrayOf(0xAB.toByte())
        val result = runTracePath(
            TracePathRequest(
                pathBytes = hash,
                hashSize = 1,
                flags = 0,
                events = events,
                sendTrace = { sentTag, _, _ ->
                    events.tryEmit(
                        TraceObservation.Data(
                            TraceInfo(
                                tag = sentTag,
                                authCode = 0,
                                flags = 0,
                                pathLength = 1,
                                path = listOf(
                                    TraceNode(hashBytes = hash.toImmutableBytes(), snr = 5.0),
                                    TraceNode(hashBytes = null, snr = 3.0),
                                ),
                            ),
                        ),
                    )
                    TraceSentInfo(expectedAck = ByteArray(0).toImmutableBytes(), suggestedTimeoutMs = 5_000)
                },
                deviceName = "Radio",
                failureMessages = TraceFailureMessages("fail", "send fail"),
                nowMs = { 1_000L },
                randomTag = { 42L },
            ),
        )
        assertTrue(result.success)
        val repeater = result.hops[1]
        assertTrue(repeater.hashBytes.contentEquals(hash))
        assertEquals("AB", repeater.hashDisplayString)
    }

    @Test
    fun threeRepeaterTraceResponseBuildsFiveHops() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val aa = byteArrayOf(0xAA.toByte())
        val bb = byteArrayOf(0xBB.toByte())
        val cc = byteArrayOf(0xCC.toByte())
        val result = runTracePath(
            TracePathRequest(
                pathBytes = aa + bb + cc,
                hashSize = 1,
                flags = 0,
                events = events,
                sendTrace = { sentTag, _, _ ->
                    events.tryEmit(
                        TraceObservation.Data(
                            TraceInfo(
                                tag = sentTag,
                                authCode = 0,
                                flags = 0,
                                pathLength = 3,
                                path = listOf(
                                    TraceNode(hashBytes = aa.toImmutableBytes(), snr = 6.0),
                                    TraceNode(hashBytes = bb.toImmutableBytes(), snr = 4.0),
                                    TraceNode(hashBytes = cc.toImmutableBytes(), snr = 2.0),
                                    TraceNode(hashBytes = null, snr = -1.0),
                                ),
                            ),
                        ),
                    )
                    TraceSentInfo(expectedAck = ByteArray(0).toImmutableBytes(), suggestedTimeoutMs = 5_000)
                },
                deviceName = "Radio",
                failureMessages = TraceFailureMessages("fail", "send fail"),
                nowMs = { 1_000L },
                randomTag = { 42L },
            ),
        )
        assertTrue(result.success)
        assertEquals(5, result.hops.size)
        assertEquals(0.0, result.hops[0].snr)
        assertTrue(result.hops[0].isStartNode)
        assertNull(result.hops[0].hashBytes)
        assertTrue(result.hops[1].hashBytes.contentEquals(aa))
        assertEquals(6.0, result.hops[1].snr)
        assertTrue(result.hops[2].hashBytes.contentEquals(bb))
        assertEquals(4.0, result.hops[2].snr)
        assertTrue(result.hops[3].hashBytes.contentEquals(cc))
        assertEquals(2.0, result.hops[3].snr)
        assertTrue(result.hops[4].isEndNode)
        assertNull(result.hops[4].hashBytes)
        assertEquals(-1.0, result.hops[4].snr)
    }

    @Test
    fun nonMatchingTraceTagDoesNotBuildHops() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 1)
        var delivered = 0
        val repeater = byteArrayOf(0xAB.toByte())
        val result = runTracePath(
            TracePathRequest(
                pathBytes = repeater,
                hashSize = 1,
                flags = 0,
                events = events.onEach { delivered += 1 },
                sendTrace = { sentTag, _, _ ->
                    assertEquals(12_345L, sentTag)
                    assertTrue(
                        events.tryEmit(
                            TraceObservation.Data(
                                TraceInfo(
                                    tag = 99_999L,
                                    authCode = 0,
                                    flags = 0,
                                    pathLength = 1,
                                    path = listOf(
                                        TraceNode(hashBytes = repeater.toImmutableBytes(), snr = 5.0),
                                        TraceNode(hashBytes = null, snr = 3.0),
                                    ),
                                ),
                            ),
                        ),
                    )
                    TraceSentInfo(expectedAck = ByteArray(0).toImmutableBytes(), suggestedTimeoutMs = 0)
                },
                deviceName = "Radio",
                failureMessages = TraceFailureMessages("no reply", "send fail"),
                nowMs = { 0L },
                randomTag = { 12_345L },
            ),
        )
        assertEquals(1, delivered)
        assertTrue(!result.success)
        assertEquals("no reply", result.errorMessage)
        assertEquals(0, result.hops.size)
        assertEquals(30_000L, testScheduler.currentTime)
    }

    @Test
    fun aSendExceptionFailsImmediatelyWithSendFailed() = runTest {
        var sendAttempts = 0
        val result = runTracePath(
            TracePathRequest(
                pathBytes = byteArrayOf(0x11),
                hashSize = 1,
                flags = 0,
                events = MutableSharedFlow(),
                sendTrace = { _, _, _ ->
                    sendAttempts += 1
                    throw IOException("radio down")
                },
                deviceName = "Radio",
                failureMessages = TraceFailureMessages("no reply", "send fail"),
                nowMs = { testScheduler.currentTime },
                randomTag = { 7L },
            ),
        )

        assertEquals(1, sendAttempts)
        assertTrue(!result.success)
        assertEquals("send fail", result.errorMessage)
        assertTrue(testScheduler.currentTime < 100L)
    }

    @Test
    fun runTracePathTimeoutIsNoResponse() = runTest {
        val result = runTracePath(
            TracePathRequest(
                pathBytes = byteArrayOf(0x11),
                hashSize = 1,
                flags = 0,
                events = MutableSharedFlow(),
                sendTrace = { _, _, _ ->
                    TraceSentInfo(expectedAck = ByteArray(0).toImmutableBytes(), suggestedTimeoutMs = 0)
                },
                deviceName = "Radio",
                failureMessages = TraceFailureMessages("no reply", "send fail"),
                nowMs = { 0L },
                randomTag = { 7L },
            ),
        )

        assertTrue(!result.success)
        assertEquals("no reply", result.errorMessage)
    }

    @Test
    fun runTracePathEmptyPathFailsImmediately() = runTest {
        val result = runTracePath(
            TracePathRequest(
                pathBytes = ByteArray(0),
                hashSize = 1,
                flags = 0,
                events = MutableSharedFlow(),
                sendTrace = { _, _, _ -> error("should not send") },
                deviceName = "Radio",
                failureMessages = TraceFailureMessages("No path", "send fail"),
                nowMs = { 0L },
            ),
        )
        assertTrue(!result.success)
        assertEquals("No path", result.errorMessage)
    }

    @Test
    fun anEmptyTimeoutPathShowsAnEmptyString() = runTest {
        val result = runTracePath(
            TracePathRequest(
                pathBytes = ByteArray(0),
                hashSize = 1,
                flags = 0,
                events = MutableSharedFlow(),
                sendTrace = { _, _, _ -> error("should not send") },
                deviceName = "Radio",
                failureMessages = TraceFailureMessages("No path", "send fail"),
                nowMs = { 0L },
            ),
        )
        assertTrue(!result.success)
        assertTrue(result.tracedPathBytes.isEmpty())
        assertEquals("", result.tracedPathString)
    }

    @Test
    fun aCancelledTraceSendRethrows() = runTest {
        val cancelled = CancellationException("stopped")
        val thrown = assertFailsWith<CancellationException> {
            runTracePath(traceRequest { _, _, _ -> throw cancelled })
        }

        assertSame(cancelled, thrown)
    }

    private fun traceRequest(sendTrace: suspend (Long, Int, ByteArray) -> TraceSentInfo) = TracePathRequest(
        pathBytes = byteArrayOf(0x11),
        hashSize = 1,
        flags = 0,
        events = MutableSharedFlow(),
        sendTrace = sendTrace,
        deviceName = "Radio",
        failureMessages = TraceFailureMessages("no reply", "send fail"),
        nowMs = { 0L },
        randomTag = { 7L },
    )
}
