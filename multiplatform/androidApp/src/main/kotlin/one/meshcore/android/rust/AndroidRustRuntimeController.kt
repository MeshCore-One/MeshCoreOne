package one.meshcore.android.rust

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.DeviceSelectionFilter
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.backup.RustBackupCoordinator
import one.meshcore.rust.bridge.RustEngineBridge
import one.meshcore.rust.bridge.SystemRustBridgeClock
import one.meshcore.rust.stores.toDomain
import one.meshcore.rust.toMeshBridgeException
import one.meshcore.rustffi.toMc1Uuid
import uniffi.mc1_app.PairingOutcome
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiSessionAction
import uniffi.mc1_ffi.initLogging
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

private const val LOG_TAG = "AndroidRustRuntime"
private const val RUST_ROOT_DIR = "mc1-rust"
private const val RUST_DB_SUBDIR = "db"
private const val RUST_STAGING_SUBDIR = "staging"
private const val IO_EXECUTOR_PARALLELISM = 2
private const val BACKUP_EXECUTOR_PARALLELISM = 1
private const val MILLIS_PER_SECOND = 1_000

class AndroidRustRuntimeController(
    private val appContext: Context,
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val passwordStore: Lazy<NodePasswordStore>,
    private val transportPorts: Lazy<HostTransportCapabilities>,
) {
    // Leaves headroom inside mc1-store's 4-slot RO pool so UI queries never starve AppEngine.
    @OptIn(ExperimentalCoroutinesApi::class)
    val rustReadDispatcher: CoroutineDispatcher = ioDispatcher.limitedParallelism(IO_EXECUTOR_PARALLELISM)

    // Rust serializes worker calls internally; sharing the 2-slot read pool deadlocks FfiSecretStore.
    val rustWriteDispatcher: CoroutineDispatcher = ioDispatcher

    @OptIn(ExperimentalCoroutinesApi::class)
    val backupDispatcher: CoroutineDispatcher = ioDispatcher.limitedParallelism(BACKUP_EXECUTOR_PARALLELISM)

    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val wakefulClosed = AtomicBoolean(false)
    private val lifecycleMutex = Mutex()
    private val shutdownComplete = CompletableDeferred<Unit>()
    private var activeHost: RustRuntimeHost? = null
    private var activeBridge: RustEngineBridge? = null

    val stagingDir: File by lazy(LazyThreadSafetyMode.PUBLICATION) {
        File(File(appContext.noBackupFilesDir, RUST_ROOT_DIR), RUST_STAGING_SUBDIR)
    }

    @Volatile
    private var startupJob: Job? = null
    private val hostDeferred = CompletableDeferred<RustRuntimeHost>()
    private val bridgeDeferred = CompletableDeferred<RustEngineBridge>()
    private val backupDeferred = CompletableDeferred<RustBackupCoordinator>()
    private val lifecycleSignals = Channel<Boolean>(Channel.CONFLATED)
    private val lifecycleJob: Job = appScope.launch(ioDispatcher) {
        val bridge = try {
            bridgeDeferred.await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") _: Throwable) {
            return@launch
        }
        runLifecycleSignalLoop(
            signals = lifecycleSignals,
            onForeground = { offsetSecs -> bridge.appWillEnterForeground(utcOffsetSecs = offsetSecs) },
            onBackground = { bridge.prepareForBackground() },
        )
    }

    val hostOrNull: RustRuntimeHost?
        @OptIn(ExperimentalCoroutinesApi::class)
        get() = completedOrNull(hostDeferred)

    val bridgeOrNull: RustEngineBridge?
        @OptIn(ExperimentalCoroutinesApi::class)
        get() = completedOrNull(bridgeDeferred)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> completedOrNull(deferred: CompletableDeferred<T>): T? =
        if (deferred.isCompleted && !deferred.isCancelled && deferred.getCompletionExceptionOrNull() == null) {
            deferred.getCompleted()
        } else {
            null
        }

    suspend fun awaitHost(): RustRuntimeHost {
        ensureStarted()
        return hostDeferred.await()
    }

    suspend fun awaitBridge(): RustEngineBridge {
        ensureStarted()
        return bridgeDeferred.await()
    }

    suspend fun awaitBackupCoordinator(): RustBackupCoordinator {
        ensureStarted()
        return backupDeferred.await()
    }

    private fun ensureStarted() {
        if (!started.get() && !closed.get()) {
            startAsync()
        }
    }

    private fun closeWakefulOnce(wakeful: Closeable?) {
        if (wakeful != null && wakefulClosed.compareAndSet(false, true)) {
            wakeful.close()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun startAsync() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        val job = appScope.launch(backupDispatcher) {
            lifecycleMutex.withLock {
                if (closed.get()) return@withLock
                var openedHost: RustRuntimeHost? = null
                var openedBridge: RustEngineBridge? = null
                var openedWakeful: Closeable? = null
                try {
                    initLogging()
                    val root = File(appContext.noBackupFilesDir, RUST_ROOT_DIR)
                    val dbDir = File(root, RUST_DB_SUBDIR)

                    val wakeful = transportPorts.value.wakefulScheduler
                    openedWakeful = wakeful as? Closeable
                    val clock = SystemRustBridgeClock(wakeful)
                    val host = RustRuntimeHost.open(
                        dbDir = dbDir.absolutePath,
                        stagingDir = stagingDir.absolutePath,
                        ioDispatcher = rustReadDispatcher,
                        writeDispatcher = rustWriteDispatcher,
                        clock = clock,
                        passwordStore = passwordStore.value,
                    )
                    openedHost = host
                    val bridge = RustEngineBridge(
                        host = host,
                        wakefulScheduler = wakeful,
                        clock = clock,
                        ioDispatcher = ioDispatcher,
                        scope = appScope,
                        wakeLockGuard = transportPorts.value.wakeLockGuard,
                        onRemovePairing = { radioId, pairingId ->
                            removeCompanionPairingAndNotify(
                                host = host,
                                radioId = radioId,
                                pairingId = pairingId,
                                registry = transportPorts.value.companionDeviceRegistry,
                            )
                        },
                    )
                    openedBridge = bridge
                    if (closed.get()) {
                        bridge.close()
                        host.close()
                        closeWakefulOnce(openedWakeful)
                        return@withLock
                    }
                    val backupCoordinator = RustBackupCoordinator(
                        host = host,
                        backupDispatcher = backupDispatcher,
                        stagingDispatcher = ioDispatcher,
                    )
                    activeHost = host
                    activeBridge = bridge
                    hostDeferred.complete(host)
                    bridgeDeferred.complete(bridge)
                    backupDeferred.complete(backupCoordinator)
                    openedBridge = null
                    openedHost = null
                    openedWakeful = null
                    appScope.coroutineContext.job.invokeOnCompletion {
                        close()
                    }
                } catch (error: CancellationException) {
                    openedBridge?.close()
                    openedHost?.close()
                    closeWakefulOnce(openedWakeful)
                    lifecycleSignals.close()
                    hostDeferred.cancel(error)
                    bridgeDeferred.cancel(error)
                    backupDeferred.cancel(error)
                    throw error
                } catch (error: Throwable) {
                    openedBridge?.close()
                    openedHost?.close()
                    closeWakefulOnce(openedWakeful)
                    Log.e(LOG_TAG, "Rust runtime bootstrap failed", error)
                    lifecycleSignals.close()
                    hostDeferred.completeExceptionally(error)
                    bridgeDeferred.completeExceptionally(error)
                    backupDeferred.completeExceptionally(error)
                }
            }
        }
        startupJob = job
        if (closed.get()) {
            job.cancel()
        }
    }

    fun onEnterForeground() {
        lifecycleSignals.trySend(true)
    }

    fun onEnterBackground() {
        lifecycleSignals.trySend(false)
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        startupJob?.cancel()
        lifecycleSignals.close()
        lifecycleJob.cancel()
        val closedError = CancellationException("AndroidRustRuntimeController closed")
        hostDeferred.cancel(closedError)
        bridgeDeferred.cancel(closedError)
        backupDeferred.cancel(closedError)
        val teardownScope = CoroutineScope(SupervisorJob() + ioDispatcher)
        teardownScope.launch {
            try {
                lifecycleMutex.withLock {
                    val bridge = activeBridge
                    val host = activeHost
                    activeBridge = null
                    activeHost = null
                    val wakeful = if (transportPorts.isInitialized()) {
                        transportPorts.value.wakefulScheduler as? Closeable
                    } else {
                        null
                    }
                    bridge?.close()
                    host?.close()
                    closeWakefulOnce(wakeful)
                }
            } finally {
                teardownScope.cancel()
                shutdownComplete.complete(Unit)
            }
        }
    }

    suspend fun closeAndJoin() {
        close()
        shutdownComplete.await()
    }
}

internal suspend fun runLifecycleSignalLoop(
    signals: ReceiveChannel<Boolean>,
    onForeground: suspend (utcOffsetSecs: Int) -> Unit,
    onBackground: suspend () -> Unit,
) {
    for (enteringForeground in signals) {
        dispatchLifecycleSignal(enteringForeground, onForeground, onBackground)
    }
}

private suspend fun dispatchLifecycleSignal(
    enteringForeground: Boolean,
    onForeground: suspend (utcOffsetSecs: Int) -> Unit,
    onBackground: suspend () -> Unit,
) {
    try {
        if (enteringForeground) {
            val offsetSecs = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) /
                MILLIS_PER_SECOND
            onForeground(offsetSecs)
        } else {
            onBackground()
        }
    } catch (_: FfiException.Closed) {
    } catch (_: FfiException.InvalidState) {
    } catch (error: FfiException.BackgroundDrainTimeout) {
        Log.w(LOG_TAG, "Background drain timed out with ${error.activeReaders} active reader(s)")
    } catch (error: FfiException.Storage) {
        Log.w(LOG_TAG, "Background preparation timed out or failed: ${error.detail}")
    } catch (_: FfiException.DiskFull) {
        Log.w(LOG_TAG, "Background preparation failed: disk full")
    } catch (error: FfiException) {
        Log.w(LOG_TAG, "Lifecycle signal failed: ${error.toMeshBridgeException().detail}")
    }
}

