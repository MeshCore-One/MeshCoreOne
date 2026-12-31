package one.meshcore.di

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.TraceInfo
import one.meshcore.meshcore.TraceNode
import one.meshcore.meshcore.TraceObservation
import one.meshcore.meshcore.TraceSentInfo
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.model.Uuid
import one.meshcore.trace.TraceFailureMessages
import one.meshcore.trace.TracePathRequest
import one.meshcore.trace.TracePathWaiter
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ToolsRuntimeBindingsTest {
    private val radioId = Uuid.normalized("A0000000-0000-4000-8000-000000000077")
    private val pathBytes = byteArrayOf(0x11)
    private val messages = TraceFailureMessages(noResponse = "no reply", sendFailed = "send failed")

    @Test
    fun runTracePathWithWaiterMapsSendExceptionToFailureAndKeepsWaiterReusable() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies(events = { events }, radioId = { radioId }))

        val failed = runTracePathWithWaiter(
            waiter = waiter,
            request = TracePathRequest(
                pathBytes = pathBytes,
                hashSize = 1,
                flags = 0,
                events = events,
                sendTrace = { _, _, _ -> throw MeshBridgeException(BridgeErrorCode.NOT_CONNECTED, "disconnected") },
                deviceName = "Radio",
                failureMessages = messages,
                nowMs = { 1_000L },
                randomTag = { 42L },
            ),
        )

        assertFalse(failed.success)
        assertEquals("send failed", failed.errorMessage)
        assertTrue(failed.tracedPathBytes.contentEquals(pathBytes))
        assertEquals(1, failed.hashSize)

        val succeeded = runTracePathWithWaiter(
            waiter = waiter,
            request = TracePathRequest(
                pathBytes = pathBytes,
                hashSize = 1,
                flags = 0,
                events = events,
                sendTrace = { tag, _, _ ->
                    events.tryEmit(
                        TraceObservation.Data(
                            TraceInfo(
                                tag = tag,
                                authCode = 0,
                                flags = 0,
                                pathLength = 1,
                                path = listOf(TraceNode(hashBytes = pathBytes.toImmutableBytes(), snr = 4.0)),
                            ),
                        ),
                    )
                    TraceSentInfo(expectedAck = ByteArray(0).toImmutableBytes(), suggestedTimeoutMs = 5_000)
                },
                deviceName = "Radio",
                failureMessages = messages,
                nowMs = { 2_000L },
                randomTag = { 43L },
            ),
        )

        assertTrue(succeeded.success)
    }

    @Test
    fun runTracePathWithWaiterRethrowsCancellationException() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val waiter = TracePathWaiter(TracePathWaiter.Dependencies(events = { events }, radioId = { radioId }))
        val cancelled = CancellationException("cancelled")

        val thrown = assertFailsWith<CancellationException> {
            runTracePathWithWaiter(
                waiter = waiter,
                request = TracePathRequest(
                    pathBytes = pathBytes,
                    hashSize = 1,
                    flags = 0,
                    events = events,
                    sendTrace = { _, _, _ -> throw cancelled },
                    deviceName = "Radio",
                    failureMessages = messages,
                    nowMs = { 1_000L },
                    randomTag = { 44L },
                ),
            )
        }

        assertSame(cancelled, thrown)
    }
}
