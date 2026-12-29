package one.meshcore.rust.bridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.ConnectionMethod
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.meshLinkFactory
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.rust.HandshakeBehavior
import one.meshcore.rust.RustIdentityKeyGenerator
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.generationOrNull
import one.meshcore.rust.withFloodRetryObserver
import one.meshcore.testing.testContactDto
import one.meshcore.transport.BondLostException
import one.meshcore.transport.CharacteristicNotFoundException
import one.meshcore.transport.FrameTooLargeException
import one.meshcore.transport.LinkDropReason
import one.meshcore.transport.MeshLink
import one.meshcore.transport.MeshLinkConnectException
import one.meshcore.transport.MeshLinkListener
import one.meshcore.transport.NotificationsNotEnabledException
import one.meshcore.transport.TcpMeshLink
import one.meshcore.transport.WakefulScheduler
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.LoginPasswordPersistence
import uniffi.mc1_app.LoginPasswordSource
import uniffi.mc1_app.PushEvent
import uniffi.mc1_ffi.EngineStoreMutation
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiRadioWrite
import uniffi.mc1_ffi.FfiRemoteLoginTarget
import uniffi.mc1_ffi.PureStoreMutation
import uniffi.mc1_ffi.initLogging
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private class FakeBridgeClock(initialMono: Long = 1_000L, private val unixSecs: UInt = 1_700_000_000u) :
    RustBridgeClock {
    private val mono = AtomicLong(initialMono)

    override fun monotonicMs(): ULong = mono.addAndGet(5L).toULong()

    fun advanceMs(deltaMs: Long) {
        mono.addAndGet(deltaMs.coerceAtLeast(0L))
    }

    override fun unixSeconds(): UInt = unixSecs
}

private class RecordingWakefulScheduler(private val fakeClock: FakeBridgeClock? = null) : WakefulScheduler {
    val scheduledCount = AtomicInteger(0)

    override suspend fun awaitDelay(duration: Duration) {
        scheduledCount.incrementAndGet()
        kotlinx.coroutines.delay(duration.coerceAtMost(Duration.parse("50ms")))
        fakeClock?.advanceMs(duration.inWholeMilliseconds)
    }
}

private fun readExactly(input: InputStream, count: Int): ByteArray? {
    val buf = ByteArray(count)
    var offset = 0
    while (offset < count) {
        val read = input.read(buf, offset, count - offset)
        if (read < 0) return null
        offset += read
    }
    return buf
}

private const val TCP_FRAME_HEADER_SIZE = 3
private const val TCP_INBOUND_DELIMITER = 0x3E

private fun readTcpFrame(input: InputStream): ByteArray? {
    val header = readExactly(input, TCP_FRAME_HEADER_SIZE) ?: return null
    val length = (header[1].toInt() and 0xFF) or ((header[2].toInt() and 0xFF) shl 8)
    return readExactly(input, length)
}

class RustEngineBridgeTest {
    @Test
    fun bridgeDrivesHandshakeBatteryCommandSecretBrokerLockAndDisconnect() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-rust-bridge-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dbDir = File(tmp, "db").absolutePath
        val stagingDir = File(tmp, "staging").absolutePath
        val passwords = InMemoryNodePasswordStore()
        val clock = FakeBridgeClock()
        val host = RustRuntimeHost.open(dbDir, stagingDir, Dispatchers.IO, clock = clock, passwordStore = passwords)
        val scheduler = RecordingWakefulScheduler(clock)
        val bridge = RustEngineBridge(host, scheduler, clock, Dispatchers.IO, scope)