@Suppress("TooGenericExceptionCaught")
internal suspend fun removeCompanionPairingAndNotify(
    host: RustRuntimeHost,
    radioId: ByteArray,
    pairingId: ByteArray,
    registry: CompanionDeviceRegistry?,
): PairingOutcome {
    val outcome = try {
        val targetDevice = host.runBlockingIo { runtime ->
            runtime.fetchDevice(uniffi.mc1_ffi.FfiDeviceQuery.ById(pairingId))
                ?: runtime.fetchDevices().firstOrNull { device ->
                    device.radioId.contentEquals(radioId) ||
                        device.connectionMethods.any { method ->
                            method is uniffi.mc1_store.ConnectionMethodDto.Bluetooth &&
                                method.peripheralUuid.contentEquals(pairingId)
                        }
                }
        }
        val handle = targetDevice?.let { device ->
            DeviceSelectionFilter.bleHandle(
                methods = device.connectionMethods.map { it.toDomain() },
                lastHandleIfThisDevice = null,
            )
        }
        if (handle != null) {
            val activeRegistry = registry
            if (activeRegistry == null) {
                Log.w(
                    LOG_TAG,
                    "CompanionDeviceRegistry unavailable while removing pairing for ${radioId.toMc1Uuid()}",
                )
                PairingOutcome.FAILED
            } else {
                activeRegistry.disassociate(handle)
                PairingOutcome.REMOVED
            }
        } else {
            PairingOutcome.REMOVED
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(
            LOG_TAG,
            "Failed to remove companion pairing for ${radioId.toMc1Uuid()}: ${error.message ?: error}",
        )
        PairingOutcome.FAILED
    }
    host.dispatch(FfiSessionAction.ReportPairingRemoved(radioId = radioId, outcome = outcome))
    return outcome
}
