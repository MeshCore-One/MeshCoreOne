package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import one.meshcore.meshcore.TraceInfo
import one.meshcore.meshcore.TraceNode
import one.meshcore.meshcore.TraceObservation
import one.meshcore.meshcore.TraceSentInfo
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class ZeroHopPingTest {
    @Test
    fun successUsesMatchingTraceSnr() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val tag = 42L
        val result = zeroHopPing(
            publicKey = ByteArray(32) { 0xAB.toByte() },
            pathHashMode = 0,
            events = events,
            sendTrace = { sentTag, _, _ ->
                events.tryEmit(
                    TraceObservation.Data(
                        TraceInfo(
                            tag = sentTag,
                            authCode = 0,
                            flags = 0,
                            pathLength = 2,
                            path = listOf(
                                TraceNode(hashBytes = byteArrayOf(0x01), snr = 5.5),
                                TraceNode(hashBytes = null, snr = 3.0),
                            ),
                        ),
                    ),
                )
                TraceSentInfo(expectedAck = ByteArray(4), suggestedTimeoutMs = 5_000)
            },
            clock = ZeroHopPingClock(nowMs = { 1_000L }, randomTag = { tag }),
        )
        val success = assertIs<ContactPingResult.Success>(result)
        assertEquals(0, success.latencyMs)
        assertEquals(5.5, success.snrThere)
        assertEquals(3.0, success.snrBack)
    }

    @Test
    fun successInvokesOnHeard() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        var heard = 0
        val result = zeroHopPing(
            publicKey = ByteArray(32) { 0xAB.toByte() },
            pathHashMode = 0,
            events = events,
            sendTrace = { sentTag, _, _ ->
                events.tryEmit(
                    TraceObservation.Data(
                        TraceInfo(
                            tag = sentTag,
                            authCode = 0,
                            flags = 0,
                            pathLength = 2,
                            path = listOf(
                                TraceNode(hashBytes = byteArrayOf(0x01), snr = 5.5),
                                TraceNode(hashBytes = null, snr = 3.0),
                            ),
                        ),
                    ),
                )
                TraceSentInfo(expectedAck = ByteArray(4), suggestedTimeoutMs = 5_000)
            },
            clock = ZeroHopPingClock(nowMs = { 1_000L }, randomTag = { 42L }, onHeard = { heard += 1 }),
        )
        assertIs<ContactPingResult.Success>(result)
        assertEquals(1, heard)
    }

    @Test
    fun successUsesMatchingSnrObservation() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val tag = 0x01020304L
        val result = zeroHopPing(
            publicKey = ByteArray(32) { 0xCD.toByte() },
            pathHashMode = 0,
            events = events,
            sendTrace = { _, _, _ ->
                events.tryEmit(TraceObservation.Snr(tag = tag, localSnr = 3.0, remoteSnr = 5.5))
                TraceSentInfo(expectedAck = ByteArray(4), suggestedTimeoutMs = 5_000)
            },
            clock = ZeroHopPingClock(nowMs = { 1_000L }, randomTag = { tag }),
        )
        val success = assertIs<ContactPingResult.Success>(result)
        assertEquals(5.5, success.snrThere)
        assertEquals(3.0, success.snrBack)
    }

    @Test
    fun traceWidthAndFlagsFollowTheDeviceHashMode() = runTest {
        val key = ByteArray(32) { (it + 1).toByte() }
        val sent = mutableListOf<Pair<Int, ByteArray>>()
        for ((mode, width) in listOf(0 to 1, 1 to 2, 2 to 4)) {
            zeroHopPing(
                publicKey = key,
                pathHashMode = mode,
                events = MutableSharedFlow(),
                sendTrace = { _, flags, path ->
                    sent += flags to path
                    TraceSentInfo(expectedAck = ByteArray(4), suggestedTimeoutMs = 1_000)
                },
                clock = ZeroHopPingClock(nowMs = { 0L }, randomTag = { 7L }),
            )
            val (flags, path) = sent.last()
            assertEquals(mode, flags, "flags must declare the device hash mode")
            assertEquals(width, path.size, "hop width for mode $mode")
            assertContentEquals(key.copyOf(width), path)
        }
    }

    @Test
    fun snrObservationRejectsWrongTagAndHandlesNullRemote() {
        assertEquals(SnrPair(0.0, 2.0), snrObservation(TraceObservation.Snr(0x01020304L, 2.0, null), 0x01020304L))
        assertNull(snrObservation(TraceObservation.Snr(0x01020304L, 2.0, 4.0), 99L))
    }

    @Test
    fun aTimeoutIsNoResponseNotEnglish() = runTest {
        val result = zeroHopPing(
            publicKey = ByteArray(32) { 0xEE.toByte() },
            pathHashMode = 0,
            events = MutableSharedFlow(),
            sendTrace = { _, _, _ ->
                TraceSentInfo(expectedAck = ByteArray(4), suggestedTimeoutMs = 1_000)
            },
            clock = ZeroHopPingClock(nowMs = { 0L }, randomTag = { 1L }),
        )
        assertIs<ContactPingResult.NoResponse>(result)
    }

    @Test
    fun aSendFailureIsDistinctFromNoResponse() = runTest {
        val result = zeroHopPing(
            publicKey = ByteArray(32) { 0xEE.toByte() },
            pathHashMode = 0,
            events = MutableSharedFlow(),
            sendTrace = { _, _, _ -> error("radio down") },
            clock = ZeroHopPingClock(nowMs = { 0L }, randomTag = { 1L }),
        )
        assertIs<ContactPingResult.SendFailed>(result)
    }

    @Test
    fun zeroLatencyTraceReplyInsideSendTraceIsNeverMissedWithoutExtraBuffer() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 0)
        val tag = 99L
        val result = zeroHopPing(
            publicKey = ByteArray(32) { 0xAB.toByte() },
            pathHashMode = 0,
            events = events,
            sendTrace = { sentTag, _, _ ->
                assertEquals(1, events.subscriptionCount.value)
                events.emit(
                    TraceObservation.Data(
                        TraceInfo(
                            tag = sentTag,
                            authCode = 0,
                            flags = 0,
                            pathLength = 2,
                            path = listOf(
                                TraceNode(hashBytes = byteArrayOf(0x01), snr = 6.5),
                                TraceNode(hashBytes = null, snr = 4.0),
                            ),
                        ),
                    ),
                )
                TraceSentInfo(expectedAck = ByteArray(4), suggestedTimeoutMs = 5_000)
            },
            clock = ZeroHopPingClock(nowMs = { 2_000L }, randomTag = { tag }),
        )
        val success = assertIs<ContactPingResult.Success>(result)
        assertEquals(6.5, success.snrThere)
        assertEquals(4.0, success.snrBack)
    }

    @Test
    fun sanitizedTimeoutScalesTheHintThenClamps() {
        assertEquals(5_000L, sanitizedZeroHopTimeoutMs(0))
        assertEquals(1_000L, sanitizedZeroHopTimeoutMs(500))
        assertEquals(1_200L, sanitizedZeroHopTimeoutMs(1_000))
        assertEquals(12_000L, sanitizedZeroHopTimeoutMs(10_000))
        assertEquals(28_800L, sanitizedZeroHopTimeoutMs(24_000))
        assertEquals(30_000L, sanitizedZeroHopTimeoutMs(60_000))
    }

    @Test
    fun aCancelledSendPropagates() = runTest {
        val cancelled = assertFailsWith<CancellationException> {
            zeroHopPing(
                publicKey = ByteArray(32) { 0xEE.toByte() },
                pathHashMode = 0,
                events = MutableSharedFlow(),
                sendTrace = { _, _, _ -> throw CancellationException("superseded") },
                clock = ZeroHopPingClock(nowMs = { 0L }, randomTag = { 1L }),
            )
        }
        assertEquals("superseded", cancelled.message)
    }

    @Test
    fun aHeardStampExceptionStillSucceeds() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val result = zeroHopPing(
            publicKey = ByteArray(32) { 0xAB.toByte() },
            pathHashMode = 0,
            events = events,
            sendTrace = { sentTag, _, _ ->
                events.tryEmit(oneHopTraceReply(sentTag))
                TraceSentInfo(expectedAck = ByteArray(4), suggestedTimeoutMs = 5_000)
            },
            clock = ZeroHopPingClock(nowMs = { 1_000L }, randomTag = { 42L }, onHeard = { error("stamp failed") }),
        )
        assertIs<ContactPingResult.Success>(result)
    }

    @Test
    fun aCancelledHeardStampPropagates() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val cancelled = assertFailsWith<CancellationException> {
            zeroHopPing(
                publicKey = ByteArray(32) { 0xAB.toByte() },
                pathHashMode = 0,
                events = events,
                sendTrace = { sentTag, _, _ ->
                    events.tryEmit(oneHopTraceReply(sentTag))
                    TraceSentInfo(expectedAck = ByteArray(4), suggestedTimeoutMs = 5_000)
                },
                clock = ZeroHopPingClock(
                    nowMs = { 1_000L },
                    randomTag = { 42L },
                    onHeard = { throw CancellationException("superseded") },
                ),
            )
        }
        assertEquals("superseded", cancelled.message)
    }

    private fun oneHopTraceReply(tag: Long): TraceObservation = TraceObservation.Data(
        TraceInfo(
            tag = tag,
            authCode = 0,
            flags = 0,
            pathLength = 1,
            path = listOf(TraceNode(hashBytes = byteArrayOf(0x01), snr = 1.0)),
        ),
    )
}
