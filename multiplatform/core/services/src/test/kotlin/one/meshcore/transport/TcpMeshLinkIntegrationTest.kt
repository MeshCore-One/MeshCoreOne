package one.meshcore.transport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

class TcpMeshLinkIntegrationTest {
    @Test
    fun fullFrameRoundTripOverLocalhost() = runBlocking {
        val server = ServerSocket(0)
        val port = server.localPort
        val serverReceived = LinkedBlockingQueue<ByteArray>()

        val releaseServer = CountDownLatch(1)
        val serverThread = thread {
            server.accept().use { conn ->
                conn.tcpNoDelay = true
                val input = conn.getInputStream()
                val header = readExactly(input, HEADER_SIZE) ?: return@use
                val length = (header[1].toInt() and 0xFF) or ((header[2].toInt() and 0xFF) shl 8)
                val payload = readExactly(input, length) ?: return@use
                serverReceived.put(payload)

                conn.getOutputStream().apply {
                    write(INBOUND_DELIMITER)
                    write(length and 0xFF)
                    write((length ushr 8) and 0xFF)
                    write(payload)
                    flush()
                }
                releaseServer.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }
        }

        val inboundFrames = LinkedBlockingQueue<ByteArray>()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val link = TcpMeshLink(
            host = "127.0.0.1",
            port = port,
            scope = scope,
            options = TcpMeshLink.Options(
                heartbeatInterval = 999.seconds,
                receiveWindow = 999.seconds,
            ),
        )
        link.setListener(object : MeshLinkListener {
            override fun onReceived(bytes: ByteArray) {
                inboundFrames.put(bytes)
            }

            override fun onDisconnected(reason: LinkDropReason) = Unit
        })

        val payload = byteArrayOf(0x01, 0x02, 0x03)
        try {
            link.connect()
            link.writeFrame(payload)

            val delivered = serverReceived.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertNotNull(delivered, "server should receive the framed outbound payload")
            assertContentEquals(payload, delivered)

            val echoed = inboundFrames.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertNotNull(echoed, "the decoder should deliver the echoed inbound frame")
            assertContentEquals(payload, echoed)
        } finally {
            releaseServer.countDown()
            link.disconnect()
            scope.cancel()
            serverThread.interrupt()
            serverThread.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
            server.close()
        }
    }