        val syncDone = CompletableDeferred<Unit>()
        val eventAudit = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            host.events.collect { ev ->
                if (ev is PushEvent.SyncCompleted) {
                    syncDone.complete(Unit)
                }
            }
        }
        try {
            val sysClock = SystemRustBridgeClock()
            val t0 = sysClock.monotonicMs()
            val t1 = sysClock.monotonicMs()
            assertTrue(t1 >= t0)

            val transportId = Uuid("10101010-1010-4010-8010-101010101010")
            val radioKey = ByteArray(32) { 0xCC.toByte() }
            val link = TestMeshLink(publicKey = radioKey, nodeName = "BridgeNode", emitDeliveryAck = true)

            val generation = bridge.attachLink(link, transportId, ConnectionMethod.Bluetooth(transportId, "BridgeNode"))
            assertTrue(generation >= 1UL)
            val ready = withTimeout(5_000L) {
                bridge.connectionState.first { it is EngineConnectionState.Ready } as EngineConnectionState.Ready
            }
            assertEquals(generation, ready.generation)
            withTimeout(5_000L) { syncDone.await() }

            val devices = host.runBlockingIo { it.fetchDevices() }
            assertEquals(1, devices.size)
            assertEquals("BridgeNode", devices[0].nodeName)

            val battInfo = withTimeout(5_000L) {
                host.runAsyncOp { rt, c -> rt.getBattery(c) }
            }
            assertEquals(4_050u.toUShort(), battInfo.levelMv)

            val repeaterKey = ByteArray(32) { 0x55 }
            passwords.storePassword(repeaterKey, "ops-secret")
            val loginJob = launch(Dispatchers.IO) {
                runCatching {
                    host.runAsyncOp { rt, c ->
                        rt.loginRemote(
                            FfiRemoteLoginTarget.Node(
                                publicKey = repeaterKey,
                                role = 2u,
                                name = "Ridge",
                                password = LoginPasswordSource.StoredRequired,
                                passwordPersistence = LoginPasswordPersistence.PreserveStored,
                                requireAdmin = true,
                                isBackground = false,
                                useFloodOverride = false,
                            ),
                            null,
                            c,
                        )
                    }
                }
            }
            withTimeout(5_000L) {
                while (link.sentFrames.none { it.isNotEmpty() && (it[0].toInt() and 0xFF) == 0x1A }) {
                    kotlinx.coroutines.delay(10L)
                }
            }
            assertTrue(scheduler.scheduledCount.get() >= 1)

            val checkpoint = bridge.prepareForBackground(500u)
            assertEquals(0L, checkpoint.busy)

            bridge.disconnectRequested()
            loginJob.join()
            withTimeout(5_000L) {
                bridge.connectionState.first { it is EngineConnectionState.Disconnected }
            }
            assertEquals(1, link.disconnectCount.get())
        } finally {
            eventAudit.cancel()
            bridge.close()
            host.close()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun realTcpMeshLinkLoopbackSurvivesZeroizationAndHighEventBurst() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-rust-tcp-bridge-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val radioKey = ByteArray(32) { 0xDD.toByte() }
        val unixSecs = 1_700_000_000u
        val server = ServerSocket(0)
        val port = server.localPort
        val serverStopped = AtomicBoolean(false)
        val serverSawZeroCommand = AtomicBoolean(false)
        val serverCmds = CopyOnWriteArrayList<Int>()

        val serverThread = thread(isDaemon = true) {
            try {
                server.accept().use { conn ->
                    conn.tcpNoDelay = true
                    val input = conn.getInputStream()
                    val output = conn.getOutputStream()
                    val serverLink = TestMeshLink(
                        publicKey = radioKey,
                        nodeName = "TcpNode",
                        unixSecs = unixSecs,
                        emitDeliveryAck = true,
                    )
                    serverLink.setListener(
                        object : MeshLinkListener {
                            override fun onReceived(bytes: ByteArray) {
                                synchronized(output) {
                                    output.write(TCP_INBOUND_DELIMITER)
                                    output.write(bytes.size and 0xFF)
                                    output.write((bytes.size ushr 8) and 0xFF)
                                    output.write(bytes)
                                    output.flush()
                                }
                            }

                            override fun onDisconnected(reason: LinkDropReason) = Unit
                        },
                    )
                    runBlocking { serverLink.connect() }
                    while (!serverStopped.get()) {
                        val payload = readTcpFrame(input) ?: break
                        if (payload.isNotEmpty()) {
                            serverCmds.add(payload[0].toInt() and 0xFF)
                        }
                        if (payload.isNotEmpty() && payload.all { it == 0.toByte() }) {
                            serverSawZeroCommand.set(true)
                        }
                        runBlocking { serverLink.writeFrame(payload) }
                    }
                }
            } catch (_: Exception) {
            }
        }

        val clock = SystemRustBridgeClock()
        val host = RustRuntimeHost.open(
            dbDir = File(tmp, "db").absolutePath,
            stagingDir = File(tmp, "staging").absolutePath,
            ioDispatcher = Dispatchers.IO,
            clock = clock,
        )
        val bridge = RustEngineBridge(
            host = host,
            wakefulScheduler = WakefulScheduler.CoroutineDelay,
            clock = clock,
            ioDispatcher = Dispatchers.IO,
            scope = scope,
        )
        val syncDone = CompletableDeferred<Unit>()
        val syncWatcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            host.events.first { it is PushEvent.SyncCompleted }
            syncDone.complete(Unit)
        }
        try {
            val link = TcpMeshLink(
                host = "127.0.0.1",
                port = port,
                scope = scope,
                options = TcpMeshLink.Options(
                    heartbeatInterval = 999.seconds,
                    receiveWindow = 999.seconds,
                ),
            )
            val transportId = Uuid("20202020-2020-4020-8020-202020202020")
            val generation = bridge.attachLink(link, transportId, ConnectionMethod.WiFi("127.0.0.1", port, "TcpNode"))
            assertTrue(generation >= 1UL)

            val reachedReady = kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                bridge.connectionState.first { it is EngineConnectionState.Ready }
                syncDone.await()
                true
            }
            assertTrue(
                reachedReady == true,
                "Expected Ready+SyncCompleted, state=${bridge.connectionState.value}, cmds=$serverCmds",
            )
            assertFalse(serverSawZeroCommand.get(), "Zeroized bytes must never be transmitted over TcpMeshLink")

            repeat(300) { i ->
                host.runBlockingIo { rt ->
                    rt.applyPureStoreMutation(PureStoreMutation.ClearDebugLogEntries)
                }
            }
            val battInfo = withTimeout(5_000L) {
                host.runAsyncOp { rt, c -> rt.getBattery(c) }
            }
            assertEquals(4_050u.toUShort(), battInfo.levelMv)

            bridge.close()
            withTimeout(5_000L) {
                while (link.isConnected) kotlinx.coroutines.delay(5)
            }
            assertFalse(link.isConnected)
        } finally {
            syncWatcher.cancel()
            serverStopped.set(true)
            runCatching { server.close() }
            serverThread.join(2_000L)
            bridge.close()
            host.close()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun rustConnectionManagerReachesReadyFromDisconnectedAndTearsDownFailedLink() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-rust-cm-wifi-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dbDir = File(tmp, "db").absolutePath
        val stagingDir = File(tmp, "staging").absolutePath
        val clock = FakeBridgeClock()
        val host = RustRuntimeHost.open(dbDir, stagingDir, Dispatchers.IO, clock = clock)
        val bridge = RustEngineBridge(
            host = host,
            wakefulScheduler = RecordingWakefulScheduler(clock),
            clock = clock,
            ioDispatcher = Dispatchers.IO,
            scope = scope,
        )
        val radioPk = ByteArray(32) { 0x77 }
        val healthyLink = TestMeshLink(publicKey = radioPk, nodeName = "WifiRustNode", emitDeliveryAck = true)
        val droppingLink = TestMeshLink(handshakeBehavior = HandshakeBehavior.DropOnFirstWrite())
        val stallBehavior = HandshakeBehavior.Stall()
        val stallingLink = TestMeshLink(handshakeBehavior = stallBehavior)
        var nextLink: MeshLink = healthyLink
        val manager = AndroidRadioTransport(
            scope = scope,
            links = meshLinkFactory(
                ble = { error("unexpected BLE connect") },
                wifi = { _, _, _ -> nextLink },
            ),
            nowEpochSeconds = { clock.unixSeconds().toDouble() },
            rustHostProvider = { host },
            rustBridgeProvider = { bridge },
        )
        try {
            val initialState = host.connectionState.value
            assertIs<EngineConnectionState.Disconnected>(initialState)
            assertEquals(null, initialState.generation)
            manager.connectWifi("127.0.0.1", 5000)
            assertIs<RadioConnectionState.Ready>(manager.state.value)
            val readyGen = checkNotNull(host.connectionState.value.generationOrNull)
            assertIs<EngineConnectionState.Ready>(host.connectionState.value)
            val liveServices = checkNotNull(manager.services)
            liveServices.host.applyRadioWrite(FfiRadioWrite.SendAdvertisement(flood = true))
            assertTrue(healthyLink.sentFrames.any { it.isNotEmpty() && it[0] == 0x07.toByte() })

            manager.disconnect()
            assertFalse(healthyLink.isConnected)
            val disconnectedAfterExplicit = withTimeout(5_000L) {
                host.connectionState.first {
                    it is EngineConnectionState.Disconnected && it.generation == readyGen
                } as EngineConnectionState.Disconnected
            }
            assertEquals(readyGen, disconnectedAfterExplicit.generation)

            nextLink = droppingLink
            assertFailsWith<MeshLinkConnectException> {
                manager.connectWifi("127.0.0.1", 5000)
            }
            assertIs<RadioConnectionState.Disconnected>(manager.state.value)
            assertFalse(droppingLink.isConnected)
            val disconnectedAfterDrop = withTimeout(5_000L) {
                host.connectionState.first {
                    val gen = (it as? EngineConnectionState.Disconnected)?.generation
                    gen != null && gen > readyGen
                } as EngineConnectionState.Disconnected
            }
            val droppedGen = disconnectedAfterDrop.generation
            assertTrue(droppedGen != null && droppedGen > readyGen)

            assertFailsWith<FfiException.NotFound> {
                host.applyEngineMutation(
                    EngineStoreMutation.AddKnownRegion(
                        radioId = ByteArray(16) { 0x5A },
                        region = "MissingRadioRegion",
                    ),
                )
            }

            nextLink = stallingLink
            val connectJob = launch(Dispatchers.IO) {
                manager.connectWifi("127.0.0.1", 5000)
            }
            withTimeout(5_000L) { stallBehavior.firstFrameSent.await() }
            connectJob.cancelAndJoin()
            assertIs<RadioConnectionState.Disconnected>(manager.state.value)
            assertFalse(stallingLink.isConnected)
            assertEquals(1, stallingLink.disconnectCount.get())
        } finally {
            runCatching { manager.disconnect() }
            bridge.close()
            host.close()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun bridgeCloseDisconnectsActiveLinkEvenWhenScopeIsAlreadyCancelled() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-bridge-close-cancelled").toFile()
        val dbDir = File(tmp, "db").apply { mkdirs() }
        val stagingDir = File(tmp, "staging").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = FakeBridgeClock()
        val host = RustRuntimeHost.open(
            dbDir = dbDir.absolutePath,
            stagingDir = stagingDir.absolutePath,
            ioDispatcher = Dispatchers.IO,
            clock = clock,
        )
        val disconnected = CompletableDeferred<Unit>()
        val connected = AtomicBoolean(false)
        val link = object : MeshLink {
            override val isConnected: Boolean get() = connected.get()

            override fun setListener(listener: MeshLinkListener?) = Unit

            override suspend fun connect() {
                connected.set(true)
            }

            override suspend fun disconnect() {
                connected.set(false)
                disconnected.complete(Unit)
            }

            override suspend fun writeFrame(bytes: ByteArray): Boolean = true
        }
        val bridge = RustEngineBridge(
            host = host,
            wakefulScheduler = WakefulScheduler.CoroutineDelay,
            clock = clock,
            ioDispatcher = Dispatchers.IO,
            scope = scope,
        )
        try {
            bridge.attachLink(link, Uuid.random(), ConnectionMethod.WiFi("127.0.0.1", 5000, null))
            scope.cancel()
            bridge.close()
            withTimeout(5_000L) { disconnected.await() }
        } finally {
            host.close()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun executeOpDeliversProgressBeforeCompletionAndCancelSendsCancelEngineOp() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-rust-cancel-op-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dbDir = File(tmp, "db").absolutePath
        val stagingDir = File(tmp, "staging").absolutePath
        val passwords = InMemoryNodePasswordStore()
        val clock = FakeBridgeClock()
        val host = RustRuntimeHost.open(dbDir, stagingDir, Dispatchers.IO, clock = clock, passwordStore = passwords)
        val scheduler = RecordingWakefulScheduler(clock)
        val bridge = RustEngineBridge(
            host = host,
            wakefulScheduler = scheduler,
            clock = clock,
            ioDispatcher = Dispatchers.IO,
            scope = scope,
        )
        val radioPk = ByteArray(32) { 0x61 }
        val repPk = ByteArray(32) { 0x62 }
        val devId = Uuid.random()
        val loginFrameSeen = CompletableDeferred<Unit>()
        lateinit var link: TestMeshLink
        try {
            link = TestMeshLink(
                publicKey = radioPk,
                nodeName = "CancelHost",
                firmwareVersion = 14,
                maxChannels = 4,
                batteryMillivolts = 4_000,
                initialContacts = listOf(
                    testContactDto(
                        id = Uuid.random(),
                        radioID = devId,
                        publicKey = repPk,
                        name = "Rep62",
                        typeRawValue = ContactType.REPEATER.raw,
                        outPathLength = 0,
                        lastAdvertTimestamp = 1_700_000_010,
                        lastModified = 1_700_000_010,
                    ),
                ),
            ).apply {
                commandInterceptor = { cmd, _ ->
                    if (cmd == TestMeshLink.CMD_SEND_LOGIN) {
                        loginFrameSeen.complete(Unit)
                        listOf(TestMeshLink.sentFrame(byteArrayOf(0x31, 0x32, 0x33, 0x34), 4_000u))
                    } else {
                        null
                    }
                }
            }
            bridge.attachLink(link, devId, ConnectionMethod.Bluetooth(devId, "CancelHost"))
            withTimeout(5_000L) {
                bridge.connectionState.first { it is EngineConnectionState.Ready }
            }

            val floodRetryCount = AtomicInteger(0)
            val job = launch {
                withFloodRetryObserver({ floodRetryCount.incrementAndGet() }) { observer ->
                    host.runAsyncOp { rt, c ->
                        rt.loginRemote(
                            FfiRemoteLoginTarget.Node(
                                publicKey = repPk,
                                role = 2u,
                                name = "Rep62",
                                password = LoginPasswordSource.Explicit("pw".encodeToByteArray()),
                                passwordPersistence = LoginPasswordPersistence.PreserveStored,
                                requireAdmin = true,
                                isBackground = false,
                                useFloodOverride = false,
                            ),
                            observer,
                            c,
                        )
                    }
                }
            }
            withTimeout(5_000L) {
                loginFrameSeen.await()
            }
            assertTrue(host.hasActiveOps)
            job.cancelAndJoin()
            assertFalse(host.hasActiveOps)
            val followUpBatt = withTimeout(5_000L) { host.execOp { rt, c -> rt.getBattery(c) } }
            assertEquals(4_000, followUpBatt.levelMv.toInt())

            bridge.close()
        } finally {
            bridge.close()
            host.close()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun doubleCloseDoesNotCancelAndShutdownAwaitsInFlightDisconnect() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-rust-bridge-close-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dbDir = File(tmp, "db").absolutePath
        val stagingDir = File(tmp, "staging").absolutePath
        val passwords = InMemoryNodePasswordStore()
        val clock = FakeBridgeClock()
        val host = RustRuntimeHost.open(dbDir, stagingDir, Dispatchers.IO, clock = clock, passwordStore = passwords)
        val scheduler = RecordingWakefulScheduler(clock)
        val bridge = RustEngineBridge(host, scheduler, clock, Dispatchers.IO, scope)

        val disconnectEntered = CompletableDeferred<Unit>()
        val allowDisconnectFinish = CompletableDeferred<Unit>()
        val disconnectFinished = AtomicBoolean(false)
        val disconnectCancelled = AtomicBoolean(false)
        val link = object : MeshLink {
            private val connected = AtomicBoolean(false)
            override val isConnected: Boolean get() = connected.get()
            override fun setListener(listener: MeshLinkListener?) = Unit
            override suspend fun connect() {
                connected.set(true)
            }
            override suspend fun disconnect() {
                disconnectEntered.complete(Unit)
                try {
                    allowDisconnectFinish.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    disconnectCancelled.set(true)
                    throw e
                }
                connected.set(false)
                disconnectFinished.set(true)
            }
            override suspend fun writeFrame(bytes: ByteArray): Boolean = true
        }
        try {
            bridge.attachLink(
                link,
                Uuid("20202020-2020-4020-8020-202020202020"),
                ConnectionMethod.Bluetooth(Uuid("20202020-2020-4020-8020-202020202020"), "CloseNode"),
            )
            bridge.close()
            withTimeout(5_000L) { disconnectEntered.await() }

            bridge.close()
            kotlinx.coroutines.delay(50L)
            assertTrue(!disconnectFinished.get(), "disconnect must stay in-flight until unblocked")
            assertTrue(!disconnectCancelled.get(), "second close must not cancel in-flight disconnect")

            allowDisconnectFinish.complete(Unit)
            withTimeout(5_000L) {
                while (!disconnectFinished.get()) kotlinx.coroutines.delay(5)
            }
            assertTrue(disconnectFinished.get())
            assertTrue(!disconnectCancelled.get())
        } finally {
            allowDisconnectFinish.complete(Unit)
            bridge.close()
            host.close()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun bridgeReportsFrameTooLargeAsLinkRejectedBeforeSubmitWithoutDroppingLink() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-rust-frame-too-large-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val clock = FakeBridgeClock()
        val host = RustRuntimeHost.open(
            dbDir = File(tmp, "db").absolutePath,
            stagingDir = File(tmp, "staging").absolutePath,
            ioDispatcher = Dispatchers.IO,
            clock = clock,
        )
        val bridge = RustEngineBridge(
            host = host,
            wakefulScheduler = WakefulScheduler.CoroutineDelay,
            clock = clock,
            ioDispatcher = Dispatchers.IO,
            scope = scope,
        )
        val radioKey = ByteArray(32) { 0x99.toByte() }
        val innerLink = TestMeshLink(publicKey = radioKey, nodeName = "MtuNode", emitDeliveryAck = true)
        val rejectOnce = AtomicBoolean(false)
        val rejectedCount = AtomicInteger(0)
        val mtuLink = object : MeshLink by innerLink {
            override suspend fun writeFrame(bytes: ByteArray): Boolean {
                if (bytes.firstOrNull() == 0x14.toByte() && rejectOnce.compareAndSet(true, false)) {
                    rejectedCount.incrementAndGet()
                    throw FrameTooLargeException(bytes.size, 173)
                }
                return innerLink.writeFrame(bytes)
            }
        }
        try {
            val transportId = Uuid("40404040-4040-4040-8040-404040404040")
            bridge.attachLink(mtuLink, transportId, ConnectionMethod.Bluetooth(transportId, "MtuNode"))
            withTimeout(5_000L) {
                bridge.connectionState.first { it is EngineConnectionState.Ready }
            }

            rejectOnce.set(true)
            assertFailsWith<FfiException.Op> {
                withTimeout(5_000L) {
                    host.runAsyncOp { rt, c -> rt.getBattery(c) }
                }
            }
            assertEquals(1, rejectedCount.get(), "Pre-condition witness: FrameTooLargeException fired")
            assertEquals(0, innerLink.disconnectCount.get(), "Oversized write must not disconnect link")
            assertTrue(mtuLink.isConnected)

            val batt = withTimeout(5_000L) {
                host.runAsyncOp { rt, c -> rt.getBattery(c) }
            }
            assertEquals(4_050u.toUShort(), batt.levelMv)
            assertEquals(0, innerLink.disconnectCount.get())
        } finally {
            bridge.close()
            host.close()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun postConnectRustDisconnectedStateTransitionsReadyConnectionManagerOutOfReady() = runBlocking {
        initLogging()
        val runtime = TestRustRuntime("conn-rust-post-disconnect-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val radioKey = ByteArray(32) { 0x44 }
        val wifiDials = AtomicInteger(0)
        val reconnectGate = CompletableDeferred<Unit>()
        try {
            val manager = AndroidRadioTransport(
                scope = scope,
                links = meshLinkFactory(
                    ble = {
                        TestMeshLink(publicKey = radioKey, nodeName = "DisconnectNode", emitDeliveryAck = true)
                    },
                    wifi = { _, _, _ ->
                        TestMeshLink(
                            publicKey = radioKey,
                            nodeName = "DisconnectNode",
                            emitDeliveryAck = true,
                            connectGate = if (wifiDials.incrementAndGet() > 1) reconnectGate else null,
                        )
                    },
                ),
                nowEpochSeconds = { 1_700_000_000.0 },
                rustHostProvider = runtime.hostProvider,
                rustBridgeProvider = runtime.bridgeProvider,
            )
            manager.connectWifi("192.168.4.1", 5000)
            assertIs<RadioConnectionState.Ready>(manager.state.value)
            val liveGen = assertNotNull(runtime.host.connectionState.value.generationOrNull)

            runtime.host.runBlockingWrite { rt ->
                rt.transportDisconnected(liveGen, runtime.host.currentClock())
            }

            withTimeout(5_000L) {
                manager.state.first { it !is RadioConnectionState.Ready }
            }
            assertFalse(manager.state.value is RadioConnectionState.Ready)
        } finally {
            reconnectGate.cancel()
            scope.cancel()
            runtime.close()
        }
    }

    @Test
    fun runCancellableOnAndVanityKeygenCancelImmediatelyOnCoroutineCancellation(): Unit = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-rust-cancel-").toFile()
        val host = RustRuntimeHost.open(
            File(tmp, "db").absolutePath,
            File(tmp, "staging").absolutePath,
            Dispatchers.IO,
        )
        try {
            val entered = CountDownLatch(1)
            val observedCancel = AtomicBoolean(false)
            val cancellableJob = launch(Dispatchers.Default) {
                host.runCancellableOn(Dispatchers.IO) { _, cancel ->
                    entered.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!cancel.isCancelled() && System.nanoTime() < deadline) {
                        Thread.sleep(1)
                    }
                    if (cancel.isCancelled()) {
                        observedCancel.set(true)
                        throw FfiException.Cancelled()
                    }
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            withTimeout(2_000L) { cancellableJob.cancelAndJoin() }
            assertTrue(observedCancel.get(), "FfiCancelToken must flip while blocking FFI call is active")
            assertTrue(cancellableJob.isCancelled)

            var cancelledKeygen = false
            for (prefix in listOf("cafe", "beef", "d00d")) {
                val keygenJob = launch(Dispatchers.Default) {
                    RustIdentityKeyGenerator.generateIdentity(prefix)
                }
                kotlinx.coroutines.delay(5L)
                withTimeout(2_000L) { keygenJob.cancelAndJoin() }
                if (keygenJob.isCancelled) {
                    cancelledKeygen = true
                    break
                }
            }
            assertTrue(cancelledKeygen, "RustIdentityKeyGenerator must cancel promptly on coroutine cancellation")
        } finally {
            host.close()
            tmp.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun prepareForBackgroundBypassesCappedHostDispatcherAndWriteMutex(): Unit = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-rust-bypass-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val clock = FakeBridgeClock()
        val twoLaneDispatcher = Dispatchers.IO.limitedParallelism(2)
        val host = RustRuntimeHost.open(
            File(tmp, "db").absolutePath,
            File(tmp, "staging").absolutePath,
            twoLaneDispatcher,
            clock = clock,
        )
        val bridge = RustEngineBridge(
            host = host,
            wakefulScheduler = RecordingWakefulScheduler(clock),
            clock = clock,
            ioDispatcher = Dispatchers.IO,
            scope = scope,
        )
        val lanesBusy = CountDownLatch(2)
        val releaseLanes = CountDownLatch(1)
        val writeBlocker = launch(Dispatchers.Default) {
            host.runBlockingWrite {
                lanesBusy.countDown()
                releaseLanes.await(5, TimeUnit.SECONDS)
            }
        }
        val readBlocker = launch(Dispatchers.Default) {
            host.runBlockingIo {
                lanesBusy.countDown()
                releaseLanes.await(5, TimeUnit.SECONDS)
            }
        }
        try {
            assertTrue(lanesBusy.await(5, TimeUnit.SECONDS))
            withTimeout(2_000L) {
                bridge.prepareForBackground(checkpointBudgetMs = 50u)
            }
        } finally {
            releaseLanes.countDown()
            writeBlocker.join()
            readBlocker.join()
            bridge.close()
            host.close()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun outboundAndInboundWorkerLoopsSurviveCheckedIoAndTransientFaults() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-bridge-faults-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val warnings = CopyOnWriteArrayList<String>()
        val clock = FakeBridgeClock()
        val host = RustRuntimeHost.open(
            dbDir = File(tmp, "db").absolutePath,
            stagingDir = File(tmp, "staging").absolutePath,
            ioDispatcher = Dispatchers.IO,
            clock = clock,
        )
        val bridge = RustEngineBridge(
            host = host,
            wakefulScheduler = RecordingWakefulScheduler(clock),
            clock = clock,
            ioDispatcher = Dispatchers.IO,
            scope = scope,
            onWarning = warnings::add,
        )
        try {
            val ioFaultThrown = AtomicInteger(0)
            val innerLink = TestMeshLink(publicKey = ByteArray(32) { 0x61 }, nodeName = "FaultRadio")
            val faultyLink = object : MeshLink by innerLink {
                override suspend fun writeFrame(bytes: ByteArray): Boolean {
                    val cmd = bytes.firstOrNull()?.toInt()?.and(0xFF)
                    if (cmd == 0x14 && ioFaultThrown.incrementAndGet() == 1) {
                        throw IOException("simulated TCP write reset")
                    }
                    return innerLink.writeFrame(bytes)
                }
            }
            val transportId = Uuid.random()
            val gen1 = bridge.attachLink(faultyLink, transportId, ConnectionMethod.WiFi("127.0.0.1", 5000, "Fault"))
            withTimeout(5_000L) {
                host.connectionState.first { it is EngineConnectionState.Ready && it.generation == gen1 }
            }

            assertFailsWith<Exception> {
                withTimeout(5_000L) { host.execOp { rt, c -> rt.getBattery(c) } }
            }
            assertEquals(1, ioFaultThrown.get(), "Positive witness: IOException fault must fire")
            assertTrue(
                warnings.any { it.contains("IOException") },
                "Positive witness: IOException must be logged, got $warnings",
            )
            val battery = withTimeout(5_000L) { host.execOp { rt, c -> rt.getBattery(c) } }
            assertEquals(4_050u.toUShort(), battery.levelMv)

            val inboundFaultFired = AtomicBoolean(false)
            bridge.onLinkDropped = { _, _ ->
                if (inboundFaultFired.compareAndSet(false, true)) {
                    throw IllegalStateException("simulated inbound observer fault")
                }
            }
            innerLink.drop(LinkDropReason.CONNECTION_LOST)
            withTimeout(5_000L) {
                host.connectionState.first { it is EngineConnectionState.Disconnected }
            }
            assertTrue(inboundFaultFired.get(), "Positive witness: inbound fault must fire")
            withTimeout(5_000L) {
                while (warnings.none { it.contains("inbound step failed") }) kotlinx.coroutines.delay(5)
            }

            val link2 = TestMeshLink(publicKey = ByteArray(32) { 0x61 }, nodeName = "FaultRadio")
            val gen2 = bridge.attachLink(link2, transportId, ConnectionMethod.WiFi("127.0.0.1", 5000, "Fault"))
            withTimeout(5_000L) {
                host.connectionState.first { it is EngineConnectionState.Ready && it.generation == gen2 }
            }
            val recoveredBattery = withTimeout(5_000L) { host.execOp { rt, c -> rt.getBattery(c) } }
            assertEquals(4_050u.toUShort(), recoveredBattery.levelMv)
        } finally {
            bridge.close()
            host.close()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun cancellingAttachLinkAfterGenerationCompletedReportsTransportDisconnected(): Unit = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-bridge-cancel-attach-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val clock = FakeBridgeClock()
        val disconnectedSawGen = AtomicBoolean(false)
        val host = RustRuntimeHost.open(
            dbDir = File(tmp, "db").absolutePath,
            stagingDir = File(tmp, "staging").absolutePath,
            ioDispatcher = Dispatchers.IO,
            writeDispatcher = Dispatchers.IO,
            clock = clock,
        )
        val bridge = RustEngineBridge(
            host = host,
            wakefulScheduler = RecordingWakefulScheduler(clock),
            clock = clock,
            ioDispatcher = Dispatchers.IO,
            scope = scope,
        )
        val disconnectWatcher = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            host.events.collect { ev ->
                if (ev is PushEvent.ConnectionStateChanged &&
                    ev.v1 is EngineConnectionState.Disconnected &&
                    (ev.v1 as EngineConnectionState.Disconnected).generation != null
                ) {
                    disconnectedSawGen.set(true)
                }
            }
        }
        try {
            val link1 = TestMeshLink(publicKey = ByteArray(32) { 0x62 }, nodeName = "CancelAttach")
            val transportId = Uuid.random()
            var cancelTarget: kotlinx.coroutines.Job? = null
            val resumeDispatchCount = AtomicInteger(0)
            val cancelOnResumeDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: kotlinx.coroutines.Runnable) {
                    if (resumeDispatchCount.incrementAndGet() == 2) {
                        cancelTarget?.let { job ->
                            cancelTarget = null
                            job.cancel()
                        }
                    }
                    Dispatchers.IO.dispatch(context, block)
                }
            }
            val attachJob = launch(cancelOnResumeDispatcher, start = CoroutineStart.LAZY) {
                bridge.attachLink(link1, transportId, ConnectionMethod.WiFi("127.0.0.1", 5000, "CancelAttach"))
            }
            cancelTarget = attachJob
            attachJob.start()
            attachJob.join()
            assertTrue(resumeDispatchCount.get() >= 2, "Positive witness: resume dispatch after transportConnected ran")
            assertTrue(
                attachJob.isCancelled,
                "Positive witness: attachLink must cancel right after generation completes",
            )

            withTimeout(5_000L) {
                while (!disconnectedSawGen.get() ||
                    host.connectionState.value !is EngineConnectionState.Disconnected
                ) {
                    kotlinx.coroutines.delay(5)
                }
            }

            val link2 = TestMeshLink(publicKey = ByteArray(32) { 0x62 }, nodeName = "CancelAttach")
            val gen2 = bridge.attachLink(link2, transportId, ConnectionMethod.WiFi("127.0.0.1", 5000, "CancelAttach"))
            withTimeout(5_000L) {
                host.connectionState.first { it is EngineConnectionState.Ready && it.generation == gen2 }
            }
        } finally {
            disconnectWatcher.cancel()
            bridge.close()
            host.close()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun attachLinkDisconnectsImmediatelyOnMissingCharacteristicOrNotifications() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-rust-bridge-no-hold-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val clock = FakeBridgeClock()
        val host = RustRuntimeHost.open(
            dbDir = File(tmp, "db").absolutePath,
            stagingDir = File(tmp, "staging").absolutePath,
            ioDispatcher = Dispatchers.IO,
            writeDispatcher = Dispatchers.IO,
            clock = clock,
        )
        val bridge = RustEngineBridge(
            host = host,
            wakefulScheduler = RecordingWakefulScheduler(clock),
            clock = clock,
            ioDispatcher = Dispatchers.IO,
            scope = scope,
        )
        try {
            val transportId = Uuid.random()
            val failures = listOf(
                CharacteristicNotFoundException(),
                NotificationsNotEnabledException(),
            )
            for (failure in failures) {
                val disconnectCount = AtomicInteger(0)
                val failingLink = object : MeshLink {
                    override fun setListener(listener: MeshLinkListener?) = Unit

                    override suspend fun connect() = throw failure

                    override suspend fun disconnect() {
                        disconnectCount.incrementAndGet()
                    }

                    override suspend fun writeFrame(bytes: ByteArray): Boolean = false
                }
                val thrown = assertFailsWith<Exception> {
                    bridge.attachLink(
                        link = failingLink,
                        transportId = transportId,
                        connectionMethod = ConnectionMethod.Bluetooth(transportId, "AA:BB:CC:DD:EE:01"),
                    )
                }
                assertEquals(failure::class, thrown::class)
                assertEquals(
                    1,
                    disconnectCount.get(),
                    "attachLink must always disconnect immediately on ${failure::class.simpleName}",
                )
            }
        } finally {
            bridge.close()
            host.close()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun explicitDisconnectRequestedRacingInboundDropDoesNotInvokeOnLinkDropped() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-rust-drop-race-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val clock = FakeBridgeClock()
        val host = RustRuntimeHost.open(
            dbDir = File(tmp, "db").absolutePath,
            stagingDir = File(tmp, "staging").absolutePath,
            ioDispatcher = Dispatchers.IO,
            writeDispatcher = Dispatchers.IO,
            clock = clock,
        )
        val bridge = RustEngineBridge(
            host = host,
            wakefulScheduler = RecordingWakefulScheduler(clock),
            clock = clock,
            ioDispatcher = Dispatchers.IO,
            scope = scope,
        )
        val droppedEvents = CopyOnWriteArrayList<Pair<LinkDropReason, ULong>>()
        val firstDropReceived = CompletableDeferred<Unit>()
        bridge.onLinkDropped = { reason, generation ->
            droppedEvents.add(reason to generation)
            firstDropReceived.complete(Unit)
        }
        try {
            val radioPk = ByteArray(32) { 0x65 }
            val transportId = Uuid.random()
            val method = ConnectionMethod.WiFi("127.0.0.1", 5000, "DropRace")

            val link1 = TestMeshLink(publicKey = radioPk, nodeName = "DropRace")
            val gen1 = bridge.attachLink(link1, transportId, method)
            withTimeout(5_000L) {
                host.connectionState.first { it is EngineConnectionState.Ready && it.generation == gen1 }
            }
            link1.drop(LinkDropReason.CONNECTION_LOST)
            withTimeout(5_000L) {
                firstDropReceived.await()
                host.connectionState.first { it is EngineConnectionState.Disconnected }
            }
            assertEquals(listOf(LinkDropReason.CONNECTION_LOST to gen1), droppedEvents.toList())

            val racingInner = TestMeshLink(publicKey = radioPk, nodeName = "DropRace")
            val capturedListener = AtomicReference<MeshLinkListener?>(null)
            val staleDropInjected = AtomicInteger(0)
            val racingLink = object : MeshLink by racingInner {
                override fun setListener(listener: MeshLinkListener?) {
                    if (listener != null) capturedListener.set(listener)
                    racingInner.setListener(listener)
                }

                override suspend fun disconnect() {
                    racingInner.disconnect()
                    capturedListener.get()?.onDisconnected(LinkDropReason.CONNECTION_LOST)
                    staleDropInjected.incrementAndGet()
                }
            }
            val gen2 = bridge.attachLink(racingLink, transportId, method)
            withTimeout(5_000L) {
                host.connectionState.first { it is EngineConnectionState.Ready && it.generation == gen2 }
            }

            bridge.disconnectRequested()
            capturedListener.get()?.onDisconnected(LinkDropReason.CONNECTION_LOST)
            staleDropInjected.incrementAndGet()
            assertEquals(2, staleDropInjected.get())

            val link3 = TestMeshLink(publicKey = radioPk, nodeName = "DropRace")
            val gen3 = bridge.attachLink(link3, transportId, method)
            withTimeout(5_000L) {
                host.connectionState.first { it is EngineConnectionState.Ready && it.generation == gen3 }
            }
            assertEquals(listOf(LinkDropReason.CONNECTION_LOST to gen1), droppedEvents.toList())
        } finally {
            bridge.close()
            host.close()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun attachLinkDropDuringConnectFiresSingleDisconnectWithoutOnLinkDropped(): Unit = runBlocking {
        initLogging()
        TestRustRuntime("mc1-rust-attach-drop-").use { rt ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val clock = FakeBridgeClock()
            val bridge = RustEngineBridge(
                host = rt.host,
                wakefulScheduler = RecordingWakefulScheduler(clock),
                clock = clock,
                ioDispatcher = Dispatchers.IO,
                scope = scope,
            )
            val onLinkDroppedCount = AtomicInteger(0)
            bridge.onLinkDropped = { _, _ -> onLinkDroppedCount.incrementAndGet() }
            val disconnectedGens = CopyOnWriteArrayList<ULong>()
            val eventWatcher = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                rt.host.events.collect { ev ->
                    val state = (ev as? PushEvent.ConnectionStateChanged)?.v1 as? EngineConnectionState.Disconnected
                    state?.generation?.let(disconnectedGens::add)
                }
            }
            try {
                val transportId = Uuid.random()
                val method = ConnectionMethod.WiFi("127.0.0.1", 5000, "DropMidConnect")
                fun linkDroppingOnConnect(reason: LinkDropReason, witness: AtomicBoolean): MeshLink =
                    object : MeshLink {
                        private val listenerRef = AtomicReference<MeshLinkListener?>(null)
                        private val connected = AtomicBoolean(false)
                        override val isConnected: Boolean get() = connected.get()
                        override fun setListener(listener: MeshLinkListener?) = listenerRef.set(listener)
                        override suspend fun connect() {
                            connected.set(true)
                            witness.set(true)
                            connected.set(false)
                            listenerRef.get()?.onDisconnected(reason)
                        }
                        override suspend fun disconnect() {
                            connected.set(false)
                        }
                        override suspend fun writeFrame(bytes: ByteArray): Boolean = false
                    }

                val dropFired = AtomicBoolean(false)
                assertFailsWith<MeshLinkConnectException> {
                    bridge.attachLink(
                        linkDroppingOnConnect(LinkDropReason.CONNECTION_LOST, dropFired),
                        transportId,
                        method,
                    )
                }
                assertTrue(dropFired.get(), "Positive witness: link dropped during attachLink")

                val bondLostFired = AtomicBoolean(false)
                assertFailsWith<BondLostException> {
                    bridge.attachLink(
                        linkDroppingOnConnect(LinkDropReason.BOND_LOST, bondLostFired),
                        transportId,
                        method,
                    )
                }
                assertTrue(bondLostFired.get(), "Positive witness: bond lost during attachLink")

                val supersededFired = AtomicBoolean(false)
                val supersededOnConnectLink = object : MeshLink {
                    private val connected = AtomicBoolean(false)
                    override val isConnected: Boolean get() = connected.get()
                    override fun setListener(listener: MeshLinkListener?) = Unit
                    override suspend fun connect() {
                        connected.set(true)
                        supersededFired.set(true)
                        bridge.disconnectRequested()
                    }
                    override suspend fun disconnect() {
                        connected.set(false)
                    }
                    override suspend fun writeFrame(bytes: ByteArray): Boolean = false
                }
                assertFailsWith<CancellationException> {
                    bridge.attachLink(supersededOnConnectLink, transportId, method)
                }
                assertTrue(supersededFired.get(), "Positive witness: link superseded during attachLink")
                kotlinx.coroutines.delay(50)
                assertEquals(
                    0,
                    onLinkDroppedCount.get(),
                    "Drop-during-attach must not fire both connect exception and onLinkDropped",
                )
                assertTrue(
                    disconnectedGens.groupingBy { it }.eachCount().values.all { it <= 1 },
                    "transportDisconnected must fire at most once per generation: $disconnectedGens",
                )

                val healthy = TestMeshLink(publicKey = ByteArray(32) { 0x67 }, nodeName = "Recovered")
                val gen = bridge.attachLink(healthy, transportId, method)
                withTimeout(5_000L) {
                    rt.host.connectionState.first { it is EngineConnectionState.Ready && it.generation == gen }
                }
            } finally {
                eventWatcher.cancel()
                bridge.close()
                scope.cancel()
            }
        }
    }
}
