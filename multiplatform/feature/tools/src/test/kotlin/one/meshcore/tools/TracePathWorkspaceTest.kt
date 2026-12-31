package one.meshcore.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.TracePathRunDto
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.TraceInfo
import one.meshcore.meshcore.TraceNode
import one.meshcore.meshcore.TraceObservation
import one.meshcore.meshcore.TraceSentInfo
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.model.Uuid
import one.meshcore.trace.InMemorySavedTracePathStore
import one.meshcore.trace.SavedTracePathStore
import one.meshcore.trace.TraceFailureMessages
import one.meshcore.trace.TracePathBuilder
import one.meshcore.trace.TracePathRequest
import one.meshcore.trace.TracePathWaiter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TracePathWorkspaceTest {
    @Test
    fun onlyTheCurrentLifecycleOwnerCanRetirePendingWork() = runTest {
        val fixture = Fixture(this)
        fixture.model.run()
        runCurrent()
        fixture.workspace.reset { false }
        runCurrent()
        assertTrue(fixture.model.state.value.isRunning)
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        fixture.workspace.reset { true }
        runCurrent()
        assertFalse(fixture.model.state.value.isRunning)
        assertTrue(fixture.model.builder.outboundPath.isEmpty())
        assertNull(fixture.model.state.value.result)
        assertNull(fixture.waiter.state.value.pendingTag)
    }

    @Test
    fun workspaceReattachesTheSameTagAndDeadlineWithoutResending() = runTest {
        val fixture = Fixture(this)
        fixture.model.run()
        runCurrent()
        val deadline = fixture.waiter.state.value.deadlineEpochMs
        val retired = fixture.first
        val replacement = MutableSharedFlow<TraceObservation>()
        fixture.stream = replacement
        fixture.workspace.reattach()
        runCurrent()
        assertEquals(1, fixture.sends)
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        assertEquals(deadline, fixture.waiter.state.value.deadlineEpochMs)
        retired.emit(response())
        runCurrent()
        assertTrue(fixture.model.state.value.isRunning)
        replacement.emit(response())
        runCurrent()
        assertTrue(fixture.model.state.value.result?.success == true)
        assertFalse(fixture.model.state.value.isRunning)
    }

    @Test
    fun foregroundClaimsTheOriginalDefaultDeadlineAfterTransientMissingSession() = runTest {
        val fixture = Fixture(this)
        fixture.stream = null
        fixture.model.run()
        runCurrent()
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        assertEquals(DEFAULT_DEADLINE_MS, fixture.waiter.state.value.deadlineEpochMs)
        assertTrue(fixture.model.state.value.isRunning)
        fixture.clock = DEFAULT_DEADLINE_MS
        fixture.workspace.expireDeadline()
        runCurrent()
        assertFalse(fixture.model.state.value.isRunning)
        assertEquals("no reply", fixture.model.state.value.errorMessage)
        assertEquals(1, fixture.model.state.value.batchResults.size)
        fixture.workspace.expireDeadline()
        runCurrent()
        assertEquals(1, fixture.model.state.value.batchResults.size)
        assertEquals(1, fixture.sends)
    }

    @Test
    fun hidingDuringTheResponseWaitStillAcceptsTheResponse() = runTest {
        val fixture = Fixture(this)
        val token = fixture.model.attach()
        fixture.model.run()
        runCurrent()
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        assertTrue(fixture.model.state.value.isRunning)
        assertEquals(1, fixture.first.subscriptionCount.value)
        fixture.model.detach(token, false)
        runCurrent()
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        assertTrue(fixture.model.state.value.isRunning)
        assertEquals(1, fixture.first.subscriptionCount.value)
        assertEquals(1, fixture.sends)
        fixture.first.emit(traceResponse())
        runCurrent()
        val result = fixture.model.state.value.result
        assertEquals(true, result?.success)
        assertFalse(fixture.model.state.value.isRunning)
        assertEquals(REPEATER_SNR, result?.hops?.single { !it.isStartNode && !it.isEndNode }?.snr)
        assertEquals(END_NODE_SNR, result?.hops?.single { it.isEndNode }?.snr)
    }

    @Test
    fun explicitCancelDropsALateAckAndALateResponse() = runTest {
        val ack = CompletableDeferred<TraceSentInfo>()
        val fixture = Fixture(this, ack = ack)
        fixture.model.run()
        runCurrent()
        assertEquals(1, fixture.sends)
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        fixture.model.cancelRun()
        runCurrent()
        ack.complete(TraceSentInfo(byteArrayOf().toImmutableBytes(), 0L))
        runCurrent()
        assertFalse(fixture.model.state.value.isRunning)
        assertNull(fixture.model.state.value.errorMessage)
        assertNull(fixture.model.state.value.result)
        assertNull(fixture.waiter.state.value.pendingTag)
        assertNull(fixture.waiter.state.value.deadlineEpochMs)
        assertEquals(1, fixture.model.builder.outboundPath.size)
        assertEquals(1, fixture.sends)
    }

    @Test
    fun explicitCancelDuringTheResponseWaitDropsALateResponse() = runTest {
        val fixture = Fixture(this)
        fixture.model.run()
        runCurrent()
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        assertNotNull(fixture.waiter.state.value.deadlineEpochMs)
        assertEquals(1, fixture.first.subscriptionCount.value)
        fixture.model.cancelRun()
        runCurrent()
        assertEquals(0, fixture.first.subscriptionCount.value)
        assertNull(fixture.waiter.state.value.pendingTag)
        fixture.first.tryEmit(traceResponse())
        runCurrent()
        assertNull(fixture.model.state.value.result)
        assertNull(fixture.model.state.value.errorMessage)
        assertEquals(0, fixture.model.state.value.batchResults.size)
    }

    @Test
    fun explicitCancelBetweenBatchMembersKeepsCompletedResultsAndDropsALateAck() = runTest {
        val firstAck = CompletableDeferred<TraceSentInfo>()
        val secondAck = CompletableDeferred<TraceSentInfo>()
        val fixture = Fixture(this, acks = ArrayDeque(listOf(firstAck, secondAck)))
        fixture.model.setBatchEnabled(true)
        fixture.model.setBatchCount(BATCH_COUNT)
        fixture.model.run()
        runCurrent()
        assertEquals(1, fixture.sends)
        firstAck.complete(TraceSentInfo(byteArrayOf().toImmutableBytes(), 0L))
        runCurrent()
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        fixture.first.emit(traceResponse())
        runCurrent()
        assertEquals(1, fixture.model.state.value.batchResults.size)
        assertTrue(fixture.model.state.value.batchResults[0].success)
        advanceTimeBy(INTER_TRACE_BUFFER_MS)
        runCurrent()
        assertEquals(2, fixture.sends)
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        fixture.model.cancelRun()
        runCurrent()
        secondAck.complete(TraceSentInfo(byteArrayOf().toImmutableBytes(), 0L))
        runCurrent()
        assertEquals(1, fixture.model.state.value.batchResults.size)
        assertTrue(fixture.model.state.value.batchResults[0].success)
        assertFalse(fixture.model.state.value.isRunning)
        assertNull(fixture.model.state.value.errorMessage)
        assertEquals(2, fixture.sends)
        assertNull(fixture.waiter.state.value.pendingTag)
        assertNull(fixture.waiter.state.value.deadlineEpochMs)
        assertEquals(0, fixture.first.subscriptionCount.value)
    }

    @Test
    fun replacementStartTraceDropsTheOldSendCleanup() = runTest {
        val firstAck = CompletableDeferred<TraceSentInfo>()
        val secondAck = CompletableDeferred<TraceSentInfo>()
        val thirdAck = CompletableDeferred<TraceSentInfo>()
        val fixture = Fixture(
            this,
            acks = ArrayDeque(listOf(firstAck, secondAck, thirdAck)),
        )
        fixture.model.setBatchEnabled(true)
        fixture.model.setBatchCount(BATCH_COUNT)
        fixture.model.run()
        runCurrent()
        assertEquals(1, fixture.sends)
        firstAck.complete(TraceSentInfo(byteArrayOf().toImmutableBytes(), 0L))
        runCurrent()
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        fixture.first.emit(traceResponse())
        runCurrent()
        advanceTimeBy(INTER_TRACE_BUFFER_MS)
        runCurrent()
        assertEquals(2, fixture.sends)
        assertEquals(1, fixture.model.state.value.batchResults.size)
        fixture.model.run()
        runCurrent()
        secondAck.complete(TraceSentInfo(byteArrayOf().toImmutableBytes(), 0L))
        runCurrent()
        assertEquals(0, fixture.model.state.value.batchResults.size)
        assertNull(fixture.model.state.value.errorMessage)
        assertEquals(3, fixture.sends)
        assertTrue(fixture.model.state.value.isRunning)
    }

    @Test
    fun canceledSendErrorDoesNotRecordAFailure() = runTest {
        val ack = CompletableDeferred<TraceSentInfo>()
        val fixture = Fixture(this, ack = ack)
        fixture.model.run()
        runCurrent()
        assertEquals(1, fixture.sends)
        fixture.model.cancelRun()
        ack.completeExceptionally(MeshBridgeException(BridgeErrorCode.TIMEOUT, "timeout"))
        runCurrent()
        assertNull(fixture.model.state.value.errorMessage)
        assertEquals(0, fixture.model.state.value.batchResults.size)
        assertNull(fixture.model.state.value.result)
        assertFalse(fixture.model.state.value.isRunning)
    }

    @Test
    fun resetClearsThePathAndResultsAndDoesNotAppendARun() = runTest {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val backing = InMemorySavedTracePathStore()
        val store = object : SavedTracePathStore by backing {
            override suspend fun appendTracePathRun(pathID: Uuid, run: TracePathRunDto) {
                started.complete(Unit)
                gate.await()
                backing.appendTracePathRun(pathID, run)
            }
        }
        val ack = CompletableDeferred<TraceSentInfo>()
        val fixture = Fixture(this, ack = ack, savedPathStore = store)
        val pathBytes = fixture.model.builder.fullPathBytes(fixture.model.state.value.autoReturn)
        val saved = backing.createSavedTracePath(
            radioID = RADIO,
            name = "North",
            pathBytes = pathBytes,
            hashSize = fixture.model.builder.hashSize,
            initialRun = null,
        )
        fixture.model.run()
        runCurrent()
        ack.complete(TraceSentInfo(byteArrayOf().toImmutableBytes(), 0L))
        runCurrent()
        fixture.first.emit(traceResponse())
        runCurrent()
        assertTrue(started.isCompleted)
        assertNotNull(fixture.model.state.value.result)
        assertTrue(fixture.model.builder.outboundPath.isNotEmpty())
        fixture.model.reset()
        gate.complete(Unit)
        runCurrent()
        assertTrue(backing.fetchSavedTracePath(saved.id)?.runs?.isEmpty() == true)
        assertTrue(fixture.model.builder.outboundPath.isEmpty())
        assertNull(fixture.model.state.value.result)
        assertNull(fixture.model.state.value.errorMessage)
        assertEquals(0, fixture.model.state.value.batchResults.size)
    }

    @Test
    fun aNewAdvertisementServiceReceivesTheResponseWithoutAReset() = runTest {
        val fixture = Fixture(this)
        val retired = Channel<TraceObservation>()
        fixture.stream = flow {
            for (event in retired) emit(event)
        }
        fixture.model.run()
        runCurrent()
        assertEquals(1, fixture.model.builder.outboundPath.size)
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        retired.close()
        runCurrent()
        assertTrue(fixture.model.state.value.isRunning)
        assertNull(fixture.model.state.value.result)
        val replacement = MutableSharedFlow<TraceObservation>()
        fixture.stream = replacement
        fixture.workspace.reattach()
        runCurrent()
        assertEquals(1, fixture.sends)
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        replacement.emit(traceResponse())
        runCurrent()
        assertTrue(fixture.model.state.value.result?.success == true)
        assertEquals(1, fixture.model.builder.outboundPath.size)
        assertFalse(fixture.model.state.value.isRunning)
    }

    @Test
    fun resetDoesNotAttachAgainOnTheFollowingReady() = runTest {
        val fixture = Fixture(this)
        fixture.model.run()
        runCurrent()
        assertEquals(1, fixture.model.builder.outboundPath.size)
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        fixture.model.reset()
        runCurrent()
        assertTrue(fixture.model.builder.outboundPath.isEmpty())
        assertNull(fixture.model.state.value.result)
        assertNull(fixture.model.state.value.errorMessage)
        val replacement = MutableSharedFlow<TraceObservation>()
        fixture.stream = replacement
        fixture.workspace.reattach()
        runCurrent()
        replacement.emit(traceResponse())
        runCurrent()
        assertNull(fixture.model.state.value.result)
        assertTrue(fixture.model.builder.outboundPath.isEmpty())
        assertNull(fixture.model.state.value.errorMessage)
        assertNull(fixture.waiter.state.value.pendingTag)
        assertEquals(1, fixture.sends)
    }

    @Test
    fun streamEndWithANilProviderKeepsTheRunWaitingForALaterReady() = runTest {
        val fixture = Fixture(this)
        val retired = Channel<TraceObservation>()
        fixture.stream = flow {
            for (event in retired) emit(event)
        }
        fixture.model.run()
        runCurrent()
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        assertTrue(fixture.model.state.value.isRunning)
        retired.close()
        fixture.stream = null
        runCurrent()
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        assertNull(fixture.model.state.value.result)
        assertTrue(fixture.model.state.value.isRunning)
        assertNull(fixture.model.state.value.errorMessage)
        val ready = MutableSharedFlow<TraceObservation>()
        fixture.stream = ready
        fixture.workspace.reattach()
        runCurrent()
        assertEquals(1, fixture.sends)
        ready.emit(traceResponse())
        runCurrent()
        assertTrue(fixture.model.state.value.result?.success == true)
        assertFalse(fixture.model.state.value.isRunning)
    }

    @Test
    fun aThrowDuringSendFailsFastAndClearsPendingTag() = runTest {
        val fixture = Fixture(this, transientMissingSession = true)
        fixture.model.run()
        runCurrent()
        assertEquals(1, fixture.sends)
        assertNull(fixture.waiter.state.value.pendingTag)
        assertNull(fixture.waiter.state.value.deadlineEpochMs)
        assertEquals("failed", fixture.model.state.value.errorMessage)
        assertFalse(fixture.model.state.value.result?.success == true)
        assertFalse(fixture.model.state.value.isRunning)
    }

    @Test
    fun aThrowBeforeTheTagSetsErrorMessageWhileTheTicketIsCurrent() = runTest {
        val fixture = Fixture(this, throwBeforeTag = true)
        fixture.model.run()
        runCurrent()
        assertEquals("failed", fixture.model.state.value.errorMessage)
        assertNull(fixture.waiter.state.value.pendingTag)
        assertFalse(fixture.model.state.value.isRunning)
        assertNull(fixture.waiter.state.value.deadlineEpochMs)
        assertEquals(0, fixture.sends)
        assertFalse(fixture.model.state.value.result?.success == true)
    }

    @Test
    fun responseThenExpiryKeepsTheSuccess() = runTest {
        val fixture = Fixture(this)
        fixture.model.run()
        runCurrent()
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        fixture.first.emit(traceResponse())
        runCurrent()
        assertEquals(true, fixture.model.state.value.result?.success)
        assertNull(fixture.model.state.value.errorMessage)
        fixture.clock = DEFAULT_DEADLINE_MS
        advanceTimeBy(DEFAULT_DEADLINE_MS)
        fixture.workspace.expireDeadline()
        runCurrent()
        assertEquals(true, fixture.model.state.value.result?.success)
        assertNull(fixture.model.state.value.errorMessage)
        assertFalse(fixture.model.state.value.isRunning)
        assertEquals(1, fixture.sends)
    }

    @Test
    fun expiryThenResponseDoesNotSetResult() = runTest {
        val fixture = Fixture(this)
        fixture.model.run()
        runCurrent()
        assertEquals(TAG, fixture.waiter.state.value.pendingTag)
        fixture.clock = DEFAULT_DEADLINE_MS
        fixture.workspace.expireDeadline()
        runCurrent()
        assertEquals("no reply", fixture.model.state.value.errorMessage)
        assertFalse(fixture.model.state.value.result?.success == true)
        assertFalse(fixture.model.state.value.isRunning)
        fixture.first.tryEmit(traceResponse())
        runCurrent()
        assertEquals("no reply", fixture.model.state.value.errorMessage)
        assertFalse(fixture.model.state.value.result?.success == true)
        assertEquals(1, fixture.sends)
    }

    private fun traceResponse() = TraceObservation.Data(
        TraceInfo(
            tag = TAG,
            authCode = 0L,
            flags = 0,
            pathLength = 1,
            path = listOf(
                TraceNode(hashBytes = byteArrayOf(REPEATER_HASH).toImmutableBytes(), snr = REPEATER_SNR),
                TraceNode(hashBytes = null, snr = END_NODE_SNR),
            ),
        ),
    )

    private class Fixture(
        scope: TestScope,
        transientMissingSession: Boolean = false,
        throwBeforeTag: Boolean = false,
        private val ack: CompletableDeferred<TraceSentInfo>? = null,
        private val acks: ArrayDeque<CompletableDeferred<TraceSentInfo>>? = null,
        savedPathStore: SavedTracePathStore? = null,
    ) {
        val first = MutableSharedFlow<TraceObservation>()
        var stream: Flow<TraceObservation>? = first
        var clock = 0L
        var sends = 0
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies({ stream }, { RADIO }))
        val workspace = TracePathWorkspace(
            scope.backgroundScope,
            TracePathWorkspace.Dependencies(
                runner = {
                    { path, width, flags ->
                        waiter.run(
                            TracePathRequest(
                                path, width, flags, stream ?: emptyFlow(),
                                sendTrace = { _, _, _ ->
                                    sends++
                                    if (transientMissingSession) {
                                        throw MeshBridgeException(
                                            BridgeErrorCode.NOT_CONNECTED,
                                            "missing",
                                        )
                                    }
                                    (acks?.removeFirstOrNull() ?: ack)?.await()
                                        ?: TraceSentInfo(byteArrayOf().toImmutableBytes(), 0L)
                                },
                                deviceName = "Radio", failureMessages = TraceFailureMessages("no reply", "send failed"),
                                nowMs = { clock },
                                randomTag = {
                                    if (throwBeforeTag) error("before tag")
                                    TAG
                                },
                            ),
                        )
                    }
                },
                builder = TracePathBuilder.Dependencies(contactService = { null }, radioId = { RADIO }),
                deviceHashMode = { null },
                deviceLocation = { null },
                savedPathStore = savedPathStore,
                recents = null,
            ),
            waiter,
        )
        val model = workspace.bind(TracePathWorkspace.Messages("empty", "failed", "%d failed", "load failed"))
            .also { it.builder.loadSavedPath(byteArrayOf(0x11), 1) }
    }

    private fun response() = TraceObservation.Data(TraceInfo(TAG, 0L, 0, 0, emptyList()))

    private companion object {
        const val TAG = 7L
        const val BATCH_COUNT = 3
        const val DEFAULT_DEADLINE_MS = 30_000L
        const val REPEATER_SNR = 5.0
        const val END_NODE_SNR = 3.0
        val REPEATER_HASH = 0xAB.toByte()
        val RADIO = Uuid("00000000-0000-0000-0000-000000000001")
    }
}
