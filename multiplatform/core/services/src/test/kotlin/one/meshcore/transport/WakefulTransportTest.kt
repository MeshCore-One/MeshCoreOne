package one.meshcore.transport

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import uniffi.mc1_ffi.encodeOutboundFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class WakefulTransportTest {
    private class FakeWakefulScheduler : WakefulScheduler {
        var elapsedMillis: Long = INITIAL_ELAPSED_MILLIS
        var scheduledCount: Int = 0
            private set
        private val pendingDelays = mutableListOf<CompletableDeferred<Unit>>()

        val pendingCount: Int get() = pendingDelays.size

        override fun elapsedRealtimeMillis(): Long = elapsedMillis

        override suspend fun awaitDelay(duration: Duration) {
            val signal = CompletableDeferred<Unit>()
            scheduledCount += 1
            pendingDelays += signal
            try {
                signal.await()
            } finally {
                pendingDelays.remove(signal)
            }
        }

        fun fireNextDelay() {
            pendingDelays.removeFirstOrNull()?.complete(Unit)
        }
    }

    private class RecordingWakeLockGuard : WakeLockGuard {
        val withWakeLockTags = mutableListOf<String>()
        val leaseTags = mutableListOf<String>()
        val timeouts = mutableListOf<Duration>()
        var activeCount: Int = 0
            private set

        override suspend fun <T> withWakeLock(tag: String, timeout: Duration, block: suspend () -> T): T {
            withWakeLockTags += tag
            timeouts += timeout
            activeCount += 1
            return try {
                block()
            } finally {
                activeCount -= 1
            }
        }

        override fun acquireLease(tag: String, timeout: Duration) {
            leaseTags += tag
        }
    }

    private class ControllableTcpSocket : TcpByteStream {
        private val reads = Channel<ByteArray?>(Channel.UNLIMITED)
        val writeBlocker = CompletableDeferred<Unit>()
        var blockWrites = false
        var closed = false

        override suspend fun connect(connectTimeout: Duration, onNetworkLost: () -> Unit) = Unit

        override suspend fun read(): ByteArray? = reads.receive()

        override suspend fun write(bytes: ByteArray) {
            if (blockWrites) writeBlocker.await()
        }

        fun pushInbound(frame: ByteArray) {
            reads.trySend(frame)
        }

        override fun close() {
            closed = true
            reads.close()
        }
    }

    private class RecordingLinkListener : MeshLinkListener {
        val received = mutableListOf<ByteArray>()
        val drops = mutableListOf<LinkDropReason>()

        override fun onReceived(bytes: ByteArray) {
            received += bytes
        }

        override fun onDisconnected(reason: LinkDropReason) {
            drops += reason
        }
    }

    @Test
    fun tcpHeartbeatUsesWakeLockGuardAndElapsedStalenessDropsAfterDozeJump() = runTest(UnconfinedTestDispatcher()) {
        val scheduler = FakeWakefulScheduler()
        val wakeGuard = RecordingWakeLockGuard()
        val socket = ControllableTcpSocket()
        val listener = RecordingLinkListener()
        var heartbeatProbes = 0
        val link = TcpMeshLink(
            host = "127.0.0.1",
            port = TEST_PORT,
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                heartbeatInterval = 15.seconds,
                receiveWindow = 30.seconds,
                heartbeat = {
                    heartbeatProbes++
                    TcpProbeResult.PROBED
                },
                wakefulScheduler = scheduler,
                wakeLockGuard = wakeGuard,
            ),
            streamFactory = { _, _ -> socket },
        )
        link.setListener(listener)
        link.connect()
        runCurrent()

        scheduler.elapsedMillis += 15_000L
        scheduler.fireNextDelay()
        scheduler.fireNextDelay()
        runCurrent()
        assertTrue(heartbeatProbes >= 1)
        assertTrue(TcpMeshLink.HEARTBEAT_WAKE_LOCK_TAG in wakeGuard.withWakeLockTags)
        assertTrue(
            wakeGuard.timeouts.first() >= 10.seconds,
            "Heartbeat wake lock (${wakeGuard.timeouts.first()}) must be >= 10s to outlast Rust's 8s getTime RPC",
        )
        assertTrue(listener.drops.isEmpty())

        scheduler.elapsedMillis += 20_000L
        scheduler.fireNextDelay()
        scheduler.fireNextDelay()
        runCurrent()
        assertEquals(listOf(LinkDropReason.CONNECTION_LOST), listener.drops)
        assertTrue(socket.closed)
    }

    @Test
    fun tcpWakefulLivenessSchedulesSingleDelayWithoutSteadyStateRxAlarmChurn() = runTest(UnconfinedTestDispatcher()) {
        val scheduler = FakeWakefulScheduler()
        val socket = ControllableTcpSocket()
        val link = TcpMeshLink(
            host = "127.0.0.1",
            port = TEST_PORT,
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                heartbeatInterval = 15.seconds,
                receiveWindow = 30.seconds,
                heartbeat = { TcpProbeResult.PROBED },
                wakefulScheduler = scheduler,
            ),
            streamFactory = { _, _ -> socket },
        )
        link.connect()
        runCurrent()

        assertEquals(1, scheduler.pendingCount)
        assertEquals(1, scheduler.scheduledCount)

        val inbound = encodeOutboundFrame(byteArrayOf(0x01, 0x02)).apply {
            this[0] = INBOUND_DELIMITER
        }
        repeat(3) {
            scheduler.elapsedMillis += 2_000L
            socket.pushInbound(inbound)
            runCurrent()
        }

        assertEquals(1, scheduler.pendingCount)
        assertEquals(1, scheduler.scheduledCount)
    }

    @Test
    fun tcpDozeJumpPastReceiveWindowProbesAndSurvivesWhenReplyArrivesInGrace() = runTest(UnconfinedTestDispatcher()) {
        val scheduler = FakeWakefulScheduler()
        val socket = ControllableTcpSocket()
        val listener = RecordingLinkListener()
        var probes = 0
        val link = TcpMeshLink(
            host = "127.0.0.1",
            port = TEST_PORT,
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                heartbeatInterval = 15.seconds,
                receiveWindow = 30.seconds,
                probeGraceTimeout = 10.seconds,
                heartbeat = {
                    probes += 1
                    TcpProbeResult.PROBED
                },
                wakefulScheduler = scheduler,
            ),
            streamFactory = { _, _ -> socket },
        )
        link.setListener(listener)
        link.connect()
        runCurrent()

        scheduler.elapsedMillis += 35_000L
        scheduler.fireNextDelay()
        runCurrent()

        assertEquals(1, probes)
        assertTrue(listener.drops.isEmpty())
        assertFalse(socket.closed)

        scheduler.elapsedMillis += 2_000L
        socket.pushInbound(encodeOutboundFrame(byteArrayOf(0x0A)).apply { this[0] = INBOUND_DELIMITER })
        runCurrent()

        assertTrue(listener.drops.isEmpty())
        assertFalse(socket.closed)
        assertTrue(link.isConnected)
        assertEquals(1, scheduler.pendingCount)
    }

    @Test
    fun tcpDozeJumpPastReceiveWindowDropsWhenProbeGetsNoReplyWithinGrace() = runTest(UnconfinedTestDispatcher()) {
        val scheduler = FakeWakefulScheduler()
        val socket = ControllableTcpSocket()
        val listener = RecordingLinkListener()
        var probes = 0
        val link = TcpMeshLink(
            host = "127.0.0.1",
            port = TEST_PORT,
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                heartbeatInterval = 15.seconds,
                receiveWindow = 30.seconds,
                probeGraceTimeout = 10.seconds,
                heartbeat = {
                    probes += 1
                    TcpProbeResult.PROBED
                },
                wakefulScheduler = scheduler,
            ),
            streamFactory = { _, _ -> socket },
        )
        link.setListener(listener)
        link.connect()
        runCurrent()

        scheduler.elapsedMillis += 35_000L
        scheduler.fireNextDelay()
        runCurrent()
        assertEquals(1, probes)
        assertTrue(listener.drops.isEmpty())

        scheduler.elapsedMillis += 10_000L
        scheduler.fireNextDelay()
        runCurrent()
        assertEquals(listOf(LinkDropReason.CONNECTION_LOST), listener.drops)
        assertTrue(socket.closed)
    }

    @Test
    fun tcpOutboundQueueOverflowTerminatesWedgedLink() = runTest(UnconfinedTestDispatcher()) {
        val socket = ControllableTcpSocket().apply { blockWrites = true }
        val listener = RecordingLinkListener()
        val link = TcpMeshLink(
            host = "127.0.0.1",
            port = TEST_PORT,
            scope = backgroundScope,
            streamFactory = { _, _ -> socket },
        )
        link.setListener(listener)
        link.connect()

        repeat(TcpMeshLink.MAX_OUTBOUND_QUEUE + OVERFLOW_EXTRA_FRAMES) {
            backgroundScope.launch { link.writeFrame(byteArrayOf(0x01, 0x02)) }
        }
        runCurrent()

        assertEquals(listOf(LinkDropReason.CONNECTION_LOST), listener.drops)
        assertTrue(socket.closed)
    }

    @Test
    fun tcpReaderAcquiresRxWakeLockLeaseOnInboundChunk() = runTest(UnconfinedTestDispatcher()) {
        val wakeGuard = RecordingWakeLockGuard()
        val socket = ControllableTcpSocket()
        val listener = RecordingLinkListener()
        val link = TcpMeshLink(
            host = "127.0.0.1",
            port = TEST_PORT,
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                wakeLockGuard = wakeGuard,
                dropPreHandshakeFrames = false,
            ),
            streamFactory = { _, _ -> socket },
        )
        link.setListener(listener)
        link.connect()
        runCurrent()

        socket.pushInbound(byteArrayOf(0xFF.toByte(), 0x00, 0x01))
        runCurrent()
        assertTrue(wakeGuard.leaseTags.isEmpty(), "Corrupt bytes must not acquire RX wake lock")

        val inboundFrame = encodeOutboundFrame(byteArrayOf(0x01, 0x02)).apply {
            this[0] = INBOUND_DELIMITER
        }
        socket.pushInbound(inboundFrame)
        runCurrent()

        assertEquals(listOf(TcpMeshLink.RX_WAKE_LOCK_TAG), wakeGuard.leaseTags)
        assertEquals(1, listener.received.size)
        link.disconnect()
    }

    @Test
    fun tcpWakefulLivenessSkipsProbeDuringSyncPastReceiveWindowAndDropsImmediatelyOnProbeFailure() =
        runTest(UnconfinedTestDispatcher()) {
            val scheduler = FakeWakefulScheduler()
            val wakeGuard = RecordingWakeLockGuard()
            val socket = ControllableTcpSocket()
            val listener = RecordingLinkListener()
            var probes = 0
            var probeOutcome = TcpProbeResult.SKIPPED
            val link = TcpMeshLink(
                host = "127.0.0.1",
                port = TEST_PORT,
                scope = backgroundScope,
                options = TcpMeshLink.Options(
                    heartbeatInterval = 30.seconds,
                    receiveWindow = 60.seconds,
                    probeGraceTimeout = 10.seconds,
                    heartbeat = {
                        probes += 1
                        probeOutcome
                    },
                    wakefulScheduler = scheduler,
                    wakeLockGuard = wakeGuard,
                ),
                streamFactory = { _, _ -> socket },
            )
            link.setListener(listener)
            link.connect()
            runCurrent()

            val validFrame = encodeOutboundFrame(byteArrayOf(0x01, 0x02)).apply { this[0] = INBOUND_DELIMITER }
            scheduler.elapsedMillis += 20_000L
            socket.pushInbound(validFrame)
            runCurrent()
            scheduler.elapsedMillis += 10_000L
            scheduler.fireNextDelay()
            runCurrent()
            assertEquals(0, probes, "Must not probe when link was active within heartbeatInterval")
            assertTrue(wakeGuard.withWakeLockTags.isEmpty())
            assertTrue(listener.drops.isEmpty())

            scheduler.elapsedMillis += 20_000L
            scheduler.fireNextDelay()
            runCurrent()
            assertEquals(1, probes)
            assertTrue(listener.drops.isEmpty())

            scheduler.elapsedMillis += 35_000L
            scheduler.fireNextDelay()
            runCurrent()
            assertEquals(2, probes)
            assertTrue(listener.drops.isEmpty(), "Skipped sync probes must never stamp a drop deadline")
            assertFalse(socket.closed)
            assertTrue(link.isConnected)

            scheduler.elapsedMillis += 5_000L
            socket.pushInbound(validFrame)
            runCurrent()
            probeOutcome = TcpProbeResult.FAILED
            scheduler.elapsedMillis += 30_000L
            scheduler.fireNextDelay()
            runCurrent()
            assertEquals(3, probes)
            assertEquals(listOf(LinkDropReason.CONNECTION_LOST), listener.drops)
            assertTrue(socket.closed)
            assertFalse(link.isConnected)
        }

    @Test
    fun tcpHeartbeatWakeLockRemainsHeldThroughDozeProbeGraceUntilReply() = runTest(UnconfinedTestDispatcher()) {
        val scheduler = FakeWakefulScheduler()
        val wakeGuard = RecordingWakeLockGuard()
        val socket = ControllableTcpSocket()
        val listener = RecordingLinkListener()
        var activeDuringProbe = 0
        val writeTimeout = 5.seconds
        val graceTimeout = 10.seconds
        val link = TcpMeshLink(
            host = "127.0.0.1",
            port = TEST_PORT,
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                heartbeatInterval = 15.seconds,
                receiveWindow = 30.seconds,
                writeTimeout = writeTimeout,
                probeGraceTimeout = graceTimeout,
                heartbeat = {
                    activeDuringProbe = wakeGuard.activeCount
                    TcpProbeResult.PROBED
                },
                wakefulScheduler = scheduler,
                wakeLockGuard = wakeGuard,
            ),
            streamFactory = { _, _ -> socket },
        )
        link.setListener(listener)
        link.connect()
        runCurrent()

        scheduler.elapsedMillis += 35_000L
        scheduler.fireNextDelay()
        runCurrent()

        assertEquals(1, activeDuringProbe)
        assertEquals(1, wakeGuard.activeCount)
        assertEquals(
            listOf(maxOf(writeTimeout, TcpMeshLink.MIN_HEARTBEAT_WAKE_LOCK_TIMEOUT) + graceTimeout),
            wakeGuard.timeouts,
        )

        scheduler.elapsedMillis += 2_000L
        socket.pushInbound(encodeOutboundFrame(byteArrayOf(0x0A)).apply { this[0] = INBOUND_DELIMITER })
        runCurrent()

        assertEquals(0, wakeGuard.activeCount)
        assertTrue(listener.drops.isEmpty())
    }

    @Test
    fun repeatedSkippedProbesPastDoubleReceiveWindowTriggerTeardown() = runTest(UnconfinedTestDispatcher()) {
        val scheduler = FakeWakefulScheduler()
        val socket = ControllableTcpSocket()
        val listener = RecordingLinkListener()
        var skippedProbes = 0
        val link = TcpMeshLink(
            host = "127.0.0.1",
            port = TEST_PORT,
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                heartbeatInterval = 30.seconds,
                receiveWindow = 60.seconds,
                probeGraceTimeout = 10.seconds,
                heartbeat = {
                    skippedProbes += 1
                    TcpProbeResult.SKIPPED
                },
                wakefulScheduler = scheduler,
            ),
            streamFactory = { _, _ -> socket },
        )
        link.setListener(listener)
        link.connect()
        runCurrent()

        scheduler.elapsedMillis += 30_000L
        scheduler.fireNextDelay()
        runCurrent()
        assertEquals(1, skippedProbes)
        assertTrue(link.isConnected, "Positive witness: first SKIPPED probe at 30s keeps link connected")

        scheduler.elapsedMillis += 35_000L
        scheduler.fireNextDelay()
        runCurrent()
        assertEquals(2, skippedProbes)
        assertTrue(link.isConnected, "Positive witness: SKIPPED probe at 65s (< 120s cap) keeps link connected")

        scheduler.elapsedMillis += 30_000L
        scheduler.fireNextDelay()
        runCurrent()
        assertEquals(3, skippedProbes)
        assertTrue(link.isConnected, "Positive witness: SKIPPED probe at 95s (< 120s cap) keeps link connected")

        scheduler.elapsedMillis += 25_000L
        scheduler.fireNextDelay()
        runCurrent()
        assertEquals(4, skippedProbes)
        assertEquals(listOf(LinkDropReason.CONNECTION_LOST), listener.drops)
        assertTrue(socket.closed)
        assertFalse(link.isConnected)
    }

    private companion object {
        const val INITIAL_ELAPSED_MILLIS = 1_000L
        const val TEST_PORT = 5000
        const val OVERFLOW_EXTRA_FRAMES = 4
        const val INBOUND_DELIMITER: Byte = 0x3E
    }
}
