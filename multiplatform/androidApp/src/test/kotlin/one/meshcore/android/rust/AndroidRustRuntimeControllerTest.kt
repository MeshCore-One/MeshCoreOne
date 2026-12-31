package one.meshcore.android.rust

import android.content.ContextWrapper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.connection.BleMac
import one.meshcore.connection.CompanionAssociateResult
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.RadioEndpoint
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.model.Uuid
import one.meshcore.remotenode.NodePasswordLoadOutcome
import one.meshcore.remotenode.NodePasswordScope
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.bridge.RustEngineBridge
import one.meshcore.rust.bridge.SystemRustBridgeClock
import one.meshcore.rust.ffi.toFfiPublicKey
import one.meshcore.rust.ffi.toFfiRadioId
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.generationOrNull
import one.meshcore.rust.stores.toFfiEndpoint
import one.meshcore.transport.WakefulScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.LoginPasswordPersistence
import uniffi.mc1_app.LoginPasswordSource
import uniffi.mc1_app.PairingOutcome
import uniffi.mc1_app.PushEvent
import uniffi.mc1_ffi.FfiDeviceQuery
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiRemoteLoginTarget
import uniffi.mc1_ffi.FfiSessionAction
import uniffi.mc1_ffi.diagnosticsLogSnapshot
import uniffi.mc1_ffi.initLogging
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration

class AndroidRustRuntimeControllerTest {
    @Test
    fun lifecycleSignalLoopSurvivesDiskFullAndProcessesSubsequentForegroundSignal() = runBlocking {
        val signals = Channel<Boolean>(Channel.UNLIMITED)
        val backgroundFailed = CompletableDeferred<Unit>()
        val foregroundHandled = CompletableDeferred<Unit>()
        val backgroundCalls = AtomicInteger(0)
        val foregroundCalls = AtomicInteger(0)
        val loopJob = launch(Dispatchers.Default) {
            runLifecycleSignalLoop(
                signals = signals,
                onForeground = {
                    foregroundCalls.incrementAndGet()
                    foregroundHandled.complete(Unit)
                },
                onBackground = {
                    backgroundCalls.incrementAndGet()
                    backgroundFailed.complete(Unit)
                    throw FfiException.DiskFull()
                },
            )
        }
        try {
            signals.send(false)
            withTimeout(TIMEOUT_MS) { backgroundFailed.await() }
            assertEquals(1, backgroundCalls.get())
            assertEquals(0, foregroundCalls.get())

            signals.send(true)
            withTimeout(TIMEOUT_MS) { foregroundHandled.await() }
            assertEquals(1, foregroundCalls.get())
            assertTrue("lifecycle loop must remain active after DiskFull", loopJob.isActive)
        } finally {
            signals.close()
            loopJob.cancel()
        }
    }