    @Test
    fun readCancellationUnblocksPromptlyOverRealSocket() = runBlocking {
        val server = ServerSocket(0)
        val port = server.localPort
        val accepted = CompletableDeferred<Unit>()
        val releaseServer = CountDownLatch(1)
        val serverThread = thread {
            runCatching {
                server.accept().use {
                    accepted.complete(Unit)
                    releaseServer.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
            }
        }

        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val link = TcpMeshLink(
            host = "127.0.0.1",
            port = port,
            scope = scope,
            options = TcpMeshLink.Options(
                heartbeatInterval = 999.seconds,
                receiveWindow = 999.seconds,
            ),
        )
        try {
            link.connect()
            accepted.await()
            delay(READ_PARK_WAIT_MILLIS)
            val elapsed = measureTime {
                withTimeout(UNBLOCK_LIMIT_MILLIS) {
                    link.disconnect()
                }
            }
            assertTrue(elapsed < UNBLOCK_LIMIT_MILLIS.milliseconds, "read cancellation took $elapsed")
        } finally {
            releaseServer.countDown()
            link.disconnect()
            scope.cancel()
            serverThread.interrupt()
            serverThread.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
            server.close()
        }
    }

    @Test
    fun writeTimeoutTearsDownStalledSocket() = runBlocking {
        val server = ServerSocket(0).apply { receiveBufferSize = SMALL_SOCKET_BUFFER_BYTES }
        val port = server.localPort
        val releaseServer = CountDownLatch(1)
        val serverThread = thread {
            runCatching {
                server.accept().use { conn ->
                    conn.receiveBufferSize = SMALL_SOCKET_BUFFER_BYTES
                    releaseServer.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
            }
        }

        val drops = LinkedBlockingQueue<LinkDropReason>()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val link = TcpMeshLink(
            host = "127.0.0.1",
            port = port,
            scope = scope,
            options = TcpMeshLink.Options(
                writeTimeout = STALLED_WRITE_TIMEOUT_MILLIS.milliseconds,
                heartbeatInterval = 999.seconds,
                receiveWindow = 999.seconds,
            ),
        )
        link.setListener(object : MeshLinkListener {
            override fun onReceived(bytes: ByteArray) = Unit

            override fun onDisconnected(reason: LinkDropReason) {
                drops.put(reason)
            }
        })

        try {
            link.connect()
            val chunk = ByteArray(FILL_CHUNK_BYTES) { 0x5A }
            repeat(MAX_FILL_CHUNKS) {
                if (drops.isNotEmpty()) return@repeat
                scope.launch { link.writeFrame(chunk) }
            }
            val reason = drops.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals(LinkDropReason.CONNECTION_LOST, reason)
        } finally {
            releaseServer.countDown()
            link.disconnect()
            scope.cancel()
            serverThread.interrupt()
            serverThread.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
            server.close()
        }
    }

    @Test
    fun infiniteConnectTimeoutAndPreCancelledConnectWorkWithoutOverflow() = runBlocking<Unit> {
        val server = ServerSocket(0)
        val port = server.localPort
        val releaseServer = CountDownLatch(1)
        val serverThread = thread {
            runCatching {
                server.accept().use {
                    releaseServer.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
            }
        }

        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val link = TcpMeshLink(
            host = "127.0.0.1",
            port = port,
            scope = scope,
            options = TcpMeshLink.Options(
                connectTimeout = Duration.INFINITE,
                heartbeatInterval = 999.seconds,
                receiveWindow = 999.seconds,
            ),
        )
        try {
            link.connect()
            assertTrue(link.isConnected)
        } finally {
            releaseServer.countDown()
            link.disconnect()
            scope.cancel()
            serverThread.interrupt()
            serverThread.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
            server.close()
        }

        val cancelledScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val cancelLink = TcpMeshLink(
            host = "127.0.0.1",
            port = port,
            scope = cancelledScope,
            options = TcpMeshLink.Options(connectTimeout = Duration.INFINITE),
        )
        try {
            val job = cancelledScope.async {
                coroutineContext.cancel()
                cancelLink.connect()
            }
            assertFailsWith<CancellationException> { job.await() }
        } finally {
            cancelLink.disconnect()
            cancelledScope.cancel()
        }
    }

    @Test
    fun loopbackSocketEnablesSoKeepAliveAndPropagatesBoundNetworkLoss() = runBlocking {
        val server = ServerSocket(0)
        val port = server.localPort
        val releaseServer = CountDownLatch(1)
        val serverThread = thread {
            runCatching {
                server.accept().use {
                    releaseServer.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
            }
        }
        val keepAliveObserved = AtomicBoolean(false)
        val tcpNoDelayObserved = AtomicBoolean(false)
        val onLostRef = AtomicReference<(() -> Unit)?>(null)
        val binder = TcpSocketNetworkBinder {
            object : TcpConnectBinding {
                override fun resolveAll(): Array<InetAddress>? = null

                override fun bindSocket(socket: Socket) {
                    keepAliveObserved.set(socket.keepAlive)
                    tcpNoDelayObserved.set(socket.tcpNoDelay)
                }

                override fun observeBoundNetworkLost(onLost: () -> Unit): AutoCloseable {
                    onLostRef.set(onLost)
                    return AutoCloseable { onLostRef.compareAndSet(onLost, null) }
                }
            }
        }

        val drops = LinkedBlockingQueue<LinkDropReason>()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val link = TcpMeshLink(
            host = "127.0.0.1",
            port = port,
            scope = scope,
            options = TcpMeshLink.Options(
                networkBinder = binder,
                heartbeatInterval = 999.seconds,
                receiveWindow = 999.seconds,
            ),
        )
        link.setListener(object : MeshLinkListener {
            override fun onReceived(bytes: ByteArray) = Unit

            override fun onDisconnected(reason: LinkDropReason) {
                drops.put(reason)
            }
        })
        try {
            link.connect()
            assertTrue(tcpNoDelayObserved.get(), "TCP_NODELAY must be enabled on TcpMeshLink")
            assertTrue(keepAliveObserved.get(), "SO_KEEPALIVE must be enabled on TcpMeshLink")
            val lostTrigger = assertNotNull(onLostRef.get(), "Positive witness: network-lost callback registered")

            lostTrigger.invoke()
            val reason = drops.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals(LinkDropReason.CONNECTION_LOST, reason)
            assertFalse(link.isConnected)
        } finally {
            releaseServer.countDown()
            link.disconnect()
            scope.cancel()
            serverThread.interrupt()
            serverThread.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
            server.close()
        }
    }

    private companion object {
        const val TIMEOUT_SECONDS = 5L
        const val MILLIS_PER_SECOND = 1000L
        const val READ_PARK_WAIT_MILLIS = 100L
        const val UNBLOCK_LIMIT_MILLIS = 1500L
        const val STALLED_WRITE_TIMEOUT_MILLIS = 150L
        const val SMALL_SOCKET_BUFFER_BYTES = 4096
        const val HEADER_SIZE = 3
        const val INBOUND_DELIMITER = 0x3E
        const val FILL_CHUNK_BYTES = 176
        const val MAX_FILL_CHUNKS = 512

        fun readExactly(input: InputStream, count: Int): ByteArray? {
            val buffer = ByteArray(count)
            var read = 0
            while (read < count) {
                val n = input.read(buffer, read, count - read)
                if (n < 0) return null
                read += n
            }
            return buffer
        }
    }
}
