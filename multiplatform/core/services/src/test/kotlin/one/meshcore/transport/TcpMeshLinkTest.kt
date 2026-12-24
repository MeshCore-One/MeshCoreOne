package one.meshcore.transport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class TcpMeshLinkTest {
    private class VirtualWakefulScheduler(private val scheduler: TestCoroutineScheduler) : WakefulScheduler {
        override fun elapsedRealtimeMillis(): Long = scheduler.currentTime

        override suspend fun awaitDelay(duration: Duration) {
            delay(duration)
        }
    }

    private class FakeTcpSocket : TcpByteStream {
        private val inbound = Channel<ByteArray>(Channel.UNLIMITED)
        val writes = mutableListOf<ByteArray>()
        var closed = false
            private set
        var connectDelay: Duration = Duration.ZERO
        var onConnect: (suspend () -> Unit)? = null
        var failConnectWith: Throwable? = null
        var failReadWith: Throwable? = null
        private var networkLostCallback: (() -> Unit)? = null

        override suspend fun connect(connectTimeout: Duration, onNetworkLost: () -> Unit) {
            networkLostCallback = onNetworkLost
            failConnectWith?.let { throw it }
            onConnect?.invoke()
            if (connectDelay > Duration.ZERO) delay(connectDelay)
        }

        override suspend fun read(): ByteArray? {
            failReadWith?.let { throw it }
            return inbound.receiveCatching().getOrNull()
        }

        override suspend fun write(bytes: ByteArray) {
            writes += bytes.copyOf()
        }

        override fun close() {
            closed = true
            networkLostCallback = null
            inbound.close()
        }

        fun simulateNetworkLost() {
            networkLostCallback?.invoke()
        }

        fun pushInbound(bytes: ByteArray) {
            inbound.trySend(bytes)
        }

        fun closePeer() {
            inbound.close()
        }
    }

    private fun testLink(
        host: String = "host",
        port: Int = PORT,
        scope: kotlinx.coroutines.CoroutineScope,
        options: TcpMeshLink.Options = TcpMeshLink.Options(),
        streamFactory: (String, Int) -> TcpByteStream,
    ): TcpMeshLink = TcpMeshLink(
        host = host,
        port = port,
        scope = scope,
        options = options,
        streamFactory = streamFactory,
    )

    private class RecordingListener : MeshLinkListener {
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
    fun connectTimesOutWhenTheSocketNeverCompletes() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket().apply { connectDelay = 999.seconds }
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(connectTimeout = 10.seconds),
        ) { _, _ -> socket }

        assertFailsWith<TcpTransportException.ConnectionTimeout> { link.connect() }
        assertTrue(socket.closed, "a timed-out connect must close the socket")
    }

    @Test
    fun connectFailureIsMappedToConnectionFailed() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket().apply { failConnectWith = RuntimeException("refused") }
        val link = testLink(scope = backgroundScope) { _, _ -> socket }

        assertFailsWith<TcpTransportException.ConnectionFailed> { link.connect() }
        assertTrue(socket.closed)
    }

    @Test
    fun aCancelledConnectClosesTheSocketAndRethrows() = runTest(UnconfinedTestDispatcher()) {
        val cancelled = CancellationException("stopped")
        val socket = FakeTcpSocket().apply { failConnectWith = cancelled }
        val link = testLink(scope = backgroundScope) { _, _ -> socket }

        val thrown = assertFailsWith<CancellationException> { link.connect() }

        assertEquals("stopped", thrown.message)
        assertTrue(socket.closed)
    }

    @Test
    fun aFailedReadDropsTheLink() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket().apply { failReadWith = IllegalStateException("reset") }
        val listener = RecordingListener()
        val link = testLink(scope = backgroundScope) { _, _ -> socket }
        link.setListener(listener)

        link.connect()
        advanceUntilIdle()

        assertEquals(listOf(LinkDropReason.CONNECTION_LOST), listener.drops)
        assertTrue(socket.closed)
        assertEquals(false, link.isConnected)
    }

    @Test
    fun aCancelledReadLeavesTheLinkUp() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket().apply { failReadWith = CancellationException("stopped") }
        val listener = RecordingListener()
        val link = testLink(scope = backgroundScope) { _, _ -> socket }
        link.setListener(listener)

        link.connect()
        advanceUntilIdle()

        assertTrue(listener.drops.isEmpty())
        assertEquals(true, link.isConnected)
        assertEquals(false, socket.closed)
    }

    @Test
    fun blankHostIsRejected() = runTest(UnconfinedTestDispatcher()) {
        val link = testLink(host = "", scope = backgroundScope) { _, _ -> FakeTcpSocket() }
        assertFailsWith<TcpTransportException.InvalidHost> { link.connect() }
    }

    @Test
    fun outOfRangePortIsRejected() = runTest(UnconfinedTestDispatcher()) {
        val link = testLink(port = 0, scope = backgroundScope) { _, _ -> FakeTcpSocket() }
        assertFailsWith<TcpTransportException.InvalidPort> { link.connect() }
    }

    @Test
    fun outboundBytesAreLengthPrefixFramedOnTheWire() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket()
        val link = testLink(scope = backgroundScope) { _, _ -> socket }
        link.connect()

        assertTrue(link.writeFrame(byteArrayOf(0x01, 0x02)))

        assertContentEquals(byteArrayOf(0x3C, 0x02, 0x00, 0x01, 0x02), socket.writes.single())
    }

    @Test
    fun oversizedOutboundFrameRejectsPerCallWithoutTearingDownTcpSocket() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket()
        val listener = RecordingListener()
        val link = testLink(scope = backgroundScope) { _, _ -> socket }
        link.setListener(listener)
        link.connect()

        val error = assertFailsWith<FrameTooLargeException> {
            link.writeFrame(ByteArray(TcpMeshLink.MAX_FRAME_PAYLOAD_BYTES + 1) { 0x42 })
        }
        assertEquals(TcpMeshLink.MAX_FRAME_PAYLOAD_BYTES + 1, error.frameBytes)
        assertEquals(TcpMeshLink.MAX_FRAME_PAYLOAD_BYTES, error.maxPayloadBytes)
        assertTrue(link.isConnected)
        assertFalse(socket.closed)
        assertTrue(listener.drops.isEmpty())

        assertTrue(link.writeFrame(byteArrayOf(0x01, 0x02)))
        assertContentEquals(byteArrayOf(0x3C, 0x02, 0x00, 0x01, 0x02), socket.writes.single())
    }

    @Test
    fun isConnectedFollowsTheTcpSession() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket()
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(receiveWindow = 999.seconds),
        ) { _, _ -> socket }
        assertEquals(false, link.isConnected)
        link.connect()
        assertEquals(true, link.isConnected)
        link.disconnect()
        assertEquals(false, link.isConnected)
    }

    @Test
    fun inboundBytesAreDecodedAndDeliveredAsFrames() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket()
        val listener = RecordingListener()
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(dropPreHandshakeFrames = false),
        ) { _, _ -> socket }
        link.setListener(listener)
        link.connect()

        socket.pushInbound(byteArrayOf(0x3E, 0x02, 0x00, 0xAA.toByte(), 0xBB.toByte()))
        advanceUntilIdle()

        assertContentEquals(byteArrayOf(0xAA.toByte(), 0xBB.toByte()), listener.received.single())
    }

    @Test
    fun preHandshakeStaleFramesAreDiscardedUntilFirstOutboundWrite() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket()
        val listener = RecordingListener()
        val link = testLink(scope = backgroundScope) { _, _ -> socket }
        link.setListener(listener)
        link.connect()

        socket.pushInbound(byteArrayOf(0x3E, 0x02, 0x00, 0xDE.toByte(), 0xAD.toByte()))
        runCurrent()
        assertTrue(listener.received.isEmpty(), "Stale pre-handshake frame must be discarded")

        assertTrue(link.writeFrame(byteArrayOf(0x16)))
        socket.pushInbound(byteArrayOf(0x3E, 0x02, 0x00, 0x0D, 0x0E))
        runCurrent()
        assertContentEquals(byteArrayOf(0x0D, 0x0E), listener.received.single())
    }

    @Test
    fun corruptInboundBytesDoNotResetStalenessWatchdog() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket()
        val listener = RecordingListener()
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                receiveWindow = 30.seconds,
                wakefulScheduler = VirtualWakefulScheduler(testScheduler),
            ),
        ) { _, _ -> socket }
        link.setListener(listener)
        link.connect()

        advanceTimeBy(20.seconds)
        socket.pushInbound(byteArrayOf(0xFF.toByte(), 0x00, 0x01, 0x3E, 0x00, 0x00))
        advanceTimeBy(15.seconds)
        runCurrent()
        assertEquals(listOf(LinkDropReason.CONNECTION_LOST), listener.drops)
        assertTrue(socket.closed)
    }

    @Test
    fun heartbeatProbeFiresOnItsInterval() = runTest(UnconfinedTestDispatcher()) {
        var probeCount = 0
        val socket = FakeTcpSocket()
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                heartbeatInterval = 30.seconds,
                receiveWindow = 999.seconds,
                heartbeat = {
                    probeCount++
                    TcpProbeResult.PROBED
                },
                wakefulScheduler = VirtualWakefulScheduler(testScheduler),
            ),
        ) { _, _ -> socket }
        link.connect()

        advanceTimeBy(95.seconds)
        runCurrent()

        assertEquals(3, probeCount)
    }

    @Test
    fun staleLinkWithNoInboundTrafficDropsAfterTheReceiveWindow() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket()
        val listener = RecordingListener()
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                receiveWindow = 30.seconds,
                wakefulScheduler = VirtualWakefulScheduler(testScheduler),
            ),
        ) { _, _ -> socket }
        link.setListener(listener)
        link.connect()

        advanceTimeBy(31.seconds)
        runCurrent()

        assertEquals(listOf(LinkDropReason.CONNECTION_LOST), listener.drops)
        assertTrue(socket.closed)
    }

    @Test
    fun inboundTrafficResetsTheStalenessWindow() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket()
        val listener = RecordingListener()
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                receiveWindow = 30.seconds,
                wakefulScheduler = VirtualWakefulScheduler(testScheduler),
            ),
        ) { _, _ -> socket }
        link.setListener(listener)
        link.connect()

        advanceTimeBy(20.seconds)
        socket.pushInbound(VALID_OK_FRAME)
        advanceTimeBy(20.seconds)
        runCurrent()
        assertTrue(listener.drops.isEmpty(), "traffic within the window must not drop the link")

        advanceTimeBy(15.seconds)
        runCurrent()
        assertEquals(listOf(LinkDropReason.CONNECTION_LOST), listener.drops)
    }

    @Test
    fun anIdleLinkSurvivesRepeatedHeartbeatCyclesOnTheProductionDefaults() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket()
        val listener = RecordingListener()
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                heartbeat = {
                    delay(PROBE_ROUND_TRIP)
                    socket.pushInbound(VALID_OK_FRAME)
                    TcpProbeResult.PROBED
                },
                wakefulScheduler = VirtualWakefulScheduler(testScheduler),
            ),
        ) { _, _ -> socket }
        link.setListener(listener)
        link.connect()

        repeat(IDLE_CYCLES) {
            advanceTimeBy(PRODUCTION_HEARTBEAT_INTERVAL + PROBE_ROUND_TRIP)
            runCurrent()
        }

        assertTrue(listener.drops.isEmpty(), "an idle link answering every heartbeat must not be torn down")
    }

    @Test
    fun postDozeWakeAfterPriorIdleProbeSendsFreshProbeAndKeepsHealthySocketAlive() =
        runTest(UnconfinedTestDispatcher()) {
            val socket = FakeTcpSocket()
            val listener = RecordingListener()
            var probes = 0
            val link = testLink(
                scope = backgroundScope,
                options = TcpMeshLink.Options(
                    heartbeatInterval = 30.seconds,
                    receiveWindow = 60.seconds,
                    probeGraceTimeout = 10.seconds,
                    heartbeat = {
                        probes++
                        if (probes >= 2) {
                            socket.pushInbound(VALID_OK_FRAME)
                        }
                        TcpProbeResult.PROBED
                    },
                    wakefulScheduler = VirtualWakefulScheduler(testScheduler),
                ),
            ) { _, _ -> socket }
            link.setListener(listener)
            link.connect()

            advanceTimeBy(30.seconds)
            runCurrent()
            assertEquals(1, probes, "Positive witness: first idle probe ran before Doze sleep")
            assertTrue(listener.drops.isEmpty())

            advanceTimeBy(31.seconds)
            runCurrent()
            assertEquals(2, probes, "Post-Doze wake must issue a fresh probe before tearing down")
            assertTrue(listener.drops.isEmpty())
            assertTrue(link.isConnected)
            assertFalse(socket.closed)
        }

    @Test
    fun theStalenessWindowOutlastsAWholeHeartbeatPeriod() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket()
        val listener = RecordingListener()
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(wakefulScheduler = VirtualWakefulScheduler(testScheduler)),
        ) { _, _ -> socket }
        link.setListener(listener)
        link.connect()

        advanceTimeBy(PRODUCTION_HEARTBEAT_INTERVAL + 1.seconds)
        runCurrent()
        assertTrue(listener.drops.isEmpty(), "one silent heartbeat period must not close the window")

        advanceTimeBy(PRODUCTION_HEARTBEAT_INTERVAL)
        runCurrent()
        assertEquals(listOf(LinkDropReason.CONNECTION_LOST), listener.drops)
    }

    @Test
    fun halfFrameThenPeerCloseDropsWithoutDeliveringAPartialFrame() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket()
        val listener = RecordingListener()
        val link = testLink(scope = backgroundScope) { _, _ -> socket }
        link.setListener(listener)
        link.connect()

        socket.pushInbound(byteArrayOf(0x3E, 0x03, 0x00, 0xAA.toByte()))
        socket.closePeer()
        advanceUntilIdle()

        assertTrue(listener.received.isEmpty(), "an incomplete frame must never be delivered")
        assertEquals(listOf(LinkDropReason.CONNECTION_LOST), listener.drops)
    }

    @Test
    fun explicitDisconnectFiresNoListenerCallback() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket()
        val listener = RecordingListener()
        val link = testLink(scope = backgroundScope) { _, _ -> socket }
        link.setListener(listener)
        link.connect()

        link.disconnect()
        advanceUntilIdle()

        assertTrue(listener.drops.isEmpty(), "a user-initiated disconnect must not notify onDisconnected")
        assertTrue(socket.closed)
    }

    @Test
    fun disconnectBeforeConnectPreventsSocketCreationAndHeartbeatLeaks() = runTest(UnconfinedTestDispatcher()) {
        var socketsCreated = 0
        var heartbeatCalls = 0
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                heartbeat = {
                    heartbeatCalls += 1
                    TcpProbeResult.PROBED
                },
            ),
        ) { _, _ ->
            socketsCreated += 1
            FakeTcpSocket()
        }

        link.disconnect()
        assertFailsWith<CancellationException> { link.connect() }
        advanceTimeBy(PRODUCTION_HEARTBEAT_INTERVAL * 2)

        assertEquals(0, socketsCreated)
        assertFalse(link.isConnected)
        assertEquals(0, heartbeatCalls)
    }

    @Test
    fun disconnectDuringConnectClosesSocketWithoutLeakingJobs() = runTest(UnconfinedTestDispatcher()) {
        val connectEntered = CompletableDeferred<Unit>()
        val allowConnectReturn = CompletableDeferred<Unit>()
        val socket = FakeTcpSocket().apply {
            onConnect = {
                connectEntered.complete(Unit)
                allowConnectReturn.await()
            }
        }
        val listener = RecordingListener()
        var heartbeatCalls = 0
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                heartbeat = {
                    heartbeatCalls += 1
                    TcpProbeResult.PROBED
                },
            ),
        ) { _, _ -> socket }
        link.setListener(listener)

        val connecting = async { link.connect() }
        connectEntered.await()
        link.disconnect()
        allowConnectReturn.complete(Unit)

        assertFailsWith<CancellationException> { connecting.await() }
        advanceTimeBy(PRODUCTION_HEARTBEAT_INTERVAL * 2)

        assertTrue(socket.closed)
        assertFalse(link.isConnected)
        assertEquals(0, heartbeatCalls)
        assertTrue(listener.drops.isEmpty())
    }

    @Test
    fun concurrentConnectRejectsSecondAttemptWithoutOpeningSecondSocket() = runTest(UnconfinedTestDispatcher()) {
        val connectEntered = CompletableDeferred<Unit>()
        val allowConnectReturn = CompletableDeferred<Unit>()
        var socketsCreated = 0
        val socket = FakeTcpSocket().apply {
            onConnect = {
                connectEntered.complete(Unit)
                allowConnectReturn.await()
            }
        }
        val link = testLink(scope = backgroundScope) { _, _ ->
            socketsCreated += 1
            socket
        }

        val first = async { link.connect() }
        connectEntered.await()
        assertFailsWith<TcpTransportException.ConnectionFailed> { link.connect() }
        assertEquals(1, socketsCreated)

        allowConnectReturn.complete(Unit)
        first.await()
        assertTrue(link.isConnected)
        link.disconnect()
    }

    @Test
    fun writeFrameRejectsImmediatelyWhenDisconnectedBeforeConnectAndAfterDisconnect() =
        runTest(UnconfinedTestDispatcher()) {
            val socket = FakeTcpSocket()
            val link = testLink(scope = backgroundScope) { _, _ -> socket }

            assertFalse(link.isConnected, "Positive witness: link starts disconnected")
            assertFalse(link.writeFrame(byteArrayOf(0x01, 0x02)))
            assertTrue(socket.writes.isEmpty())

            link.connect()
            assertTrue(link.writeFrame(byteArrayOf(0x01, 0x02)))
            assertEquals(1, socket.writes.size)

            link.disconnect()
            assertFalse(link.isConnected)
            assertFalse(link.writeFrame(byteArrayOf(0x03, 0x04)))
            assertEquals(1, socket.writes.size)
        }

    @Test
    fun boundNetworkLostCallbackTerminatesActiveTcpLinkImmediately() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket()
        val listener = RecordingListener()
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(receiveWindow = 999.seconds),
        ) { _, _ -> socket }
        link.setListener(listener)
        link.connect()
        assertTrue(link.isConnected, "Positive witness: link is connected before network loss")

        socket.simulateNetworkLost()
        advanceUntilIdle()

        assertFalse(link.isConnected)
        assertTrue(socket.closed)
        assertEquals(listOf(LinkDropReason.CONNECTION_LOST), listener.drops)
    }

    @Test
    fun livenessDelayFailureTerminatesLink() = runTest(UnconfinedTestDispatcher()) {
        val socket = FakeTcpSocket()
        val listener = RecordingListener()
        var delayCalls = 0
        val failingScheduler = object : WakefulScheduler {
            override suspend fun awaitDelay(duration: Duration) {
                delayCalls++
                throw IllegalStateException("alarm manager unavailable")
            }
        }
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                heartbeatInterval = 15.seconds,
                receiveWindow = 30.seconds,
                wakefulScheduler = failingScheduler,
            ),
        ) { _, _ -> socket }
        link.setListener(listener)
        link.connect()
        advanceUntilIdle()

        assertTrue(delayCalls >= 1, "Positive witness: failing awaitDelay actually executed")
        assertFalse(link.isConnected)
        assertTrue(socket.closed)
        assertEquals(listOf(LinkDropReason.CONNECTION_LOST), listener.drops)
    }

    @Test
    fun writeFrameCompletesFalseInsteadOfHangingWhenDisconnectRacesOutboundHandoff() =
        runTest(StandardTestDispatcher()) {
            val socket = FakeTcpSocket()
            val link = testLink(
                scope = backgroundScope,
                options = TcpMeshLink.Options(receiveWindow = 999.seconds),
            ) { _, _ -> socket }
            link.connect()
            runCurrent()
            assertTrue(link.isConnected, "Positive witness: link connected with writer parked on outbound channel")
            assertTrue(socket.writes.isEmpty())

            val write = async(start = CoroutineStart.UNDISPATCHED) { link.writeFrame(byteArrayOf(0x01, 0x02)) }
            assertFalse(write.isCompleted, "Positive witness: writeFrame is awaiting handoff completion")

            link.disconnect()
            assertFalse(write.await(), "Undelivered in-handoff frame must resolve false instead of hanging")
            assertTrue(socket.writes.isEmpty(), "Positive witness: writer was cancelled before writing the frame")
        }

    @Test
    fun boundNetworkLostDuringConnectFailsWithConnectionFailedWithoutDropping() = runTest(UnconfinedTestDispatcher()) {
        val connectEntered = CompletableDeferred<Unit>()
        val allowConnectReturn = CompletableDeferred<Unit>()
        val socket = FakeTcpSocket().apply {
            onConnect = {
                connectEntered.complete(Unit)
                allowConnectReturn.await()
            }
        }
        val listener = RecordingListener()
        var heartbeatCalls = 0
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                heartbeat = {
                    heartbeatCalls += 1
                    TcpProbeResult.PROBED
                },
            ),
        ) { _, _ -> socket }
        link.setListener(listener)

        val connecting = async { runCatching { link.connect() } }
        connectEntered.await()
        socket.simulateNetworkLost()
        allowConnectReturn.complete(Unit)

        assertIs<TcpTransportException.ConnectionFailed>(connecting.await().exceptionOrNull())
        advanceTimeBy(PRODUCTION_HEARTBEAT_INTERVAL * 2)

        assertTrue(socket.closed)
        assertFalse(link.isConnected)
        assertEquals(0, heartbeatCalls)
        assertTrue(listener.drops.isEmpty(), "Mid-connect network loss must not fire onDisconnected")
    }

    @Test
    fun synchronousBoundNetworkLostDuringConnectFailsWithConnectionFailed() = runTest(StandardTestDispatcher()) {
        var networkLostFired = false
        lateinit var socket: FakeTcpSocket
        socket = FakeTcpSocket().apply {
            onConnect = {
                networkLostFired = true
                socket.simulateNetworkLost()
            }
        }
        val listener = RecordingListener()
        var heartbeatCalls = 0
        val link = testLink(
            scope = backgroundScope,
            options = TcpMeshLink.Options(
                heartbeat = {
                    heartbeatCalls += 1
                    TcpProbeResult.PROBED
                },
            ),
        ) { _, _ -> socket }
        link.setListener(listener)

        assertFailsWith<TcpTransportException.ConnectionFailed> { link.connect() }
        advanceTimeBy(PRODUCTION_HEARTBEAT_INTERVAL * 2)
        advanceUntilIdle()

        assertTrue(networkLostFired, "Positive witness: onNetworkLost fired synchronously inside connect")
        assertTrue(socket.closed)
        assertFalse(link.isConnected)
        assertEquals(0, heartbeatCalls)
        assertTrue(listener.drops.isEmpty(), "Mid-connect network loss must not fire onDisconnected")
    }

    private companion object {
        const val PORT = 5000

        val PRODUCTION_HEARTBEAT_INTERVAL = 30.seconds

        val PROBE_ROUND_TRIP = 500.milliseconds

        const val IDLE_CYCLES = 5

        val VALID_OK_FRAME = byteArrayOf(0x3E, 0x01, 0x00, 0x00)
    }
}
