package one.meshcore.trace

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import one.meshcore.meshcore.TraceInfo
import one.meshcore.meshcore.TraceNode
import one.meshcore.meshcore.TraceObservation
import one.meshcore.meshcore.TraceSentInfo
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.model.Uuid
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TracePathWaiterTest {
    @Test
    fun replacementStreamKeepsTheOriginalTagDeadlineAndSendCount() = runTest {
        val first = MutableSharedFlow<TraceObservation>()
        val replacement = MutableSharedFlow<TraceObservation>()
        var stream = first
        var sends = 0
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ stream }, { RADIO }))
        val result = async {
            waiter.run(
                request(first, now = { testScheduler.currentTime }, send = {
                    sends++
                    ACK
                }),
            )
        }
        runCurrent()
        val deadline = waiter.state.value.deadlineEpochMs
        advanceTimeBy(1_000L)
        stream = replacement
        waiter.reattach()
        runCurrent()
        assertEquals(TAG, waiter.state.value.pendingTag)
        assertEquals(deadline, waiter.state.value.deadlineEpochMs)
        assertEquals(1, sends)
        first.emit(response())
        runCurrent()
        assertFalse(result.isCompleted)
        replacement.emit(response())
        assertTrue(result.await().success)
        assertNull(waiter.state.value.pendingTag)
    }

    @Test
    fun aResponseCanCompleteBeforeTheSendAcknowledgement() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        val ack = CompletableDeferred<TraceSentInfo>()
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { RADIO }))
        val result = async { waiter.run(request(events, send = { ack.await() })) }
        runCurrent()
        assertNull(waiter.state.value.deadlineEpochMs)
        events.emit(response())
        assertTrue(result.await().success)
        ack.complete(ACK)
        runCurrent()
        assertNull(waiter.state.value.pendingTag)
    }

    @Test
    fun aResponseFromADifferentRadioIsIgnored() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        var radio = PENDING_RADIO
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { radio }))
        val result = async { waiter.run(request(events)) }
        try {
            runCurrent()
            assertEquals(TAG, waiter.state.value.pendingTag)
            radio = DIFFERENT_RADIO
            runCurrent()
            assertFalse(result.isCompleted)
            events.emit(response())
            runCurrent()
            assertFalse(result.isCompleted)
            assertEquals(TAG, waiter.state.value.pendingTag)
        } finally {
            result.cancel()
        }
    }

    @Test
    fun theDeadlineStillSettlesTheWaitAfterARadioSwitch() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        var radio = PENDING_RADIO
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { radio }))
        val result = async { waiter.run(request(events, now = { testScheduler.currentTime })) }
        try {
            runCurrent()
            val deadline = requireNotNull(waiter.state.value.deadlineEpochMs)
            radio = DIFFERENT_RADIO
            advanceTimeBy(deadline + BEFORE_TIMEOUT_MS)
            runCurrent()
            assertTrue(result.isCompleted)
            val value = result.await()
            assertFalse(value.success)
            assertEquals("no reply", value.errorMessage)
            assertNull(waiter.state.value.pendingTag)
        } finally {
            result.cancel()
        }
    }

    @Test
    fun aResponseFromTheSameRadioIsAccepted() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { PENDING_RADIO }))
        val result = async { waiter.run(request(events)) }
        runCurrent()
        assertEquals(TAG, waiter.state.value.pendingTag)
        events.emit(response())
        val value = result.await()
        assertTrue(value.success)
        assertNull(waiter.state.value.pendingTag)
    }

    @Test
    fun aResponseIsAcceptedWhenThePendingRadioIsMissing() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        var radio: Uuid? = null
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { radio }))
        val result = async { waiter.run(request(events)) }
        runCurrent()
        assertEquals(TAG, waiter.state.value.pendingTag)
        radio = DIFFERENT_RADIO
        events.emit(response())
        val value = result.await()
        assertTrue(value.success)
        assertNull(waiter.state.value.pendingTag)
    }

    @Test
    fun aResponseIsAcceptedWhenTheLiveRadioIsMissing() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        var radio: Uuid? = PENDING_RADIO
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { radio }))
        val result = async { waiter.run(request(events)) }
        runCurrent()
        assertEquals(TAG, waiter.state.value.pendingTag)
        radio = null
        events.emit(response())
        val value = result.await()
        assertTrue(value.success)
        assertNull(waiter.state.value.pendingTag)
    }

    @Test
    fun aSuccessfulTraceKeepsTheRequestedPath() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        val path = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xAA.toByte())
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { RADIO }))
        val result = async { waiter.run(request(events, pathBytes = path)) }
        runCurrent()
        events.emit(response())
        val value = result.await()
        assertTrue(value.success)
        assertTrue(value.tracedPathBytes.contentEquals(path))
        assertEquals("AA,BB,AA", value.tracedPathString)
    }

    @Test
    fun aTimeoutKeepsTheAttemptedPath() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        val path = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xAA.toByte())
        var clock = 0L
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { RADIO }))
        val result = async { waiter.run(request(events, pathBytes = path, now = { clock })) }
        runCurrent()
        clock = requireNotNull(waiter.state.value.deadlineEpochMs)
        waiter.expireDeadline()
        val value = result.await()
        assertFalse(value.success)
        assertTrue(value.tracedPathBytes.contentEquals(path))
        assertEquals("AA,BB,AA", value.tracedPathString)
    }

    @Test
    fun aTimeoutChunksATwoByteHash() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        val path = byteArrayOf(
            0xAA.toByte(),
            0xBB.toByte(),
            0xCC.toByte(),
            0xDD.toByte(),
            0xAA.toByte(),
            0xBB.toByte(),
        )
        var clock = 0L
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { RADIO }))
        val result = async { waiter.run(request(events, pathBytes = path, hashSize = 2, now = { clock })) }
        runCurrent()
        clock = requireNotNull(waiter.state.value.deadlineEpochMs)
        waiter.expireDeadline()
        val value = result.await()
        assertFalse(value.success)
        assertEquals("AABB,CCDD,AABB", value.tracedPathString)
    }

    @Test
    fun aTimeoutChunksAThreeByteHash() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        val path = byteArrayOf(
            0xAA.toByte(),
            0xBB.toByte(),
            0xCC.toByte(),
            0xDD.toByte(),
            0xEE.toByte(),
            0xFF.toByte(),
            0xAA.toByte(),
            0xBB.toByte(),
            0xCC.toByte(),
        )
        var clock = 0L
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { RADIO }))
        val result = async { waiter.run(request(events, pathBytes = path, hashSize = 3, now = { clock })) }
        runCurrent()
        clock = requireNotNull(waiter.state.value.deadlineEpochMs)
        waiter.expireDeadline()
        val value = result.await()
        assertFalse(value.success)
        assertEquals("AABBCC,DDEEFF,AABBCC", value.tracedPathString)
    }

    @Test
    fun foregroundExpiryClaimsTheOriginalDeadlineOnlyOnce() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        var clock = 0L
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { RADIO }))
        val result = async { waiter.run(request(events, now = { clock })) }
        runCurrent()
        clock = requireNotNull(waiter.state.value.deadlineEpochMs)
        waiter.expireDeadline()
        waiter.expireDeadline()
        events.emit(response())
        val value = result.await()
        assertFalse(value.success)
        assertEquals("no reply", value.errorMessage)
        assertNull(waiter.state.value.pendingTag)
    }

    @Test
    fun anEndedStreamWaitsForReplacementWithoutResending() = runTest {
        val replacement = MutableSharedFlow<TraceObservation>()
        var events = emptyFlow<TraceObservation>()
        var sends = 0
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { RADIO }))
        val result = async {
            waiter.run(
                request(events, send = {
                    sends++
                    ACK
                }),
            )
        }
        runCurrent()
        assertFalse(result.isCompleted)
        events = replacement
        waiter.reattach()
        runCurrent()
        replacement.emit(response())
        assertTrue(result.await().success)
        assertEquals(1, sends)
    }

    @Test
    fun aListenerEstablishedAfterALateConnectReceivesTheTraceResponse() = runTest {
        val connected = MutableSharedFlow<TraceObservation>()
        var events: Flow<TraceObservation>? = null
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { null }))
        val result = async { waiter.run(request(connected, randomTag = { LATE_CONNECT_TAG })) }
        runCurrent()
        assertEquals(LATE_CONNECT_TAG, waiter.state.value.pendingTag)
        assertEquals(0, connected.subscriptionCount.value)
        assertFalse(result.isCompleted)
        events = connected
        runCurrent()
        assertEquals(0, connected.subscriptionCount.value)
        assertFalse(result.isCompleted)
        waiter.reattach()
        runCurrent()
        assertEquals(1, connected.subscriptionCount.value)
        connected.emit(lateConnectResponse())
        val value = result.await()
        assertTrue(value.success)
        assertEquals(REPEATER_SNR, value.hops.single { !it.isStartNode && !it.isEndNode }.snr)
        assertEquals(END_NODE_SNR, value.hops.single { it.isEndNode }.snr)
    }

    @Test
    fun aListenerReestablishedAfterAContainerRebuildReceivesTheTraceResponse() = runTest {
        val replacement = MutableSharedFlow<TraceObservation>()
        val finished = CompletableDeferred<Unit>()
        var oldCollectors = 0
        val first = flow<TraceObservation> {
            oldCollectors += 1
            try {
                finished.await()
            } finally {
                oldCollectors -= 1
            }
        }
        var events: Flow<TraceObservation> = first
        var sends = 0
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { null }))
        val result = async {
            waiter.run(
                request(
                    first,
                    randomTag = { LATE_CONNECT_TAG },
                    send = {
                        sends += 1
                        ACK
                    },
                ),
            )
        }
        runCurrent()
        assertEquals(1, oldCollectors)
        assertEquals(1, sends)
        assertEquals(LATE_CONNECT_TAG, waiter.state.value.pendingTag)
        assertFalse(result.isCompleted)
        finished.complete(Unit)
        runCurrent()
        assertEquals(0, oldCollectors)
        assertFalse(result.isCompleted)
        events = replacement
        runCurrent()
        assertEquals(0, replacement.subscriptionCount.value)
        assertFalse(result.isCompleted)
        waiter.reattach()
        runCurrent()
        assertEquals(1, replacement.subscriptionCount.value)
        assertEquals(0, oldCollectors)
        replacement.emit(lateConnectResponse())
        val value = result.await()
        assertTrue(value.success)
        assertEquals(1, sends)
        assertEquals(REPEATER_SNR, value.hops.single { !it.isStartNode && !it.isEndNode }.snr)
        assertEquals(END_NODE_SNR, value.hops.single { it.isEndNode }.snr)
    }

    @Test
    fun retiringTheWaitDoesNotCreateAFailedResult() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { RADIO }))
        val result = async { waiter.run(request(events)) }
        runCurrent()
        waiter.reset()
        runCurrent()
        assertTrue(result.isCancelled)
        assertNull(waiter.state.value.pendingTag)
    }

    @Test
    fun aCancelledCallerCannotRetireAnExistingWaitOrSend() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { RADIO }))
        val original = async { waiter.run(request(events)) }
        runCurrent()
        val state = waiter.state.value
        var sent = false
        val cancelled = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            waiter.run(
                request(events, send = {
                    sent = true
                    ACK
                }),
            )
        }
        runCurrent()
        assertTrue(cancelled.isCancelled)
        assertFalse(sent)
        assertEquals(state, waiter.state.value)
        events.emit(response())
        assertTrue(original.await().success)
    }

    @Test
    fun cancellationDuringSubscriptionClearsPendingStateWithoutSending() = runTest {
        lateinit var caller: Deferred<TraceResult>
        val events = flow<TraceObservation> {
            caller.cancel()
            awaitCancellation()
        }
        var sent = false
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { RADIO }))
        caller = async {
            waiter.run(
                request(events, send = {
                    sent = true
                    ACK
                }),
            )
        }
        runCurrent()
        assertTrue(caller.isCancelled)
        assertFalse(sent)
        assertNull(waiter.state.value.pendingTag)
    }

    @Test
    fun aRetiredSendAcknowledgementCannotChangeTheReplacementWait() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        val oldAck = CompletableDeferred<TraceSentInfo>()
        var clock = 0L
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { RADIO }))
        val old = async {
            waiter.run(request(events, send = { withContext(NonCancellable) { oldAck.await() } }))
        }
        runCurrent()
        waiter.reset()
        val replacement = async {
            waiter.run(request(events, now = { clock }).copy(randomTag = { TAG + 1L }))
        }
        runCurrent()
        val state = waiter.state.value
        oldAck.complete(ACK)
        runCurrent()
        assertTrue(old.isCancelled)
        assertEquals(state, waiter.state.value)
        clock = requireNotNull(state.deadlineEpochMs)
        waiter.expireDeadline()
        assertFalse(replacement.await().success)
    }

    @Test
    fun aSendExceptionCompletesImmediatelyWithoutArmingADeadline() = runTest {
        val events = MutableSharedFlow<TraceObservation>()
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { RADIO }))
        var sends = 0

        val thrown = assertFailsWith<IOException> {
            waiter.run(
                request(
                    events = events,
                    now = { testScheduler.currentTime },
                    send = {
                        sends += 1
                        throw IOException("ERR_CODE_TABLE_FULL")
                    },
                ),
            )
        }

        assertEquals(1, sends)
        assertEquals("ERR_CODE_TABLE_FULL", thrown.message)
        assertTrue(testScheduler.currentTime < 100L)
        assertNull(waiter.state.value.deadlineEpochMs)
        assertNull(waiter.state.value.pendingTag)
    }

    @Test
    fun forwardWallClockAdjustmentDoesNotExpireTheScheduledWaitEarly() = runTest {
        assertScheduledBudgetSurvivesClockAdjustment(CLOCK_ADJUSTMENT_MS)
    }

    @Test
    fun backwardWallClockAdjustmentDoesNotExtendTheScheduledWait() = runTest {
        assertScheduledBudgetSurvivesClockAdjustment(-CLOCK_ADJUSTMENT_MS)
    }

    private suspend fun TestScope.assertScheduledBudgetSurvivesClockAdjustment(adjustmentMs: Long) {
        val events = MutableSharedFlow<TraceObservation>()
        var civilClock = INITIAL_WALL_CLOCK_MS
        var armedDeadline: Long? = null
        var sends = 0
        val adjusted = CompletableDeferred<Unit>()
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ events }, { RADIO }))
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            armedDeadline = waiter.state.first { it.deadlineEpochMs != null }.deadlineEpochMs
            civilClock += adjustmentMs
            adjusted.complete(Unit)
        }
        val result = async {
            waiter.run(
                request(events, now = { civilClock }, send = {
                    sends++
                    ACK
                }),
            )
        }
        try {
            runCurrent()
            assertTrue(adjusted.isCompleted)
            val deadline = requireNotNull(armedDeadline)
            val budget = deadline - INITIAL_WALL_CLOCK_MS
            assertFalse(result.isCompleted)
            assertEquals(deadline, waiter.state.value.deadlineEpochMs)
            advanceTimeBy(budget - BEFORE_TIMEOUT_MS)
            runCurrent()
            assertFalse(result.isCompleted)
            advanceTimeBy(BEFORE_TIMEOUT_MS)
            runCurrent()
            assertTrue(result.isCompleted)
            assertFalse(result.await().success)
            assertEquals(1, sends)
            assertNull(waiter.state.value.pendingTag)
        } finally {
            result.cancel()
        }
    }

    private fun request(
        events: kotlinx.coroutines.flow.Flow<TraceObservation>,
        pathBytes: ByteArray = byteArrayOf(0x11),
        hashSize: Int = 1,
        now: () -> Long = { 0L },
        send: suspend () -> TraceSentInfo = { ACK },
        randomTag: () -> Long = { TAG },
    ) = TracePathRequest(
        pathBytes = pathBytes, hashSize = hashSize, flags = 0, events = events,
        sendTrace = { _, _, _ -> send() }, deviceName = "Radio",
        failureMessages = TraceFailureMessages("no reply", "send fail"), nowMs = now, randomTag = randomTag,
    )

    private fun response() = TraceObservation.Data(TraceInfo(TAG, 0, 0, 0, emptyList()))

    private fun lateConnectResponse() = TraceObservation.Data(
        TraceInfo(
            tag = LATE_CONNECT_TAG,
            authCode = 0,
            flags = 0,
            pathLength = 1,
            path = listOf(
                TraceNode(hashBytes = byteArrayOf(REPEATER_HASH).toImmutableBytes(), snr = REPEATER_SNR),
                TraceNode(hashBytes = null, snr = END_NODE_SNR),
            ),
        ),
    )

    private companion object {
        const val CLOCK_ADJUSTMENT_MS = 86_400_000L
        const val INITIAL_WALL_CLOCK_MS = 1_000L
        const val BEFORE_TIMEOUT_MS = 1L
        const val TAG = 7L
        const val LATE_CONNECT_TAG = 0x00C0FFEEL
        val REPEATER_HASH = 0xAB.toByte()
        const val REPEATER_SNR = 5.0
        const val END_NODE_SNR = 3.0
        val RADIO = Uuid.random()
        val PENDING_RADIO = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
        val DIFFERENT_RADIO = Uuid.normalized("B0000000-0000-0000-0000-000000000002")
        val ACK = TraceSentInfo(ByteArray(0).toImmutableBytes(), 0L)
    }
}