    @Test
    fun removeCompanionPairingDisassociatesBeforeRemovedAndDefersOnFailure() = runBlocking {
        initLogging()

        val order = CopyOnWriteArrayList<String>()
        runPairingEraseScenario(
            prefix = "mc1-pairing-ok-",
            nodeName = "BleRadio",
            registryFactory = { host ->
                FakeCompanionDeviceRegistry { handle ->
                    val stillPresent = runBlocking {
                        host.runBlockingIo { rt ->
                            rt.fetchDevices().any { it.publicKey.contentEquals(DEVICE_PK) }
                        }
                    }
                    assertTrue("Device must still exist when disassociate runs", stillPresent)
                    order += "disassociate:$handle"
                }
            },
            onOutcome = { order += "notified:$it" },
        ) { host, radioId, outcome, _ ->
            assertEquals(PairingOutcome.REMOVED, outcome)
            assertEquals(listOf("disassociate:$BLE_HANDLE", "notified:REMOVED"), order.toList())
            assertNull(host.runBlockingIo { it.fetchDevice(FfiDeviceQuery.ByRadioId(radioId.toFfiRadioId())) })
        }

        runPairingEraseScenario(
            prefix = "mc1-pairing-fail-",
            nodeName = "BleRadioFail",
            registryFactory = {
                FakeCompanionDeviceRegistry { handle -> throw SecurityException("CDM unavailable for $handle") }
            },
            expectDeferred = true,
        ) { _, radioId, outcome, deferred ->
            assertEquals(PairingOutcome.FAILED, outcome)
            assertEquals(radioId, checkNotNull(deferred).radioId.toMc1Uuid())
        }

        runPairingEraseScenario(
            prefix = "mc1-pairing-null-registry-",
            nodeName = "BleRadioNoRegistry",
            registryFactory = { null },
            expectDeferred = true,
        ) { host, radioId, outcome, deferred ->
            assertEquals(PairingOutcome.FAILED, outcome)
            assertEquals(radioId, checkNotNull(deferred).radioId.toMc1Uuid())
            assertNotNull(host.runBlockingIo { it.fetchDevice(FfiDeviceQuery.ByRadioId(radioId.toFfiRadioId())) })
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun saturatedReadAndWriteDispatchersDoNotDeadlockFfiSecretStoreCallbacks() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-secret-deadlock-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val readDispatcher = Dispatchers.IO.limitedParallelism(2)
        val writeDispatcher = Dispatchers.IO
        val passwordStore = RecordingPasswordStore()
        val host = RustRuntimeHost.open(
            dbDir = File(tmp, "db").absolutePath,
            stagingDir = File(tmp, "staging").absolutePath,
            ioDispatcher = readDispatcher,
            writeDispatcher = writeDispatcher,
            clock = SystemRustBridgeClock(),
            passwordStore = passwordStore,
        )
        val bridge = RustEngineBridge(
            host = host,
            wakefulScheduler = WakefulScheduler.CoroutineDelay,
            clock = SystemRustBridgeClock(),
            ioDispatcher = Dispatchers.IO,
            scope = scope,
        )
        val readSlotsSaturated = CountDownLatch(2)
        val releaseReadSlots = CountDownLatch(1)
        val readHolders = List(2) {
            launch(Dispatchers.Default) {
                host.runBlockingIo {
                    readSlotsSaturated.countDown()
                    releaseReadSlots.await(5, TimeUnit.SECONDS)
                }
            }
        }
        var writeStorm: List<Job> = emptyList()
        try {
            assertTrue(readSlotsSaturated.await(5, TimeUnit.SECONDS))
            val remotePk = ByteArray(32) { 0x7A }
            bridge.attachLink(
                link = TestMeshLink(publicKey = DEVICE_PK, nodeName = "DeadlockFree", defaultRemoteKey = remotePk),
                endpoint = BLE_ENDPOINT,
            )
            withTimeout(TIMEOUT_MS) {
                bridge.connectionState.first { it is EngineConnectionState.Ready }
            }

            writeStorm = List(8) {
                launch(Dispatchers.Default) {
                    repeat(5) {
                        host.runBlockingWrite { rt -> rt.tick(host.currentClock()) }
                    }
                }
            }

            val loginSave = withTimeout(TIMEOUT_MS) {
                host.runAsyncOp { rt, clock ->
                    rt.loginRemote(
                        target = FfiRemoteLoginTarget.Node(
                            publicKey = remotePk.toFfiPublicKey(),
                            role = 2u,
                            name = "Repeater7A",
                            password = LoginPasswordSource.Explicit("s3cr3t".encodeToByteArray()),
                            passwordPersistence = LoginPasswordPersistence.StoreOrDelete(remember = true),
                            requireAdmin = true,
                            isBackground = false,
                            useFloodOverride = false,
                        ),
                        onFloodRetry = null,
                        clock = clock,
                    )
                }
            }
            withTimeout(TIMEOUT_MS) {
                while (passwordStore.saveCalls.get() < 1) delay(5)
            }
            assertTrue(passwordStore.saveCalls.get() >= 1)

            withTimeout(TIMEOUT_MS) {
                host.runAsyncOp { rt, clock ->
                    rt.loginRemote(
                        target = FfiRemoteLoginTarget.Node(
                            publicKey = remotePk.toFfiPublicKey(),
                            role = 2u,
                            name = "Repeater7A",
                            password = LoginPasswordSource.StoredRequired,
                            passwordPersistence = LoginPasswordPersistence.PreserveStored,
                            requireAdmin = true,
                            isBackground = false,
                            useFloodOverride = false,
                        ),
                        onFloodRetry = null,
                        clock = clock,
                    )
                }
            }
            assertTrue(passwordStore.loadCalls.get() >= 1)

            withTimeout(TIMEOUT_MS) {
                host.dispatch(FfiSessionAction.RemoveRemoteAdminTarget(loginSave.id))
            }
            withTimeout(TIMEOUT_MS) {
                while (passwordStore.deleteCalls.get() < 1) delay(5)
            }
            assertTrue(passwordStore.deleteCalls.get() >= 1)
        } finally {
            releaseReadSlots.countDown()
            readHolders.joinAll()
            writeStorm.joinAll()
            bridge.close()
            host.close()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun saveSecretPropagatesDeviceLockedAndIoErrorAndClearRingWipesLogs() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-secret-err-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val passwordStore = RecordingPasswordStore()
        val host = RustRuntimeHost.open(
            dbDir = File(tmp, "db").absolutePath,
            stagingDir = File(tmp, "staging").absolutePath,
            ioDispatcher = Dispatchers.IO,
            writeDispatcher = Dispatchers.IO,
            clock = SystemRustBridgeClock(),
            passwordStore = passwordStore,
        )
        val bridge = RustEngineBridge(
            host = host,
            wakefulScheduler = WakefulScheduler.CoroutineDelay,
            clock = SystemRustBridgeClock(),
            ioDispatcher = Dispatchers.IO,
            scope = scope,
        )
        try {
            host.clearDiagnosticsLogRing()
            val remotePk = ByteArray(32) { 0x7B }
            bridge.attachLink(
                link = TestMeshLink(publicKey = DEVICE_PK, nodeName = "ErrorProp", defaultRemoteKey = remotePk),
                endpoint = BLE_ENDPOINT,
            )
            withTimeout(TIMEOUT_MS) {
                bridge.connectionState.first { it is EngineConnectionState.Ready }
            }

            passwordStore.nextSaveError = RemoteNodeError.DeviceLocked
            withTimeout(TIMEOUT_MS) {
                host.runAsyncOp { rt, clock ->
                    rt.loginRemote(
                        target = FfiRemoteLoginTarget.Node(
                            publicKey = remotePk.toFfiPublicKey(),
                            role = 2u,
                            name = "Repeater7B",
                            password = LoginPasswordSource.Explicit("pw".encodeToByteArray()),
                            passwordPersistence = LoginPasswordPersistence.StoreOrDelete(remember = true),
                            requireAdmin = true,
                            isBackground = false,
                            useFloodOverride = false,
                        ),
                        onFloodRetry = null,
                        clock = clock,
                    )
                }
            }
            withTimeout(TIMEOUT_MS) {
                while (passwordStore.saveCalls.get() < 1) delay(5)
            }
            assertFalse(passwordStore.hasPassword(NodePasswordScope.REMOTE_ADMIN, remotePk))
            assertFalse(diagnosticsLogSnapshot().any { it.contains("failed to flush secret op") })

            bridge.appWillEnterForeground()
            withTimeout(TIMEOUT_MS) {
                while (!passwordStore.hasPassword(NodePasswordScope.REMOTE_ADMIN, remotePk)) delay(5)
            }

            passwordStore.nextSaveError = IOException("disk full")
            withTimeout(TIMEOUT_MS) {
                host.runAsyncOp { rt, clock ->
                    rt.loginRemote(
                        target = FfiRemoteLoginTarget.Node(
                            publicKey = remotePk.toFfiPublicKey(),
                            role = 2u,
                            name = "Repeater7B",
                            password = LoginPasswordSource.Explicit("pw".encodeToByteArray()),
                            passwordPersistence = LoginPasswordPersistence.StoreOrDelete(remember = true),
                            requireAdmin = true,
                            isBackground = false,
                            useFloodOverride = false,
                        ),
                        onFloodRetry = null,
                        clock = clock,
                    )
                }
            }
            withTimeout(TIMEOUT_MS) {
                while (diagnosticsLogSnapshot().none { it.contains("disk full") }) delay(5)
            }
            assertTrue(diagnosticsLogSnapshot().any { it.contains("disk full") })

            host.clearDiagnosticsLogRing()
            assertTrue(diagnosticsLogSnapshot().isEmpty())
        } finally {
            bridge.close()
            host.close()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun hostCloseDoesNotDeadlockAndEventDispatcherNeverParksAfterBridgeClose() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-host-close-deadlock-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val host = RustRuntimeHost.open(
            dbDir = File(tmp, "db").absolutePath,
            stagingDir = File(tmp, "staging").absolutePath,
            ioDispatcher = Dispatchers.IO,
            writeDispatcher = Dispatchers.IO,
            clock = SystemRustBridgeClock(),
        )
        val bridge = RustEngineBridge(
            host = host,
            wakefulScheduler = WakefulScheduler.CoroutineDelay,
            clock = SystemRustBridgeClock(),
            ioDispatcher = Dispatchers.IO,
            scope = scope,
        )
        try {
            bridge.attachLink(
                link = TestMeshLink(publicKey = DEVICE_PK, nodeName = "ShutdownNoDeadlock"),
                endpoint = BLE_ENDPOINT,
            )
            withTimeout(TIMEOUT_MS) {
                bridge.connectionState.first { it is EngineConnectionState.Ready }
            }

            bridge.close()

            val ffiEndpoint = BLE_ENDPOINT.toFfiEndpoint()
            val probeGen = host.runBlockingWrite { rt ->
                rt.transportConnected(
                    ffiEndpoint,
                    null,
                    host.nowMonotonicMs(),
                    host.nowUnixSecs(),
                )
            }
            withTimeout(TIMEOUT_MS) {
                while ((host.connectionState.value.generationOrNull ?: 0uL) < probeGen) delay(5)
            }

            var lastGen = probeGen
            repeat(300) {
                lastGen = host.runBlockingWrite { rt ->
                    rt.transportConnected(
                        ffiEndpoint,
                        null,
                        host.nowMonotonicMs(),
                        host.nowUnixSecs(),
                    )
                }
            }
            assertTrue(lastGen >= probeGen + 300uL)
            withTimeout(TIMEOUT_MS) {
                while ((host.connectionState.value.generationOrNull ?: 0uL) < lastGen) delay(5)
            }
            assertEquals(lastGen, host.connectionState.value.generationOrNull)

            withTimeout(TIMEOUT_MS) {
                withContext(Dispatchers.IO) { host.close() }
            }
        } finally {
            bridge.close()
            host.close()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun closeRacingStartAsyncClosesWakefulSchedulerWithoutLeakAndAwaitsTeardown() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-ctrl-close-race-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wakefulClosed = AtomicInteger(0)
        val portsEntered = CountDownLatch(1)
        val releasePorts = CountDownLatch(1)
        val fakeWakeful = object : WakefulScheduler, Closeable {
            override suspend fun awaitDelay(duration: Duration) = delay(duration)
            override fun close() {
                wakefulClosed.incrementAndGet()
            }
        }
        val fakePorts = Proxy.newProxyInstance(
            HostTransportCapabilities::class.java.classLoader,
            arrayOf(HostTransportCapabilities::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getWakefulScheduler" -> fakeWakeful
                "getWakeLockGuard", "getCompanionDeviceRegistry" -> null
                else -> error("Unexpected HostTransportCapabilities call: ${method.name}")
            }
        } as HostTransportCapabilities
        val fakeContext = object : ContextWrapper(null) {
            override fun getNoBackupFilesDir(): File = tmp
        }
        val controller = AndroidRustRuntimeController(
            appContext = fakeContext,
            appScope = scope,
            ioDispatcher = Dispatchers.IO,
            passwordStore = lazy { RecordingPasswordStore() },
            transportPorts = lazy {
                portsEntered.countDown()
                releasePorts.await(5, TimeUnit.SECONDS)
                fakePorts
            },
        )
        try {
            controller.startAsync()
            assertTrue(
                "Positive witness: startAsync must enter transportPorts lazy",
                portsEntered.await(5, TimeUnit.SECONDS),
            )

            val closeJob = launch(Dispatchers.Default) { controller.closeAndJoin() }
            delay(25)
            releasePorts.countDown()

            withTimeout(TIMEOUT_MS) { closeJob.join() }
            assertEquals("wakefulScheduler must be closed exactly once", 1, wakefulClosed.get())
            assertNull(controller.hostOrNull)
            assertNull(controller.bridgeOrNull)
        } finally {
            releasePorts.countDown()
            controller.closeAndJoin()
            scope.cancel()
            tmp.deleteRecursively()
        }
    }

    private suspend fun runPairingEraseScenario(
        prefix: String,
        nodeName: String,
        registryFactory: (RustRuntimeHost) -> CompanionDeviceRegistry?,
        expectDeferred: Boolean = false,
        onOutcome: (PairingOutcome) -> Unit = {},
        verify: suspend (RustRuntimeHost, Uuid, PairingOutcome, PushEvent.RadioEraseDeferred?) -> Unit,
    ) {
        TestRustRuntime(prefix).use { runtime ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val outcomeDone = CompletableDeferred<PairingOutcome>()
            val registry = registryFactory(runtime.host)
            val bridge = RustEngineBridge(
                host = runtime.host,
                wakefulScheduler = WakefulScheduler.CoroutineDelay,
                clock = SystemRustBridgeClock(),
                ioDispatcher = Dispatchers.IO,
                scope = scope,
                onRemovePairing = { radioId, bluetoothAddress ->
                    val outcome = removeCompanionPairingAndNotify(runtime.host, radioId, bluetoothAddress, registry)
                    onOutcome(outcome)
                    outcomeDone.complete(outcome)
                },
            )
            try {
                bridge.attachLink(
                    link = TestMeshLink(publicKey = DEVICE_PK, nodeName = nodeName),
                    endpoint = BLE_ENDPOINT,
                )
                val ready = withTimeout(TIMEOUT_MS) {
                    bridge.connectionState.first { it is EngineConnectionState.Ready } as EngineConnectionState.Ready
                }
                val radioId = ready.radioId.toMc1Uuid()
                checkNotNull(
                    runtime.host.runBlockingIo { it.fetchDevice(FfiDeviceQuery.ByRadioId(radioId.toFfiRadioId())) },
                )
                val deferredEvent = CompletableDeferred<PushEvent.RadioEraseDeferred>()
                val waiter = if (expectDeferred) {
                    scope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                        val ev = runtime.host.events.first { it is PushEvent.RadioEraseDeferred }
                        deferredEvent.complete(ev as PushEvent.RadioEraseDeferred)
                    }
                } else {
                    null
                }
                try {
                    runtime.host.dispatch(
                        FfiSessionAction.BeginRadioErase(
                            radioId = radioId.toFfiRadioId(),
                            isFactoryReset = false,
                        ),
                    )
                    val outcome = withTimeout(TIMEOUT_MS) { outcomeDone.await() }
                    val deferred = if (expectDeferred) withTimeout(TIMEOUT_MS) { deferredEvent.await() } else null
                    verify(runtime.host, radioId, outcome, deferred)
                } finally {
                    waiter?.cancel()
                }
            } finally {
                bridge.close()
                scope.cancel()
            }
        }
    }

    private companion object {
        const val BLE_HANDLE = "AA:BB:CC:DD:EE:FF"
        val BLE_ENDPOINT = RadioEndpoint.Ble(BleMac.parse(BLE_HANDLE))
        const val TIMEOUT_MS = 5_000L
        val DEVICE_PK = ByteArray(32) { 0x42 }
    }
}

private class FakeCompanionDeviceRegistry(private val onDisassociate: (String) -> Unit) : CompanionDeviceRegistry {
    override val isAvailable: Boolean = true
    override fun associations(): List<CompanionAssociation> = emptyList()
    override suspend fun associate(): CompanionAssociateResult = CompanionAssociateResult.Cancelled
    override fun disassociate(handle: String) = onDisassociate(handle)
}

private class RecordingPasswordStore : NodePasswordStore {
    private val map = ConcurrentHashMap<Pair<NodePasswordScope, String>, String>()
    val loadCalls = AtomicInteger(0)
    val saveCalls = AtomicInteger(0)
    val deleteCalls = AtomicInteger(0)

    @Volatile
    var nextSaveError: Throwable? = null

    private fun key(scope: NodePasswordScope, pk: ByteArray): Pair<NodePasswordScope, String> =
        scope to pk.joinToString("") { "%02x".format(it) }

    override suspend fun storePassword(scope: NodePasswordScope, publicKey: ByteArray, password: String) {
        saveCalls.incrementAndGet()
        nextSaveError?.let {
            nextSaveError = null
            throw it
        }
        map[key(scope, publicKey)] = password
    }

    override suspend fun retrievePasswordOutcome(
        scope: NodePasswordScope,
        publicKey: ByteArray,
    ): NodePasswordLoadOutcome {
        loadCalls.incrementAndGet()
        return map[key(scope, publicKey)]?.let(NodePasswordLoadOutcome::Found) ?: NodePasswordLoadOutcome.NotFound
    }

    override suspend fun deletePassword(scope: NodePasswordScope, publicKey: ByteArray) {
        deleteCalls.incrementAndGet()
        map.remove(key(scope, publicKey))
    }

    override suspend fun hasPassword(scope: NodePasswordScope, publicKey: ByteArray): Boolean =
        map.containsKey(key(scope, publicKey))
}
