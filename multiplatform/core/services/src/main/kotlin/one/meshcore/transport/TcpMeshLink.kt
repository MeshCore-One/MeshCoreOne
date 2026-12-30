package one.meshcore.transport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiStreamFramer
import uniffi.mc1_ffi.encodeOutboundFrame
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.StandardSocketOptions
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.Volatile
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

enum class TcpProbeResult {
    PROBED,
    SKIPPED,
    FAILED,
}

internal interface TcpByteStream {
    suspend fun connect(connectTimeout: Duration, onNetworkLost: () -> Unit)

    suspend fun read(): ByteArray?

    suspend fun write(bytes: ByteArray)

    fun close()
}

class TcpMeshLink internal constructor(
    private val host: String,
    private val port: Int,
    private val scope: CoroutineScope,
    options: Options = Options(),
    private val streamFactory: (host: String, port: Int) -> TcpByteStream,
) : MeshLink {
    constructor(
        host: String,
        port: Int,
        scope: CoroutineScope,
        options: Options = Options(),
    ) : this(
        host = host,
        port = port,
        scope = scope,
        options = options,
        streamFactory = { h, p ->
            SocketChannelStream(
                host = h,
                port = p,
                ioDispatcher = options.ioDispatcher,
                networkBinder = options.networkBinder,
                timeSource = options.timeSource,
            )
        },
    )
    private val connectTimeout = options.connectTimeout
    private val writeTimeout = options.writeTimeout
    private val heartbeatInterval = options.heartbeatInterval
    private val receiveWindow = options.receiveWindow
    private val probeGraceTimeout = options.probeGraceTimeout
    private val heartbeat = options.heartbeat
    private val closeDispatcher = options.closeDispatcher
    private val wakefulScheduler = options.wakefulScheduler
    private val wakeLockGuard = options.wakeLockGuard
    private val dropPreHandshakeFrames = options.dropPreHandshakeFrames

    override val isConnected: Boolean
        get() = connected

    @Volatile
    private var listener: MeshLinkListener? = null

    private val hasSentOutboundFrame = AtomicBoolean(false)
    private val boundNetworkLost = AtomicBoolean(false)

    private val stateMutex = Mutex()
    private var state: LinkState = LinkState.Idle

    private val connectionJob = SupervisorJob(scope.coroutineContext[Job])
    private val connectionScope = CoroutineScope(scope.coroutineContext + connectionJob)

    private class OutboundTcpFrame(val payload: ByteArray, val completion: CompletableDeferred<Boolean>)

    private val outbound = Channel<OutboundTcpFrame>(
        capacity = MAX_OUTBOUND_QUEUE,
        onUndeliveredElement = { undelivered ->
            undelivered.payload.fill(0)
            undelivered.completion.complete(false)
        },
    )

    private val graceWake = AtomicReference<CompletableDeferred<Unit>?>(null)
    private val lastActivityElapsedMs = AtomicLong(0L)
    private val rxGeneration = AtomicLong(0L)

    @Volatile
    private var connected = false

    private sealed interface LinkState {
        data object Idle : LinkState
        data class Connecting(val stream: TcpByteStream) : LinkState
        data class Connected(val stream: TcpByteStream) : LinkState
        data class Closed(val networkLost: Boolean = false) : LinkState
    }

    override fun setListener(listener: MeshLinkListener?) {
        this.listener = listener
    }

    override suspend fun connect() {
        val newStream = acquireConnectingStream() ?: return
        if (!openStream(newStream)) {
            throw TcpTransportException.ConnectionTimeout()
        }
        completeConnect(newStream)
    }

    private fun validateEndpoint() {
        if (host.isBlank()) throw TcpTransportException.InvalidHost()
        if (port !in MIN_PORT..MAX_PORT) throw TcpTransportException.InvalidPort()
    }

    private suspend fun acquireConnectingStream(): TcpByteStream? = stateMutex.withLock {
        when (state) {
            is LinkState.Connected -> null
            is LinkState.Connecting -> throw TcpTransportException.ConnectionFailed("connect already in progress")
            is LinkState.Closed -> throw CancellationException("TCP link already closed")
            is LinkState.Idle -> {
                validateEndpoint()
                boundNetworkLost.set(false)
                streamFactory(host, port).also { state = LinkState.Connecting(it) }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun openStream(target: TcpByteStream): Boolean {
        var resetNeeded = true
        try {
            val opened = try {
                withTimeoutOrNull(connectTimeout) {
                    target.connect(connectTimeout) {
                        boundNetworkLost.set(true)
                        connectionScope.launch { terminate(notify = true, networkLost = true) }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                throw TcpTransportException.ConnectionFailed(error.message ?: error.toString(), error)
            }
            if (opened != null) {
                resetNeeded = false
                return true
            }
            return false
        } finally {
            if (resetNeeded) {
                resetConnectingStateAndClose(target)?.let(::throwConnectClosed)
            }
        }
    }

    private fun throwConnectClosed(closed: LinkState.Closed): Nothing = if (closed.networkLost) {
        throw TcpTransportException.ConnectionFailed("bound network lost")
    } else {
        throw CancellationException("TCP link closed during connect")
    }

    private suspend fun resetConnectingStateAndClose(target: TcpByteStream): LinkState.Closed? =
        withContext(NonCancellable) {
            var terminateForNetworkLoss = false
            var closedState: LinkState.Closed? = null
            stateMutex.withLock {
                when (val current = state) {
                    is LinkState.Connecting -> if (current.stream === target) {
                        if (boundNetworkLost.get()) {
                            terminateForNetworkLoss = true
                            closedState = LinkState.Closed(networkLost = true)
                        } else {
                            state = LinkState.Idle
                        }
                    }
                    is LinkState.Closed -> closedState = current
                    is LinkState.Idle, is LinkState.Connected -> Unit
                }
            }
            if (terminateForNetworkLoss) {
                terminate(notify = false, networkLost = true)
            } else {
                closeStream(target)
            }
            closedState
        }

    private suspend fun completeConnect(target: TcpByteStream) {
        var terminateForNetworkLoss = false
        var closedState: LinkState.Closed? = null
        stateMutex.withLock {
            val current = state
            when {
                current is LinkState.Connecting && current.stream === target -> {
                    if (boundNetworkLost.get()) {
                        terminateForNetworkLoss = true
                        closedState = LinkState.Closed(networkLost = true)
                    } else {
                        state = LinkState.Connected(target)
                        connected = true
                        startReader(target)
                        startWriter(target)
                        startLivenessLoop()
                    }
                }
                current is LinkState.Closed -> closedState = current
                else -> closedState = LinkState.Closed(networkLost = false)
            }
        }
        if (terminateForNetworkLoss) {
            terminate(notify = false, networkLost = true)
        } else if (closedState != null) {
            closeStream(target)
        }
        closedState?.let(::throwConnectClosed)
    }

    override suspend fun writeFrame(bytes: ByteArray): Boolean {
        if (!connected) return false
        hasSentOutboundFrame.set(true)
        val copy = bytes.copyOf()
        val completion = CompletableDeferred<Boolean>()
        val result = outbound.trySend(OutboundTcpFrame(copy, completion))
        if (result.isFailure) {
            copy.fill(0)
            if (!result.isClosed) {
                connectionScope.launch { terminate(notify = true) }
            }
            return false
        }
        return completion.await()
    }

    override suspend fun disconnect() {
        terminate(notify = false)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun startReader(activeStream: TcpByteStream) {
        connectionScope.launch {
            try {
                FfiStreamFramer().use { framer ->
                    while (true) {
                        val chunk = activeStream.read() ?: break
                        val frames = framer.decodeChunk(chunk)
                        if (frames.isNotEmpty()) {
                            wakeLockGuard?.acquireLease(RX_WAKE_LOCK_TAG, RX_WAKE_LOCK_LEASE)
                            lastActivityElapsedMs.set(wakefulScheduler.elapsedRealtimeMillis())
                            rxGeneration.incrementAndGet()
                            graceWake.getAndSet(null)?.complete(Unit)
                            if (!dropPreHandshakeFrames || hasSentOutboundFrame.get()) {
                                frames.forEach { listener?.onReceived(it) }
                            }
                        }
                    }
                }
                terminate(notify = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                terminate(notify = true)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun startWriter(activeStream: TcpByteStream) {
        connectionScope.launch {
            try {
                for (item in outbound) {
                    var wrote = false
                    var rejected: Throwable? = null
                    var frame: ByteArray? = null
                    try {
                        frame = encodeFrameOrReject(item.payload)
                        val written = withTimeoutOrNull(writeTimeout) { activeStream.write(frame) }
                        wrote = written != null
                    } catch (error: FrameTooLargeException) {
                        rejected = error
                    } catch (error: IllegalArgumentException) {
                        rejected = error
                    } finally {
                        item.payload.fill(0)
                        frame?.fill(0)
                        if (rejected != null) {
                            item.completion.completeExceptionally(rejected)
                        } else {
                            item.completion.complete(wrote)
                        }
                    }
                    if (rejected != null) continue
                    if (!wrote) {
                        terminate(notify = true)
                        return@launch
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                terminate(notify = true)
            }
        }
    }

    @Suppress("SwallowedException")
    private fun encodeFrameOrReject(payload: ByteArray): ByteArray = try {
        encodeOutboundFrame(payload)
    } catch (error: FfiException.FrameTooLarge) {
        throw FrameTooLargeException(frameBytes = error.actual.toInt(), maxPayloadBytes = error.max.toInt())
    } catch (error: FfiException.InvalidArgument) {
        throw IllegalArgumentException(error.message, error)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun startLivenessLoop() {
        lastActivityElapsedMs.set(wakefulScheduler.elapsedRealtimeMillis())
        connectionScope.launch {
            try {
                runLivenessLoop()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                terminate(notify = true)
            }
        }
    }

    private fun heartbeatWakeLockTimeout(): Duration = maxOf(writeTimeout, MIN_HEARTBEAT_WAKE_LOCK_TIMEOUT)

    private suspend fun runLivenessLoop() {
        val receiveWindowMs = receiveWindow.inWholeMilliseconds
        val maxSkippedIdleMs = if (receiveWindowMs > Long.MAX_VALUE / MAX_SKIPPED_RECEIVE_WINDOWS) {
            Long.MAX_VALUE
        } else {
            receiveWindowMs * MAX_SKIPPED_RECEIVE_WINDOWS
        }
        val heartbeatIntervalMs = heartbeatInterval.inWholeMilliseconds
        val probe = heartbeat
        var lastProbeMs = lastActivityElapsedMs.get()
        while (connected) {
            val now = wakefulScheduler.elapsedRealtimeMillis()
            val activityMs = lastActivityElapsedMs.get()
            val idleMs = (now - activityMs).coerceAtLeast(0L)
            val probeRefMs = maxOf(activityMs, lastProbeMs)
            val untilProbeMs = if (probe == null) {
                Long.MAX_VALUE
            } else {
                (heartbeatIntervalMs - (now - probeRefMs).coerceAtLeast(0L)).coerceAtLeast(0L)
            }
            when {
                idleMs >= receiveWindowMs -> {
                    if (probe == null) {
                        terminate(notify = true)
                        return
                    }
                    if (!probeAfterWindowExpiry(probe, idleMs, maxSkippedIdleMs, heartbeatIntervalMs)) return
                    lastProbeMs = now
                }
                probe != null && untilProbeMs == 0L -> {
                    val outcome = wakeLockGuard.withOptionalWakeLock(
                        HEARTBEAT_WAKE_LOCK_TAG,
                        heartbeatWakeLockTimeout(),
                    ) { probe() }
                    if (outcome == TcpProbeResult.FAILED) {
                        terminate(notify = true)
                        return
                    }
                    lastProbeMs = now
                }
                else -> wakefulScheduler.awaitDelay(minOf(receiveWindowMs - idleMs, untilProbeMs).milliseconds)
            }
        }
    }

    private suspend fun probeAfterWindowExpiry(
        probe: suspend () -> TcpProbeResult,
        idleMs: Long,
        maxSkippedIdleMs: Long,
        heartbeatIntervalMs: Long,
    ): Boolean {
        val rxBefore = rxGeneration.get()
        val outcome = wakeLockGuard.withOptionalWakeLock(
            HEARTBEAT_WAKE_LOCK_TAG,
            heartbeatWakeLockTimeout() + probeGraceTimeout,
        ) {
            val result = probe()
            if (result == TcpProbeResult.PROBED && rxGeneration.get() == rxBefore) {
                awaitGraceOrActivity(rxBefore)
            }
            result
        }
        return when (outcome) {
            TcpProbeResult.FAILED -> {
                terminate(notify = true)
                false
            }
            TcpProbeResult.SKIPPED -> {
                if (idleMs >= maxSkippedIdleMs) {
                    terminate(notify = true)
                    false
                } else {
                    val remaining = (maxSkippedIdleMs - idleMs).coerceAtLeast(1L)
                    wakefulScheduler.awaitDelay(minOf(heartbeatIntervalMs, remaining).milliseconds)
                    true
                }
            }
            TcpProbeResult.PROBED -> {
                if (rxGeneration.get() == rxBefore) {
                    terminate(notify = true)
                    false
                } else {
                    true
                }
            }
        }
    }

    private suspend fun awaitGraceOrActivity(rxBefore: Long) {
        val wake = CompletableDeferred<Unit>()
        graceWake.set(wake)
        try {
            if (rxGeneration.get() != rxBefore) return
            coroutineScope {
                val timer = launch {
                    wakefulScheduler.awaitDelay(probeGraceTimeout)
                    wake.complete(Unit)
                }
                try {
                    wake.await()
                } finally {
                    timer.cancel()
                }
            }
        } finally {
            graceWake.compareAndSet(wake, null)
        }
    }

    private suspend fun terminate(notify: Boolean, networkLost: Boolean = false) {
        withContext(NonCancellable) {
            var shouldTerminate = false
            var wasConnected = false
            var streamToClose: TcpByteStream? = null
            stateMutex.withLock {
                when (val previous = state) {
                    is LinkState.Closed -> Unit
                    is LinkState.Idle -> {
                        state = LinkState.Closed(networkLost = networkLost)
                        connected = false
                        shouldTerminate = true
                    }
                    is LinkState.Connecting -> {
                        state = LinkState.Closed(networkLost = networkLost)
                        connected = false
                        streamToClose = previous.stream
                        shouldTerminate = true
                    }
                    is LinkState.Connected -> {
                        state = LinkState.Closed(networkLost = networkLost)
                        connected = false
                        streamToClose = previous.stream
                        wasConnected = true
                        shouldTerminate = true
                    }
                }
            }
            if (!shouldTerminate) return@withContext
            connectionJob.cancel()
            outbound.close()
            while (true) {
                val pending = outbound.tryReceive().getOrNull() ?: break
                pending.payload.fill(0)
                pending.completion.complete(false)
            }
            graceWake.getAndSet(null)?.cancel()
            streamToClose?.let { closeStream(it) }
            if (notify && wasConnected) listener?.onDisconnected(LinkDropReason.CONNECTION_LOST)
        }
    }

    private suspend fun closeStream(target: TcpByteStream) {
        val dispatcher = closeDispatcher
        if (dispatcher != null) {
            withContext(dispatcher) { target.close() }
        } else {
            target.close()
        }
    }

    data class Options(
        val connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
        val writeTimeout: Duration = DEFAULT_WRITE_TIMEOUT,
        val heartbeatInterval: Duration = DEFAULT_HEARTBEAT_INTERVAL,
        val receiveWindow: Duration = DEFAULT_RECEIVE_WINDOW,
        val probeGraceTimeout: Duration = DEFAULT_PROBE_GRACE_TIMEOUT,
        val heartbeat: (suspend () -> TcpProbeResult)? = null,
        val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        val networkBinder: TcpSocketNetworkBinder? = null,
        val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
        val closeDispatcher: CoroutineDispatcher? = null,
        val wakefulScheduler: WakefulScheduler = WakefulScheduler.CoroutineDelay,
        val wakeLockGuard: WakeLockGuard? = null,
        val dropPreHandshakeFrames: Boolean = true,
    )

    companion object {
        const val MAX_OUTBOUND_QUEUE: Int = 256
        const val HEARTBEAT_WAKE_LOCK_TAG: String = "meshcore:wifi-heartbeat"
        const val RX_WAKE_LOCK_TAG: String = "meshcore:wifi-rx"
        val RX_WAKE_LOCK_LEASE = 5.seconds
        val DEFAULT_CONNECT_TIMEOUT = 10.seconds
        val DEFAULT_WRITE_TIMEOUT = 5.seconds
        val MIN_HEARTBEAT_WAKE_LOCK_TIMEOUT = 10.seconds
        val DEFAULT_HEARTBEAT_INTERVAL = 30.seconds
        val DEFAULT_PROBE_GRACE_TIMEOUT = 10.seconds

        private const val RECEIVE_WINDOW_HEARTBEAT_PERIODS = 2
        private const val MAX_SKIPPED_RECEIVE_WINDOWS = 2L

        val DEFAULT_RECEIVE_WINDOW = DEFAULT_HEARTBEAT_INTERVAL * RECEIVE_WINDOW_HEARTBEAT_PERIODS

        private const val MIN_PORT = 1
        private const val MAX_PORT = 65535
        const val MAX_FRAME_PAYLOAD_BYTES = 176
    }
}

private class SocketChannelStream(
    private val host: String,
    private val port: Int,
    private val ioDispatcher: CoroutineDispatcher,
    private val networkBinder: TcpSocketNetworkBinder?,
    private val timeSource: TimeSource.WithComparableMarks,
) : TcpByteStream {
    private val channelLock = Any()
    private val readMutex = Mutex()
    private val writeMutex = Mutex()
    private var readBuffer: ByteBuffer? = null
    private var networkLostRegistration: AutoCloseable? = null

    @Volatile
    private var channel: SocketChannel? = null

    @Volatile
    private var connectingChannel: SocketChannel? = null

    @Volatile
    private var closed = false

    override suspend fun connect(connectTimeout: Duration, onNetworkLost: () -> Unit) {
        val callerContext = currentCoroutineContext()
        runCancellableIo(closeOnFailure = true) {
            val binding = networkBinder?.openBinding(host)
            val candidates = resolveCandidates(binding)
            val deadline = if (connectTimeout.isInfinite()) null else timeSource.markNow() + connectTimeout
            var lastError: IOException? = null
            for (address in candidates) {
                callerContext.ensureActive()
                val timeoutMillis = remainingConnectMillis(deadline, lastError)
                try {
                    val opened = connectCandidate(address, timeoutMillis, binding)
                    val lostRegistration = binding?.observeBoundNetworkLost(onNetworkLost)
                    val closedWhileConnecting = synchronized(channelLock) {
                        if (closed) {
                            true
                        } else {
                            channel = opened
                            networkLostRegistration = lostRegistration
                            false
                        }
                    }
                    if (closedWhileConnecting) {
                        runCatching { lostRegistration?.close() }
                        runCatching { opened.close() }
                        throw IOException("Socket closed")
                    }
                    return@runCancellableIo
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: IOException) {
                    lastError = error
                }
            }
            throw lastError ?: IOException("Unable to connect to $host:$port")
        }
    }

    override suspend fun read(): ByteArray? = readMutex.withLock {
        runCancellableIo(closeOnFailure = false) {
            val active = synchronized(channelLock) { channel } ?: throw IOException("Socket not connected")
            val buffer = readBuffer ?: ByteBuffer.allocate(READ_BUFFER_SIZE).also { readBuffer = it }
            var count = 0
            while (count == 0) {
                buffer.clear()
                count = active.read(buffer)
            }
            if (count < 0) null else buffer.array().copyOf(count)
        }
    }

    override suspend fun write(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        writeMutex.withLock {
            runCancellableIo(closeOnFailure = false) {
                val active = synchronized(channelLock) { channel } ?: throw IOException("Socket not connected")
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    active.write(buffer)
                }
            }
        }
    }

    override fun close() {
        var active: SocketChannel? = null
        var pending: SocketChannel? = null
        var lostRegistration: AutoCloseable? = null
        synchronized(channelLock) {
            closed = true
            active = channel
            pending = connectingChannel
            lostRegistration = networkLostRegistration
            channel = null
            connectingChannel = null
            networkLostRegistration = null
        }
        runCatching { lostRegistration?.close() }
        runCatching { pending?.close() }
        if (active !== pending) {
            runCatching { active?.close() }
        }
    }

    private fun resolveCandidates(binding: TcpConnectBinding?): List<InetAddress> {
        val raw = binding?.resolveAll() ?: InetAddress.getAllByName(host)
        if (raw.isEmpty()) throw UnknownHostException(host)
        return raw.sortedBy { if (it is Inet4Address) 0 else 1 }
    }

    private fun remainingConnectMillis(deadline: ComparableTimeMark?, lastError: IOException?): Int {
        if (deadline == null) return 0
        val remaining = deadline - timeSource.markNow()
        if (remaining <= Duration.ZERO) {
            throw lastError ?: SocketTimeoutException("Connect timed out")
        }
        return remaining.inWholeMilliseconds.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }

    private fun connectCandidate(
        address: InetAddress,
        timeoutMillis: Int,
        binding: TcpConnectBinding?,
    ): SocketChannel {
        val opened = SocketChannel.open()
        synchronized(channelLock) {
            if (closed) {
                runCatching { opened.close() }
                throw IOException("Socket closed")
            }
            connectingChannel = opened
        }
        return try {
            opened.setOption(StandardSocketOptions.TCP_NODELAY, true)
            opened.setOption(StandardSocketOptions.SO_KEEPALIVE, true)
            val socket = opened.socket()
            binding?.bindSocket(socket)
            socket.connect(InetSocketAddress(address, port), timeoutMillis)
            opened
        } catch (cancelled: CancellationException) {
            runCatching { opened.close() }
            throw cancelled
        } catch (error: IOException) {
            runCatching { opened.close() }
            throw error
        } finally {
            synchronized(channelLock) {
                if (connectingChannel === opened) {
                    connectingChannel = null
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend inline fun <T> runCancellableIo(closeOnFailure: Boolean, crossinline block: () -> T): T {
        val callerContext = currentCoroutineContext()
        var succeeded = false
        return try {
            coroutineScope {
                val closeOnCancel = AtomicBoolean(true)
                val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (closeOnCancel.get()) close()
                    }
                }
                try {
                    runInterruptible(ioDispatcher) { block() }.also { succeeded = true }
                } finally {
                    closeOnCancel.set(false)
                    canceller.cancel()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            callerContext.ensureActive()
            throw error
        } finally {
            if (closeOnFailure && !succeeded) close()
        }
    }

    private companion object {
        const val READ_BUFFER_SIZE = 65536
    }
}
