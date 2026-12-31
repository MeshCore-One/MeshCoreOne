@file:Suppress("TooManyFunctions")

package one.meshcore.connection

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.chat.ActiveConversation
import one.meshcore.di.ListInvalidationBus
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.model.Uuid
import one.meshcore.notification.ActiveConversationState
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.NodeSnapshotStore
import one.meshcore.remotenode.RemoteFloodFallback
import one.meshcore.remotenode.stopAllKeepAlives
import one.meshcore.rust.ConnectedRadioIdentity
import one.meshcore.rust.HostServicesRuntime
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.bridge.RustEngineBridge
import one.meshcore.rust.bridge.RustEngineBridgeProvider
import one.meshcore.rust.bridge.toTransport
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toFfiChannelId
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.generationOrNull
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.rust.stores.RustNodeSnapshotStore
import one.meshcore.rust.toMeshBridgeException
import one.meshcore.settings.PersistentLogger
import one.meshcore.settings.RadioWifiStateStore
import one.meshcore.suspendRunCatching
import one.meshcore.suspendRunCatchingException
import one.meshcore.transport.BluetoothPoweredOffException
import one.meshcore.transport.BluetoothUnauthorizedException
import one.meshcore.transport.BondLostException
import one.meshcore.transport.LinkDropReason
import one.meshcore.transport.MeshLink
import one.meshcore.transport.MeshLinkConnectException
import one.meshcore.transport.TcpProbeResult
import one.meshcore.transport.TcpTransportException
import one.meshcore.transport.WakeLockGuard
import one.meshcore.transport.WakefulScheduler
import one.meshcore.transport.deviceHandlePrefix
import one.meshcore.transport.withOptionalWakeLock
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.PushEvent
import uniffi.mc1_app.RadioCapabilities
import uniffi.mc1_ffi.FfiSessionAction
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val HANDSHAKE_COMMAND_TIMEOUT = 10.seconds
internal val RUST_HANDSHAKE_SYNC_TIMEOUT = HANDSHAKE_COMMAND_TIMEOUT * 6
internal const val IDENTITY_PRIVATE_KEY_BYTES = 64
internal val BLE_DEFAULT_RETRY_DELAYS = listOf(2.seconds, 5.seconds, 15.seconds, 30.seconds)
internal val BLE_MAX_CONNECTING_UI_WINDOW = 60.seconds
internal val WIFI_SLOW_RETRY_BACKOFF = 60.seconds
private const val MILLIS_PER_SECOND_INT = 1_000
private const val MILLIS_PER_SECOND = 1_000.0
private const val NO_VALUE = "none"
private const val BLE_RECONNECT_WAKE_LOCK_TAG = "meshcore:ble-reconnect-attempt"
private const val WIFI_RECONNECT_WAKE_LOCK_TAG = "meshcore:wifi-reconnect-attempt"
private val RECONNECT_ATTEMPT_WAKE_LEASE = 20.seconds
private const val WIFI_COOLDOWN_SECONDS = 35.0
private const val WIFI_FAST_WINDOW_SECONDS = 300.0
private const val WIFI_STREAK_RESET_SECONDS = 300.0
private val WIFI_FG_BACKOFFS = listOf(500.milliseconds, 1.seconds, 2.seconds, 4.seconds)
private val WIFI_BG_BACKOFFS = listOf(15.seconds, 30.seconds, 60.seconds, 120.seconds)

private fun wifiRemainingCooldown(lastStartEpochSeconds: Double?, nowEpochSeconds: Double): Duration {
    val lastStart = lastStartEpochSeconds ?: return Duration.ZERO
    val remainingSeconds = WIFI_COOLDOWN_SECONDS - (nowEpochSeconds - lastStart)
    if (remainingSeconds <= 0.0) return Duration.ZERO
    return (remainingSeconds * MILLIS_PER_SECOND).toLong().coerceAtLeast(1L).milliseconds
}

private fun nextWifiStreak(priorStreak: Int, lastFailureEpochSeconds: Double?, nowEpochSeconds: Double): Int {
    val reset = lastFailureEpochSeconds == null ||
        nowEpochSeconds - lastFailureEpochSeconds >= WIFI_STREAK_RESET_SECONDS
    return (if (reset) 0 else priorStreak) + 1
}

private fun List<Duration>.backoffAt(zeroBasedIndex: Int): Duration = this[zeroBasedIndex.coerceIn(0, lastIndex)]

interface ActiveSessionProvider {
    val connectionState: StateFlow<RadioConnectionState>
    val servicesFlow: StateFlow<RustHostServices?>
    val services: RustHostServices?
    val activeRadioId: StateFlow<Uuid?>
    val radioId: Uuid?
    val transportType: StateFlow<TransportType?>
    val currentTransportType: TransportType?
}

@SingleIn(AppScope::class)
@Inject
class MutableActiveSessionProvider : ActiveSessionProvider {
    val mutableConnectionState = MutableStateFlow<RadioConnectionState>(RadioConnectionState.Disconnected.Idle)
    override val connectionState: StateFlow<RadioConnectionState> = mutableConnectionState.asStateFlow()
    val mutableServices = MutableStateFlow<RustHostServices?>(null)
    override val servicesFlow: StateFlow<RustHostServices?> = mutableServices.asStateFlow()
    override val services: RustHostServices? get() = mutableServices.value
    val mutableActiveRadioId = MutableStateFlow<Uuid?>(null)
    override val activeRadioId: StateFlow<Uuid?> = mutableActiveRadioId.asStateFlow()
    override val radioId: Uuid? get() = mutableActiveRadioId.value
    val mutableTransportType = MutableStateFlow<TransportType?>(null)
    override val transportType: StateFlow<TransportType?> = mutableTransportType.asStateFlow()
    override val currentTransportType: TransportType? get() = mutableTransportType.value
}

fun shouldPauseWiFiHeartbeat(state: RadioConnectionState, rustLinkBusy: Boolean = false): Boolean =
    state !is RadioConnectionState.Ready || rustLinkBusy

// Superseding connects/disconnects cancel and join the active job under transitionMutex
// before opening the next link.
class AndroidRadioTransport(
    val scope: CoroutineScope,
    internal var links: MeshLinkFactory,
    internal val nowEpochSeconds: () -> Double,
    internal val rustHostProvider: RustRuntimeHostProvider,
    internal val rustBridgeProvider: RustEngineBridgeProvider,
    internal val activeSession: MutableActiveSessionProvider = MutableActiveSessionProvider(),
    internal val preferences: PreferencesStore? = null,
    private val intentStore: ConnectionIntentStore? = null,
    private val connectionUi: ConnectionUiState? = null,
    private val activeConversation: ActiveConversation = ActiveConversation.None,
    private val radioWifiStateStore: RadioWifiStateStore? = null,
    private val bleRetryDelays: List<Duration> = BLE_DEFAULT_RETRY_DELAYS,
    private val wakefulScheduler: WakefulScheduler = WakefulScheduler.CoroutineDelay,
    private val wakeLockGuard: WakeLockGuard? = null,
    private val listInvalidationBus: ListInvalidationBus? = null,
    private val onDeviceSynced: suspend () -> Unit = {},
    private val utcOffsetSeconds: () -> Int? = {
        java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / MILLIS_PER_SECOND_INT
    },
    private val hostServicesFactory: (
        (RustRuntimeHost, suspend () -> Boolean, () -> Boolean) -> RustHostServices
    )? = null,
) {
    internal val rustDeviceStore = RustDeviceStore(rustHostProvider)
    internal val nodeSnapshotStore: NodeSnapshotStore = RustNodeSnapshotStore(rustHostProvider)
    internal val logger = PersistentLogger(scope, category = "AndroidRadioTransport")

    val state: StateFlow<RadioConnectionState> = activeSession.connectionState
    val servicesFlow: StateFlow<RustHostServices?> = activeSession.servicesFlow
    val activeRadioId: StateFlow<Uuid?> = activeSession.activeRadioId
    val transportType: StateFlow<TransportType?> = activeSession.transportType

    val services: RustHostServices? get() = activeSession.services
    val radioId: Uuid? get() = activeSession.radioId

    @Volatile
    var currentTransportType: TransportType? = null
        internal set(value) {
            field = value
            activeSession.mutableTransportType.value = value
        }

    private val transitionMutex = Mutex()
    private val publishSessionMutex = Mutex()
    private val identityImportMutex = Mutex()
    private val eventLock = Any()
    private val sessionGenerationCounter = AtomicLong(0L)

    val sessionGeneration: Long get() = sessionGenerationCounter.get()

    private var activeOperationJob: Job? = null
    internal var reconnectJob: Job? = null
    private var reconnectUiTimeoutJob: Job? = null
    private var reconnectUiTimedOut = false

    @Volatile
    var wantsConnection: Boolean = false
        internal set

    @Volatile
    var pairingInProgress: Boolean = false
        private set

    @Volatile
    internal var currentEndpoint: RadioEndpoint? = null
        internal set

    @Volatile
    private var simulatorHandle: String? = null

    val currentHandle: String? get() = currentEndpoint?.handle ?: simulatorHandle

    val shouldMaintainConnectionService: Boolean
        get() = wantsConnection &&
            (currentEndpoint != null || simulatorHandle != null || state.value !is RadioConnectionState.Disconnected)

    @Volatile private var link: MeshLink? = null
    private var pendingForceFullSync = false

    internal var lastWifiReconnectStartSeconds: Double? = null
    private var wifiReconnectFailureStreak: Int = 0
    private var lastWifiReconnectFailureSeconds: Double? = null

    @Volatile private var wifiInSlowBackoff: Boolean = false

    @Volatile private var activeAttempt: ActiveRustAttempt? = null

    @Volatile internal var rustSyncActivityActive: Boolean = false

    @Volatile private var cachedRustHost: RustRuntimeHost? = null

    @Volatile private var cachedRustBridge: RustEngineBridge? = null

    @Volatile private var cachedHostServices: RustHostServices? = null

    private var rustConnectionStateJob: Job? = null
    private var rustEventJob: Job? = null
    private var rustActiveConversationJob: Job? = null
    private var identityImportDeferred: CompletableDeferred<PushEvent.IdentityImportSucceeded>? = null

    @Volatile internal var isAppActive = false

    @Volatile internal var scenePhaseKnown = false

    private class ActiveRustAttempt(
        val endpoint: RadioEndpoint,
        val sessionGen: Long,
        val readySignal: CompletableDeferred<Unit> = CompletableDeferred(),
        val engineGenDeferred: CompletableDeferred<ULong> = CompletableDeferred(),
    ) {
        @Volatile var engineGen: ULong? = null

        @Volatile var reachedReady: Boolean = false

        val dropDispatched = AtomicBoolean(false)
    }

    private class SerializedOperation(val job: Job, val result: CompletableDeferred<Result<Unit>>) {
        suspend fun awaitCancellable() {
            try {
                result.await().getOrThrow()
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { job.cancelAndJoin() }
                throw cancelled
            }
        }
    }

    private fun isCurrentAttempt(attempt: ActiveRustAttempt): Boolean =
        synchronized(eventLock) { activeAttempt === attempt } &&
            sessionGenerationCounter.get() == attempt.sessionGen

    internal fun hostServicesFor(host: RustRuntimeHost): RustHostServices =
        cachedHostServices?.takeIf { it.host === host } ?: (
            hostServicesFactory?.invoke(
                host,
                { !scenePhaseKnown || isAppActive },
                { state.value.isReady },
            ) ?: RustHostServices(
                host = host,
                runtime = HostServicesRuntime(
                    scope = scope,
                    nowEpochSeconds = nowEpochSeconds,
                    nodeSnapshotStore = nodeSnapshotStore,
                    isInForeground = { !scenePhaseKnown || isAppActive },
                ),
                deviceStore = rustDeviceStore,
                nodeSnapshotStore = nodeSnapshotStore,
                preferences = preferences,
                radioWifiStateStore = radioWifiStateStore,
                activeConversation = activeConversation,
                listInvalidationBus = listInvalidationBus,
                onDeviceSynced = onDeviceSynced,
                shouldNotifySyncCompleted = { state.value.isReady },
            )
            ).also { created ->
            created.nodeConfigService.isCurrentRuntime = {
                activeSession.services === created && state.value.isReady
            }
            cachedHostServices = created
        }

    private suspend fun notifyDataChanged() {
        listInvalidationBus?.notifyContactsChanged()
        listInvalidationBus?.notifyConversationsChanged()
        cachedHostServices?.notificationCoordinator?.updateBadge()
    }

    private fun disconnectedState(): RadioConnectionState.Disconnected = RadioConnectionState.Disconnected(
        waitingToReconnect = wantsConnection &&
            (currentEndpoint != null || simulatorHandle != null) &&
            !pairingInProgress,
    )

    private fun setDisconnectedIfIdle() {
        val current = state.value
        if (current is RadioConnectionState.Disconnected) {
            activeSession.mutableConnectionState.value = disconnectedState()
        }
    }

    suspend fun activateRustLifecycle() {
        ensureRustObservers(rustHostProvider.awaitHost(), rustBridgeProvider.awaitBridge())
    }

    suspend fun connectBle(mac: BleMac, forceFullSync: Boolean = false, forceReconnect: Boolean = false) {
        val endpoint = RadioEndpoint.Ble(mac)
        requireBleConnectAuthorization(endpoint)
        val joined = transitionMutex.withLock {
            val currentState = state.value
            if (currentState.handle?.let { companionHandleMatches(it, endpoint.macAddress) } == true &&
                currentState.isLinkUp
            ) {
                return@withLock true
            }
            val sameConnecting = (currentState as? RadioConnectionState.Connecting)
                ?.let { !it.isReconnecting && companionHandleMatches(it.handle, endpoint.macAddress) } == true
            val sameReconnect = isBleReconnectInProgress() &&
                currentEndpoint?.handle?.let { companionHandleMatches(it, endpoint.macAddress) } == true
            val shouldJoin = sameConnecting ||
                (
                    sameReconnect &&
                        currentState !is RadioConnectionState.BondLost &&
                        !(forceReconnect && currentState is RadioConnectionState.Disconnected)
                    )
            if (shouldJoin) {
                wantsConnection = true
                pendingForceFullSync = forceFullSync
                persistConnectionIntent(ConnectionIntent.WantsConnection(forceFullSync))
                currentEndpoint?.let { restartReconnectUiTimeout(it.handle) }
                return@withLock true
            }
            false
        }
        if (joined) return
        val op = startSerializedOperation {
            runBleConnect(endpoint, forceFullSync, autoReconnect = false)
        }
        op.awaitCancellable()
    }

    suspend fun activateLastBle(mac: BleMac) {
        val endpoint = RadioEndpoint.Ble(mac)
        requireBleConnectAuthorization(endpoint)
        connectBle(mac)
    }

    suspend fun connectWifi(
        rawHost: String,
        port: Int,
        forceFullSync: Boolean = false,
        respectCooldown: Boolean = false,
    ) {
        val trimmed = rawHost.trim()
        if (trimmed.isEmpty()) throw TcpTransportException.InvalidHost()
        val endpoint = RadioEndpoint.Wifi(trimmed, port)
        val shouldSkip = transitionMutex.withLock {
            if (!respectCooldown) {
                false
            } else {
                val now = nowEpochSeconds()
                if (wifiRemainingCooldown(lastWifiReconnectStartSeconds, now) > Duration.ZERO) {
                    true
                } else {
                    lastWifiReconnectStartSeconds = now
                    false
                }
            }
        }
        if (shouldSkip) return
        val op = startSerializedOperation {
            runWifiConnect(endpoint, forceFullSync)
        }
        op.awaitCancellable()
    }

    suspend fun connectSimulator() {
        val op = startSerializedOperation {
            runSimulatorConnect()
        }
        op.awaitCancellable()
    }

    suspend fun disconnect(reason: DisconnectReason = DisconnectReason.USER_INITIATED) {
        transitionMutex.withLock {
            val previousHandle = currentHandle
            val previousTransport = currentTransportType
            if (reason.clearsUserIntent) {
                wantsConnection = false
                currentEndpoint = null
                simulatorHandle = null
                currentTransportType = null
            }
            cancelActiveAndReconnectLocked()
            tearDownLocked(stopSession = true, notifyRustDisconnect = true)
            if (reason.clearsUserIntent) {
                persistConnectionIntent(ConnectionIntent.UserDisconnected)
            }
            activeSession.mutableConnectionState.value = disconnectedState()
            persistDisconnectDiagnostic(
                "source=disconnect, reason=${reason.name}, " +
                    "transport=${previousTransport?.name ?: NO_VALUE}, " +
                    "device=${previousHandle ?: NO_VALUE}, intent=${connectionIntentSummary()}",
            )
        }
    }

    suspend fun disconnectForPairing() {
        transitionMutex.withLock {
            pairingInProgress = true
            cancelActiveAndReconnectLocked()
            tearDownLocked(stopSession = true, notifyRustDisconnect = true)
            activeSession.mutableConnectionState.value = disconnectedState()
            persistDisconnectDiagnostic(
                "source=disconnect, reason=${DisconnectReason.PAIRING_NEW_DEVICE.name}, " +
                    "transport=${currentTransportType?.name ?: NO_VALUE}, " +
                    "device=${currentEndpoint?.handle ?: NO_VALUE}, intent=${connectionIntentSummary()}",
            )
        }
    }

    private suspend fun startSerializedOperation(block: suspend (Long) -> Unit): SerializedOperation =
        transitionMutex.withLock {
            cancelActiveAndReconnectLocked()
            val gen = tearDownLocked(stopSession = true, notifyRustDisconnect = true)
            val result = CompletableDeferred<Result<Unit>>()
            lateinit var job: Job
            job = scope.launch(start = CoroutineStart.LAZY) {
                var outcome: Result<Unit>? = null
                try {
                    outcome = suspendRunCatching { block(gen) }
                } catch (cancelled: CancellationException) {
                    result.cancel(cancelled)
                    throw cancelled
                } finally {
                    // Clear activeOperationJob before waking waiters so follow-up arming sees no active op.
                    if (activeOperationJob === job) activeOperationJob = null
                    outcome?.let(result::complete)
                }
            }
            activeOperationJob = job
            job.start()
            SerializedOperation(job = job, result = result)
        }

    private suspend fun cancelActiveAndReconnectLocked() {
        reconnectUiTimeoutJob?.cancel()
        reconnectUiTimeoutJob = null
        val oldReconnect = reconnectJob
        reconnectJob = null
        val oldOp = activeOperationJob
        activeOperationJob = null
        oldReconnect?.cancelAndJoin()
        oldOp?.cancelAndJoin()
    }

    private suspend fun tearDownLocked(stopSession: Boolean, notifyRustDisconnect: Boolean): Long {
        val nextGen = sessionGenerationCounter.incrementAndGet()
        val oldLink = link
        val prevAttempt = synchronized(eventLock) {
            activeAttempt.also { activeAttempt = null }
        }
        prevAttempt?.readySignal?.cancel()
        prevAttempt?.engineGenDeferred?.cancel()
        rustSyncActivityActive = false
        val hadActive = prevAttempt != null || oldLink != null
        link = null
        withContext(NonCancellable) {
            publishSessionMutex.withLock {
                val oldServices = activeSession.services
                activeSession.mutableServices.value = null
                activeSession.mutableActiveRadioId.value = null
                val servicesToReset = oldServices ?: cachedHostServices
                suspendRunCatchingException { servicesToReset?.remoteNodeService?.stopAllKeepAlives() }
                suspendRunCatchingException { servicesToReset?.deactivateSession() }
            }
            if (notifyRustDisconnect && (stopSession || hadActive)) {
                suspendRunCatchingException { rustBridgeProvider.awaitBridge().disconnectRequested() }
            }
            if (oldLink != null) suspendRunCatchingException { oldLink.disconnect() }
        }
        return nextGen
    }

    private suspend fun runBleConnect(endpoint: RadioEndpoint.Ble, forceFullSync: Boolean, autoReconnect: Boolean) {
        wantsConnection = true
        pendingForceFullSync = forceFullSync
        simulatorHandle = null
        currentEndpoint = endpoint
        currentTransportType = TransportType.BLUETOOTH
        persistConnectionIntent(ConnectionIntent.WantsConnection(forceFullSync))
        if (!links.bluetoothAdapterEnabled()) {
            activeSession.mutableConnectionState.value = disconnectedState()
            throw BluetoothPoweredOffException()
        }
        activeSession.mutableConnectionState.value = RadioConnectionState.Connecting(endpoint.macAddress)
        val gen = sessionGenerationCounter.get()
        val outcome = try {
            suspendRunCatching { bleConnectCeremony(endpoint, gen, autoReconnect) }
        } catch (cancelled: CancellationException) {
            abandonCancelledConnect(gen)
            throw cancelled
        }
        outcome.onFailure { error ->
            handleBleConnectFailure(endpoint, gen, error)
        }.getOrThrow()
    }

    private suspend fun handleBleConnectFailure(endpoint: RadioEndpoint.Ble, gen: Long, error: Throwable) {
        if (isBluetoothUnauthorized(error)) {
            parkUnauthorizedBle(endpoint, gen)
            return
        }
        val definitiveBond = error is BondLostException
        withContext(NonCancellable) {
            if (sessionGenerationCounter.get() == gen) {
                val afterTearDownGen = tearDownLocked(stopSession = false, notifyRustDisconnect = true)
                if (sessionGenerationCounter.get() == afterTearDownGen && currentEndpoint == endpoint) {
                    activeSession.mutableConnectionState.value = if (definitiveBond) {
                        RadioConnectionState.BondLost(endpoint.mac)
                    } else {
                        disconnectedState()
                    }
                }
            }
        }
    }

    private suspend fun runWifiConnect(endpoint: RadioEndpoint.Wifi, forceFullSync: Boolean) {
        wantsConnection = true
        pendingForceFullSync = forceFullSync
        simulatorHandle = null
        currentEndpoint = endpoint
        currentTransportType = TransportType.WIFI
        persistConnectionIntent(ConnectionIntent.WantsConnection(forceFullSync))
        activeSession.mutableConnectionState.value = RadioConnectionState.Connecting(endpoint.handle)
        val gen = sessionGenerationCounter.get()
        val outcome = try {
            suspendRunCatching {
                wifiConnectCeremony(endpoint, gen)
                wifiReconnectFailureStreak = 0
                lastWifiReconnectFailureSeconds = null
                lastWifiReconnectStartSeconds = null
            }
        } catch (cancelled: CancellationException) {
            abandonCancelledConnect(gen)
            throw cancelled
        }
        outcome.onFailure {
            val now = nowEpochSeconds()
            wifiReconnectFailureStreak = nextWifiStreak(
                wifiReconnectFailureStreak,
                lastWifiReconnectFailureSeconds,
                now,
            )
            lastWifiReconnectFailureSeconds = now
            withContext(NonCancellable) {
                if (sessionGenerationCounter.get() == gen) {
                    val afterTearDownGen = tearDownLocked(stopSession = false, notifyRustDisconnect = true)
                    if (sessionGenerationCounter.get() == afterTearDownGen && currentEndpoint == endpoint) {
                        activeSession.mutableConnectionState.value = disconnectedState()
                    }
                }
            }
        }.getOrThrow()
    }

    private suspend fun runSimulatorConnect() {
        val spec = links.createSimulatorSession(nowEpochSeconds()) ?: return
        wantsConnection = true
        pendingForceFullSync = false
        currentEndpoint = null
        simulatorHandle = spec.handle
        currentTransportType = TransportType.BLUETOOTH
        persistConnectionIntent(ConnectionIntent.WantsConnection(false))
        activeSession.mutableConnectionState.value = RadioConnectionState.Connecting(spec.handle)
        val gen = sessionGenerationCounter.get()
        val outcome = try {
            suspendRunCatching {
                val mockLink = spec.link.also { it.connect() }
                if (sessionGenerationCounter.get() != gen) {
                    withContext(NonCancellable) { runCatching { mockLink.disconnect() } }
                    return@suspendRunCatching
                }
                link = mockLink
                val device = spec.device
                val host = rustHostProvider.awaitHost()
                applyLastConnectionPersist(
                    {
                        preferences?.persistLastConnection(
                            device.radioID,
                            spec.deviceName,
                            spec.handle,
                        )
                    },
                    logger,
                    FAILED_PERSIST_LAST_CONNECTION,
                )
                val shared = hostServicesFor(host)
                shared.activePartition?.recordConnectedRadio(device.radioID)
                val published = publishSessionMutex.withLock {
                    if (sessionGenerationCounter.get() != gen) return@withLock false
                    shared.activateSession(
                        ConnectedRadioIdentity(
                            radioId = device.radioID,
                            selfPublicKey = device.publicKey,
                            selfNodeName = device.nodeName,
                            maxContacts = device.maxContacts,
                            maxChannels = device.maxChannels,
                        ),
                    )
                    if (sessionGenerationCounter.get() != gen) {
                        withContext(NonCancellable) { shared.deactivateSession() }
                        return@withLock false
                    }
                    activeSession.mutableServices.value = shared
                    activeSession.mutableActiveRadioId.value = device.radioID
                    true
                }
                if (!published) return@suspendRunCatching
                notifyDataChanged()
                markReady(spec.handle)
                onDeviceSynced()
            }
        } catch (cancelled: CancellationException) {
            abandonCancelledConnect(gen)
            throw cancelled
        }
        outcome.onFailure {
            withContext(NonCancellable) {
                if (sessionGenerationCounter.get() == gen) {
                    val afterTearDownGen = tearDownLocked(stopSession = false, notifyRustDisconnect = true)
                    if (sessionGenerationCounter.get() == afterTearDownGen) {
                        activeSession.mutableConnectionState.value = disconnectedState()
                    }
                }
            }
        }.getOrThrow()
    }

    private suspend fun bleConnectCeremony(endpoint: RadioEndpoint.Ble, gen: Long, autoReconnect: Boolean) {
        if (!links.bluetoothConnectAuthorized()) throw BluetoothUnauthorizedException()
        val newLink = links.createBleLink(endpoint.macAddress, reconnect = autoReconnect)
        rustAttachAndAwaitReady(
            endpoint = endpoint,
            newLink = newLink,
            sessionGen = gen,
        )
    }

    private suspend fun wifiConnectCeremony(endpoint: RadioEndpoint.Wifi, gen: Long) {
        val newLink = links.createWifiLink(endpoint.host, endpoint.port) { wifiHeartbeatProbe() }
        rustAttachAndAwaitReady(
            endpoint = endpoint,
            newLink = newLink,
            sessionGen = gen,
        )
    }

    private suspend fun rustAttachAndAwaitReady(endpoint: RadioEndpoint, newLink: MeshLink, sessionGen: Long) {
        val host = rustHostProvider.awaitHost()
        val bridge = rustBridgeProvider.awaitBridge()
        ensureRustObservers(host, bridge)
        suspendRunCatching {
            val enabled = preferences?.let { RemoteFloodFallback.isEnabled(it) } ?: true
            host.dispatch(FfiSessionAction.SetRemoteFloodFallbackEnabled(enabled))
        }
        if (sessionGenerationCounter.get() != sessionGen) throw CancellationException("connect superseded")
        link = newLink
        val forceFull = pendingForceFullSync
        val attempt = ActiveRustAttempt(endpoint = endpoint, sessionGen = sessionGen)
        synchronized(eventLock) { activeAttempt = attempt }
        val engineGen = try {
            bridge.attachLink(newLink, endpoint, utcOffsetSeconds()).also { gen ->
                attempt.engineGen = gen
                attempt.engineGenDeferred.complete(gen)
            }
        } finally {
            if (!attempt.engineGenDeferred.isCompleted) attempt.engineGenDeferred.cancel()
        }
        if (sessionGenerationCounter.get() != sessionGen) {
            withContext(NonCancellable) { bridge.disconnectGeneration(engineGen) }
            throw CancellationException("connect superseded")
        }
        suspendRunCatchingException { newLink.setHighThroughput(true) }
        try {
            val settled = withTimeoutOrNull(RUST_HANDSHAKE_SYNC_TIMEOUT) {
                attempt.readySignal.await()
                true
            }
            if (settled != true) throw MeshLinkConnectException("Rust handshake/sync timed out")
        } finally {
            withContext(NonCancellable) {
                if (link === newLink) {
                    suspendRunCatchingException { newLink.setHighThroughput(false) }
                }
            }
        }
        if (forceFull && state.value.isReady && sessionGenerationCounter.get() == sessionGen) {
            pendingForceFullSync = false
        }
    }

    private suspend fun abandonCancelledConnect(gen: Long) {
        if (sessionGenerationCounter.get() != gen || state.value.isReady) return
        withContext(NonCancellable) {
            val afterTearDownGen = tearDownLocked(stopSession = false, notifyRustDisconnect = true)
            if (sessionGenerationCounter.get() == afterTearDownGen && services == null && link == null) {
                activeSession.mutableConnectionState.value = disconnectedState()
            }
        }
    }

    private fun markReady(handle: String) {
        val enteringReady = !state.value.isReady
        activeSession.mutableConnectionState.value = RadioConnectionState.Ready(handle)
        if (enteringReady) connectionUi?.showReadyToastBriefly()
    }

    private suspend fun ensureRustObservers(host: RustRuntimeHost, bridge: RustEngineBridge) {
        val hostChanged = cachedRustHost !== host
        val staleServices = if (hostChanged) cachedHostServices?.takeIf { it.host !== host } else null
        cachedRustHost = host
        cachedRustBridge = bridge
        if (staleServices != null) {
            cachedHostServices = null
            withContext(NonCancellable) {
                suspendRunCatchingException { staleServices.remoteNodeService.stopAllKeepAlives() }
                suspendRunCatchingException { staleServices.close() }
            }
        }
        hostServicesFor(host)
        if (rustConnectionStateJob?.isActive != true || hostChanged) {
            rustConnectionStateJob?.cancel()
            rustConnectionStateJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                host.connectionState.collect { state ->
                    suspendRunCatching { routeRustConnectionState(host, state) }
                        .onFailure { logger.warning("Rust connection state handling failed: ${it.message ?: it}") }
                }
            }
        }
        if (rustEventJob?.isActive != true || hostChanged) {
            rustEventJob?.cancel()
            rustEventJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                host.events.collect { event ->
                    suspendRunCatching { routeRustEvent(host, event) }
                        .onFailure { logger.warning("Rust event handling failed: ${it.message ?: it}") }
                }
            }
        }
        val activeConversationState = activeConversation as? ActiveConversationState
        if (activeConversationState != null && rustActiveConversationJob?.isActive != true) {
            rustActiveConversationJob = scope.launch {
                activeConversationState.changes.collect { snapshot ->
                    val currentRadio = radioId
                    val chId = snapshot.channel?.takeIf { currentRadio == null || it.radioID == currentRadio }
                        ?.channelID?.toFfiChannelId()
                    suspendRunCatching {
                        host.dispatch(FfiSessionAction.SetActiveConversation(snapshot.contactID?.toFfiBytes(), chId))
                    }
                    suspendRunCatching {
                        host.dispatch(FfiSessionAction.SetActiveRoomMembership(snapshot.roomMembershipID?.toFfiBytes()))
                    }
                }
            }
        }
    }

    private fun dispatchAttemptDrop(attempt: ActiveRustAttempt, reason: LinkDropReason, beforeReadyMessage: String) {
        val shouldLaunchLinkDrop = synchronized(eventLock) {
            if (!attempt.readySignal.isCompleted) {
                val error = if (reason == LinkDropReason.BOND_LOST) {
                    BondLostException("$beforeReadyMessage: bond lost")
                } else {
                    MeshLinkConnectException(beforeReadyMessage)
                }
                attempt.readySignal.completeExceptionally(error)
                false
            } else {
                attempt.reachedReady && state.value.isLinkUp && attempt.dropDispatched.compareAndSet(false, true)
            }
        }
        if (shouldLaunchLinkDrop) {
            scope.launch {
                handleLinkDrop(attempt.endpoint, reason, attempt.sessionGen, notifyRustDisconnect = false)
            }
        }
    }

    private suspend fun awaitAttemptEngineGen(): Boolean {
        val attempt = synchronized(eventLock) { activeAttempt } ?: return true
        if (attempt.engineGen != null) return true
        return try {
            attempt.engineGenDeferred.await()
            true
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            false
        }
    }

    private suspend fun routeRustConnectionState(host: RustRuntimeHost, state: EngineConnectionState) {
        if (!awaitAttemptEngineGen()) return
        handleRustConnectionState(host, state)
    }

    private suspend fun routeRustEvent(host: RustRuntimeHost, event: PushEvent) {
        val isConnectionOrSync = event is PushEvent.SyncActivityStarted ||
            event is PushEvent.SyncActivityEnded ||
            event is PushEvent.RadioWiFiChanged ||
            event is PushEvent.SyncExhausted ||
            event is PushEvent.IdentityImportSucceeded ||
            event is PushEvent.IdentityImportFailed
        if (isConnectionOrSync && !awaitAttemptEngineGen()) return
        handleRustEventLocked(host, event)
    }

    private suspend fun handleRustEventLocked(host: RustRuntimeHost, event: PushEvent) {
        when (event) {
            PushEvent.SyncActivityStarted -> {
                rustSyncActivityActive = true
                connectionUi?.syncStarted()
            }
            PushEvent.SyncActivityEnded -> {
                rustSyncActivityActive = false
                connectionUi?.syncEnded(true, state.value)
            }
            is PushEvent.RadioWiFiChanged ->
                radioWifiStateStore?.onEngineRadioWifiChanged(event.radioId.toMc1Uuid(), event.rebootPending)
            is PushEvent.SyncExhausted -> {
                val attempt = synchronized(eventLock) { activeAttempt }
                if (attempt != null && event.generation == attempt.engineGen) {
                    connectionUi?.syncEnded(false, state.value)
                    connectionUi?.showSyncFailedPill()
                    if (!attempt.readySignal.isCompleted) {
                        attempt.readySignal.completeExceptionally(MeshLinkConnectException("Rust sync exhausted"))
                    } else {
                        scope.launch { disconnect(DisconnectReason.RESYNC_FAILED) }
                    }
                }
            }
            is PushEvent.IdentityImportSucceeded -> {
                val waiter = identityImportDeferred
                if (waiter != null) {
                    waiter.complete(event)
                } else {
                    applyRustIdentityImportSucceeded(host, event)
                }
            }
            is PushEvent.IdentityImportFailed -> {
                identityImportDeferred?.completeExceptionally(
                    event.v1.toMeshBridgeException(),
                )
            }
            else -> Unit
        }
    }

    private suspend fun handleRustConnectionState(host: RustRuntimeHost, event: EngineConnectionState) {
        val attempt = synchronized(eventLock) { activeAttempt } ?: return
        if (attempt.engineGen != event.generationOrNull) return
        when (event) {
            is EngineConnectionState.Handshaking -> Unit
            is EngineConnectionState.Syncing -> {
                val rid = event.radioId.toMc1Uuid()
                publishRadioSession(
                    host = host,
                    endpoint = attempt.endpoint,
                    radioId = rid,
                    sessionGen = attempt.sessionGen,
                    publicKeyOverride = event.publicKey.toBytes(),
                    capabilities = event.capabilities,
                )
                if (isCurrentAttempt(attempt)) {
                    activeSession.mutableConnectionState.value = RadioConnectionState.Syncing(attempt.endpoint.handle)
                }
            }
            is EngineConnectionState.Ready -> {
                val rid = event.radioId.toMc1Uuid()
                publishRadioSession(
                    host = host,
                    endpoint = attempt.endpoint,
                    radioId = rid,
                    sessionGen = attempt.sessionGen,
                    publicKeyOverride = event.publicKey.toBytes(),
                    capabilities = event.capabilities,
                )
                if (isCurrentAttempt(attempt)) {
                    markReady(attempt.endpoint.handle)
                    notifyDataChanged()
                    onDeviceSynced()
                    synchronized(eventLock) {
                        if (attempt.readySignal.complete(Unit)) {
                            attempt.reachedReady = true
                        }
                    }
                }
            }
            is EngineConnectionState.Disconnected -> {
                identityImportDeferred?.completeExceptionally(
                    MeshBridgeException(BridgeErrorCode.CONNECTION_LOST, "Disconnected during identity import"),
                )
                val reason = event.reason?.toTransport() ?: LinkDropReason.CONNECTION_LOST
                dispatchAttemptDrop(
                    attempt,
                    reason,
                    beforeReadyMessage = "Rust connection disconnected before Ready: $reason",
                )
            }
        }
    }

    private suspend fun publishRadioSession(
        host: RustRuntimeHost,
        endpoint: RadioEndpoint,
        radioId: Uuid,
        sessionGen: Long,
        publicKeyOverride: ByteArray? = null,
        capabilities: RadioCapabilities? = null,
    ) = publishSessionMutex.withLock {
        if (sessionGenerationCounter.get() != sessionGen) return@withLock
        val existing = activeSession.services
        val sameSession = existing != null &&
            existing.host === host &&
            existing.activeRadioId == radioId &&
            activeSession.radioId == radioId
        val sameKey = publicKeyOverride == null || existing?.selfPublicKey?.contentEquals(publicKeyOverride) == true
        val sameCaps = capabilities == null || existing?.maxContacts == capabilities.maxContacts.toInt()
        if (sameSession && sameKey && sameCaps) return@withLock
        val device = rustDeviceStore.fetchDeviceByRadioId(radioId)
        val resolvedName = device?.nodeName.orEmpty()
        val resolvedPublicKey = publicKeyOverride ?: device?.publicKey ?: ByteArray(0)
        if (sessionGenerationCounter.get() == sessionGen) {
            applyLastConnectionPersist(
                { preferences?.persistLastConnection(radioId, resolvedName, endpoint.handle) },
                logger,
                FAILED_PERSIST_LAST_CONNECTION,
            )
        }
        val shared = hostServicesFor(host)
        if (sessionGenerationCounter.get() != sessionGen) return@withLock
        if (existing != null && existing.activeRadioId != null && existing.activeRadioId != radioId) {
            suspendRunCatchingException { existing.remoteNodeService.stopAllKeepAlives() }
        }
        shared.activePartition?.recordConnectedRadio(radioId)
        shared.activateSession(
            ConnectedRadioIdentity(
                radioId = radioId,
                selfPublicKey = resolvedPublicKey,
                selfNodeName = resolvedName,
                maxContacts = capabilities?.maxContacts?.toInt() ?: device?.maxContacts ?: 0,
                maxChannels = capabilities?.maxChannels?.toInt() ?: device?.maxChannels ?: 0,
                firmwareVersion = capabilities?.firmwareVersion?.toInt() ?: device?.firmwareVersion ?: 0,
            ),
        )
        if (sessionGenerationCounter.get() != sessionGen) {
            withContext(NonCancellable) { shared.deactivateSession() }
            return@withLock
        }
        activeSession.mutableServices.value = shared
        activeSession.mutableActiveRadioId.value = radioId
        syncRustActiveConversation(host, radioId)
    }

    private suspend fun handleLinkDrop(
        endpoint: RadioEndpoint,
        reason: LinkDropReason,
        expectedSessionGen: Long,
        notifyRustDisconnect: Boolean = true,
    ) {
        transitionMutex.withLock {
            if (sessionGenerationCounter.get() != expectedSessionGen || currentEndpoint != endpoint) return
            val transportName = currentTransportType?.name ?: NO_VALUE
            persistDisconnectDiagnostic(
                "source=linkDrop, reason=${reason.name}, transport=$transportName, " +
                    "device=${endpoint.handle}, intent=${connectionIntentSummary()}",
            )
            if (sessionGenerationCounter.get() != expectedSessionGen || currentEndpoint != endpoint) return
            tearDownLocked(stopSession = false, notifyRustDisconnect = notifyRustDisconnect)
            if (reason == LinkDropReason.BOND_LOST && endpoint is RadioEndpoint.Ble) {
                activeSession.mutableConnectionState.value = RadioConnectionState.BondLost(endpoint.mac)
            }
            val forgotten = wantsConnection && lastConnectionForgotten()
            applyLinkDropReconnectLocked(endpoint, reason, forgotten)
        }
    }

    private fun applyLinkDropReconnectLocked(endpoint: RadioEndpoint, reason: LinkDropReason, forgotten: Boolean) {
        val userWants = wantsConnection && !forgotten
        when (reason) {
            LinkDropReason.BOND_LOST -> Unit
            LinkDropReason.PEER_REMOVED,
            LinkDropReason.LOCAL_DISCONNECT,
            -> activeSession.mutableConnectionState.value = disconnectedState()
            LinkDropReason.CONNECTION_LOST,
            LinkDropReason.AUTO_RECONNECTING,
            -> when {
                !userWants -> activeSession.mutableConnectionState.value = disconnectedState()
                endpoint is RadioEndpoint.Wifi -> startWifiReconnectLocked(endpoint)
                pairingInProgress -> activeSession.mutableConnectionState.value = disconnectedState()
                endpoint is RadioEndpoint.Ble -> startBleReconnectLocked(endpoint)
            }
        }
    }

    internal fun startBleReconnectLocked(endpoint: RadioEndpoint.Ble, tearDownUnlinkedBeforeStart: Boolean = false) {
        reconnectUiTimeoutJob?.cancel()
        reconnectUiTimeoutJob = null
        reconnectJob?.cancel()
        val startGen = sessionGenerationCounter.get()
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            var iteration = 0
            restartReconnectUiTimeout(endpoint.macAddress)
            try {
                val needsUnlinkedTearDown = tearDownUnlinkedBeforeStart && !state.value.isLinkUp
                if (needsUnlinkedTearDown && (link != null || services != null)) {
                    transitionMutex.withLock {
                        if (sessionGenerationCounter.get() == startGen && !state.value.isLinkUp) {
                            tearDownLocked(stopSession = false, notifyRustDisconnect = true)
                        }
                    }
                }
                while (wantsConnection && currentEndpoint == endpoint) {
                    ensureActive()
                    if (!stepBleReconnect(endpoint, iteration)) return@launch
                    iteration++
                }
            } finally {
                if (reconnectJob === job) {
                    reconnectUiTimeoutJob?.cancel()
                    reconnectUiTimeoutJob = null
                    reconnectJob = null
                }
                val cur = state.value as? RadioConnectionState.Connecting
                if (pairingInProgress && cur?.isReconnecting == true && cur.handle == endpoint.macAddress) {
                    activeSession.mutableConnectionState.value = disconnectedState()
                }
            }
        }
        reconnectJob = job
        job.start()
    }

    private suspend fun stepBleReconnect(endpoint: RadioEndpoint.Ble, iteration: Int): Boolean {
        if (!links.bluetoothConnectAuthorized()) {
            parkUnauthorizedBle(endpoint, sessionGenerationCounter.get())
            return false
        }
        if (!links.bluetoothAdapterEnabled()) {
            activeSession.mutableConnectionState.value = disconnectedState()
            return false
        }
        if (!reconnectUiTimedOut && state.value !is RadioConnectionState.BondLost) {
            activeSession.mutableConnectionState.value = RadioConnectionState.Connecting(
                handle = endpoint.macAddress,
                isReconnecting = true,
                attempt = iteration + 1,
            )
        }
        val gen = sessionGenerationCounter.get()
        val outcome = suspendRunCatching {
            wakeLockGuard.withOptionalWakeLock(BLE_RECONNECT_WAKE_LOCK_TAG, RECONNECT_ATTEMPT_WAKE_LEASE) {
                bleConnectCeremony(endpoint, gen, autoReconnect = true)
            }
        }
        val error = outcome.exceptionOrNull() ?: return false
        val stopLoop = when {
            sessionGenerationCounter.get() != gen -> true
            isBluetoothUnauthorized(error) -> {
                parkUnauthorizedBle(endpoint, gen)
                true
            }
            else -> false
        }
        if (stopLoop) return false
        transitionMutex.withLock {
            if (sessionGenerationCounter.get() != gen) return false
            tearDownLocked(stopSession = false, notifyRustDisconnect = true)
        }
        if (error is BondLostException) {
            activeSession.mutableConnectionState.value = RadioConnectionState.BondLost(endpoint.mac)
            return false
        }
        wakefulScheduler.awaitDelay(bleRetryDelays.backoffAt(iteration))
        return true
    }

    internal fun startWifiReconnectLocked(endpoint: RadioEndpoint.Wifi) {
        val initialCooldown = wifiRemainingCooldown(lastWifiReconnectStartSeconds, nowEpochSeconds())
        wifiInSlowBackoff = false
        reconnectUiTimeoutJob?.cancel()
        reconnectUiTimeoutJob = null
        reconnectJob?.cancel()
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (initialCooldown > Duration.ZERO) {
                    activeSession.mutableConnectionState.value = RadioConnectionState.Connecting(
                        handle = endpoint.handle,
                        isReconnecting = true,
                        attempt = 1,
                    )
                    wakefulScheduler.awaitDelay(initialCooldown)
                    if (!wantsConnection || currentEndpoint != endpoint) return@launch
                }
                val start = nowEpochSeconds()
                lastWifiReconnectStartSeconds = start
                val streakExpired = lastWifiReconnectFailureSeconds == null ||
                    start - (lastWifiReconnectFailureSeconds ?: 0.0) >= WIFI_STREAK_RESET_SECONDS
                if (streakExpired) wifiReconnectFailureStreak = 0
                var attempt = 0
                var gen = sessionGenerationCounter.get()
                while (wantsConnection && currentEndpoint == endpoint) {
                    ensureActive()
                    val fastWindowElapsed = (nowEpochSeconds() - start) > WIFI_FAST_WINDOW_SECONDS
                    attempt++
                    val streakAttempt = nextWifiStreak(
                        wifiReconnectFailureStreak,
                        lastWifiReconnectFailureSeconds,
                        nowEpochSeconds(),
                    )
                    if (fastWindowElapsed) {
                        wifiInSlowBackoff = true
                        activeSession.mutableConnectionState.value = disconnectedState()
                    } else {
                        activeSession.mutableConnectionState.value = RadioConnectionState.Connecting(
                            handle = endpoint.handle,
                            isReconnecting = true,
                            attempt = attempt,
                        )
                    }
                    gen = sessionGenerationCounter.get()
                    val outcome = suspendRunCatchingException {
                        wakeLockGuard.withOptionalWakeLock(
                            WIFI_RECONNECT_WAKE_LOCK_TAG,
                            RECONNECT_ATTEMPT_WAKE_LEASE,
                        ) {
                            wifiConnectCeremony(endpoint, gen)
                        }
                    }
                    if (outcome.isSuccess) {
                        wifiInSlowBackoff = false
                        wifiReconnectFailureStreak = 0
                        lastWifiReconnectFailureSeconds = null
                        lastWifiReconnectStartSeconds = null
                        return@launch
                    }
                    if (sessionGenerationCounter.get() != gen) return@launch
                    wifiReconnectFailureStreak = streakAttempt
                    lastWifiReconnectFailureSeconds = nowEpochSeconds()
                    transitionMutex.withLock {
                        if (sessionGenerationCounter.get() != gen) return@launch
                        gen = tearDownLocked(stopSession = false, notifyRustDisconnect = true)
                    }
                    val postAttemptElapsed = (nowEpochSeconds() - start) > WIFI_FAST_WINDOW_SECONDS
                    val backoff = when {
                        postAttemptElapsed -> {
                            wifiInSlowBackoff = true
                            activeSession.mutableConnectionState.value = disconnectedState()
                            WIFI_SLOW_RETRY_BACKOFF
                        }
                        scenePhaseKnown && !isAppActive -> WIFI_BG_BACKOFFS.backoffAt(streakAttempt - 1)
                        else -> WIFI_FG_BACKOFFS.backoffAt(streakAttempt - 1)
                    }
                    wakefulScheduler.awaitDelay(backoff)
                }
            } finally {
                if (reconnectJob === job) {
                    reconnectJob = null
                    wifiInSlowBackoff = false
                }
            }
        }
        reconnectJob = job
        job.start()
    }

    private fun restartReconnectUiTimeout(handle: String) {
        reconnectUiTimeoutJob?.cancel()
        reconnectUiTimedOut = false
        lateinit var timeoutJob: Job
        timeoutJob = scope.launch(start = CoroutineStart.LAZY) {
            wakefulScheduler.awaitDelay(BLE_MAX_CONNECTING_UI_WINDOW)
            if (reconnectUiTimeoutJob !== timeoutJob) return@launch
            if (wantsConnection && currentEndpoint?.handle == handle) {
                reconnectUiTimedOut = true
                val cur = state.value
                if (cur is RadioConnectionState.Connecting && cur.isReconnecting) {
                    activeSession.mutableConnectionState.value = disconnectedState()
                }
            }
            if (reconnectUiTimeoutJob === timeoutJob) reconnectUiTimeoutJob = null
        }
        reconnectUiTimeoutJob = timeoutJob
        timeoutJob.start()
    }

    private fun requireBleConnectAuthorization(endpoint: RadioEndpoint.Ble) {
        if (links.bluetoothConnectAuthorized()) return
        val idle = link == null && services == null
        val targetMatches = currentEndpoint == null || currentEndpoint == endpoint
        if (idle && targetMatches && currentTransportType != TransportType.WIFI) {
            wantsConnection = true
            currentEndpoint = endpoint
            currentTransportType = TransportType.BLUETOOTH
            activeSession.mutableConnectionState.value = disconnectedState()
        }
        throw BluetoothUnauthorizedException()
    }

    private suspend fun parkUnauthorizedBle(endpoint: RadioEndpoint.Ble, gen: Long) {
        transitionMutex.withLock {
            if (sessionGenerationCounter.get() != gen || currentEndpoint != endpoint) return
            tearDownLocked(stopSession = false, notifyRustDisconnect = true)
            if (currentEndpoint == endpoint) activeSession.mutableConnectionState.value = disconnectedState()
        }
    }

    suspend fun checkWifiConnectionHealth() {
        if (currentTransportType != TransportType.WIFI || state.value !is RadioConnectionState.Ready) return
        val endpoint = currentEndpoint as? RadioEndpoint.Wifi ?: return
        if (runWifiHeartbeatProbe(endpoint, sessionGenerationCounter.get()) == TcpProbeResult.FAILED) {
            handleLinkDrop(endpoint, LinkDropReason.CONNECTION_LOST, sessionGenerationCounter.get())
        }
    }

    internal fun isRustLinkBusyForHealthProbe(): Boolean {
        if (rustSyncActivityActive) return true
        val host = cachedRustHost
        return host != null && host.connectionState.value !is EngineConnectionState.Ready
    }

    internal suspend fun runWifiHeartbeatProbe(endpoint: RadioEndpoint.Wifi, expectedGen: Long): TcpProbeResult {
        if (shouldPauseWiFiHeartbeat(state.value, isRustLinkBusyForHealthProbe())) return TcpProbeResult.SKIPPED
        val liveServices = services ?: return TcpProbeResult.SKIPPED
        return suspendRunCatching {
            liveServices.getTime()
            TcpProbeResult.PROBED
        }.getOrElse { error ->
            if (shouldPauseWiFiHeartbeat(state.value, isRustLinkBusyForHealthProbe())) {
                return@getOrElse TcpProbeResult.SKIPPED
            }
            if (currentEndpoint != endpoint || sessionGenerationCounter.get() != expectedGen) {
                return@getOrElse TcpProbeResult.SKIPPED
            }
            logger.warning("WiFi heartbeat failed: ${error.message ?: error}")
            TcpProbeResult.FAILED
        }
    }

    private suspend fun wifiHeartbeatProbe(): TcpProbeResult {
        val endpoint = currentEndpoint as? RadioEndpoint.Wifi ?: return TcpProbeResult.SKIPPED
        return runWifiHeartbeatProbe(endpoint, sessionGenerationCounter.get())
    }

    suspend fun armBleReconnectIfWanted(): Boolean = transitionMutex.withLock { armBleReconnectIfWantedLocked() }

    private fun armBleReconnectIfWantedLocked(): Boolean {
        if (!links.bluetoothConnectAuthorized() || pairingInProgress) return false
        val endpoint = currentEndpoint as? RadioEndpoint.Ble ?: return false
        val armable = wantsConnection &&
            currentTransportType != TransportType.WIFI &&
            canArmBleReconnect(state.value) &&
            reconnectJob?.isActive != true
        if (armable) startBleReconnectLocked(endpoint)
        return armable
    }

    suspend fun standDownBleReconnectOnAdapterOff() = transitionMutex.withLock {
        if (currentTransportType == TransportType.WIFI) return@withLock
        val isReconnecting = state.value.let { it is RadioConnectionState.Connecting && it.isReconnecting }
        if (reconnectJob?.isActive != true && !isReconnecting) return@withLock
        cancelActiveAndReconnectLocked()
        if (!state.value.isLinkUp) {
            tearDownLocked(stopSession = false, notifyRustDisconnect = true)
            activeSession.mutableConnectionState.value = disconnectedState()
        }
    }

    suspend fun bleMacEligibleForAdapterPowerOn(): BleMac? = transitionMutex.withLock {
        if (!links.bluetoothConnectAuthorized() || pairingInProgress) return@withLock null
        if (!wantsConnection || currentTransportType == TransportType.WIFI) return@withLock null
        val endpoint = currentEndpoint as? RadioEndpoint.Ble ?: return@withLock null
        val isReconnecting = state.value.let { it is RadioConnectionState.Connecting && it.isReconnecting }
        val replaceWedged = reconnectJob?.isActive == true || isReconnecting
        if (!canArmBleReconnect(state.value) && !replaceWedged) return@withLock null
        endpoint.mac
    }

    suspend fun reconnectBleOnAdapterPowerOn(mac: BleMac) {
        val endpoint = RadioEndpoint.Ble(mac)
        val outcome = suspendRunCatching {
            val op = startSerializedOperation {
                runBleConnect(endpoint, forceFullSync = false, autoReconnect = true)
            }
            op.awaitCancellable()
        }
        if (outcome.isFailure) {
            val error = outcome.exceptionOrNull()
            if (error !is CancellationException &&
                error !is BluetoothUnauthorizedException &&
                error !is BluetoothPoweredOffException
            ) {
                armBleReconnectIfWanted()
            }
        }
    }

    suspend fun armWifiReconnectIfWanted(): Boolean = transitionMutex.withLock {
        if (pairingInProgress || !wantsConnection || currentTransportType != TransportType.WIFI) return@withLock false
        val endpoint = currentEndpoint as? RadioEndpoint.Wifi ?: return@withLock false
        if (state.value !is RadioConnectionState.Disconnected || reconnectJob?.isActive == true) return@withLock false
        startWifiReconnectLocked(endpoint)
        true
    }

    suspend fun armWifiReconnectOnWifiAvailable(): Boolean = transitionMutex.withLock {
        if (pairingInProgress || !wantsConnection || currentTransportType != TransportType.WIFI) return@withLock false
        if (state.value.isLinkUp || activeOperationJob?.isActive == true) return@withLock false
        val endpoint = currentEndpoint as? RadioEndpoint.Wifi ?: return@withLock false
        val activeFastRetry = reconnectJob?.isActive == true && !wifiInSlowBackoff
        if (activeFastRetry || (!wifiInSlowBackoff && state.value !is RadioConnectionState.Disconnected)) {
            return@withLock false
        }
        cancelActiveAndReconnectLocked()
        tearDownLocked(stopSession = false, notifyRustDisconnect = true)
        lastWifiReconnectStartSeconds = null
        startWifiReconnectLocked(endpoint)
        true
    }

    fun isBleReconnectInProgress(): Boolean =
        currentTransportType != TransportType.WIFI && reconnectJob?.isActive == true

    fun bleDiagnosticsSummary(): String = "BLE: transport=${currentTransportType?.name?.lowercase() ?: "none"}, " +
        "state=${state.value.diagnosticName()}, " +
        "servicesPresent=${services != null}, " +
        "isAutoReconnecting=${state.value.let { it is RadioConnectionState.Connecting && it.isReconnecting }}, " +
        "connectedDevice=${state.value.handle?.let(::deviceHandlePrefix) ?: "none"}"

    suspend fun persistActivateReconnectFailure(deviceId: String, error: Throwable) = persistDisconnectDiagnostic(
        "source=activate.autoReconnectFailed, device=$deviceId, " +
            "error=${error.message ?: error::class.simpleName}, intent=${connectionIntentSummary()}",
    )

    fun setAppActive(active: Boolean) {
        scenePhaseKnown = true
        isAppActive = active
        if (!active) services?.let { s -> scope.launch { s.chatPrewarmRefresher.handleEnterBackground() } }
    }

    fun setPairingInProgress(inProgress: Boolean) {
        pairingInProgress = inProgress
        if (inProgress) {
            scope.launch { suspendReconnectForPairing() }
        } else {
            scope.launch { resumeConnectionAfterPairing() }
        }
    }

    suspend fun <T> withPairingSuspended(block: suspend () -> T): T {
        val wasInProgress = pairingInProgress
        pairingInProgress = true
        suspendReconnectForPairing()
        return try {
            block()
        } finally {
            if (!wasInProgress) {
                withContext(NonCancellable) {
                    pairingInProgress = false
                    resumeConnectionAfterPairing()
                }
            }
        }
    }

    private suspend fun suspendReconnectForPairing() = transitionMutex.withLock {
        if (!pairingInProgress) return@withLock
        val abandon = state.value is RadioConnectionState.Connecting || reconnectJob?.isActive == true
        cancelActiveAndReconnectLocked()
        if (abandon && (pairingInProgress || !state.value.isLinkUp)) {
            tearDownLocked(stopSession = false, notifyRustDisconnect = true)
            activeSession.mutableConnectionState.value = disconnectedState()
        } else {
            setDisconnectedIfIdle()
        }
    }

    private suspend fun resumeConnectionAfterPairing() = transitionMutex.withLock {
        setDisconnectedIfIdle()
        val canResume = !pairingInProgress && wantsConnection && canArmBleReconnect(state.value)
        if (!canResume || reconnectJob?.isActive == true) return@withLock
        if (simulatorHandle?.let(links::isSimulatorHandle) == true) {
            scope.launch { suspendRunCatching { connectSimulator() } }
            return@withLock
        }
        when (val endpoint = currentEndpoint) {
            is RadioEndpoint.Wifi -> startWifiReconnectLocked(endpoint)
            is RadioEndpoint.Ble -> armBleReconnectIfWantedLocked()
            is RadioEndpoint.CoreBluetooth, null -> Unit
        }
    }

    suspend fun noteWantsConnection() = transitionMutex.withLock {
        wantsConnection = true
        persistConnectionIntent(ConnectionIntent.WantsConnection())
        setDisconnectedIfIdle()
    }

    suspend fun isConnectionWanted(): Boolean = transitionMutex.withLock {
        wantsConnection ||
            (
                intentStore?.restore()?.isUserDisconnected != true &&
                    preferences?.lastConnectedReconnectRadioId() != null
                )
    }

    fun isSimulatorDeviceId(id: Uuid): Boolean = links.isSimulatorDeviceId(id)

    suspend fun importIdentity(privateKey: ByteArray, expectedServices: RustHostServices): Uuid =
        identityImportMutex.withLock {
            require(privateKey.size == IDENTITY_PRIVATE_KEY_BYTES)
            if (services !== expectedServices) {
                throw MeshBridgeException(BridgeErrorCode.NOT_CONNECTED, "Session changed before identity import")
            }
            val host = rustHostProvider.awaitHost()
            val bridge = rustBridgeProvider.awaitBridge()
            ensureRustObservers(host, bridge)
            val waiter = CompletableDeferred<PushEvent.IdentityImportSucceeded>()
            identityImportDeferred = waiter
            val event = try {
                bridge.importIdentityKey(privateKey64 = privateKey)
                withTimeoutOrNull(RUST_HANDSHAKE_SYNC_TIMEOUT) { waiter.await() }
                    ?: throw MeshBridgeException(BridgeErrorCode.TIMEOUT, "Identity import timed out")
            } finally {
                if (identityImportDeferred === waiter) identityImportDeferred = null
            }
            applyRustIdentityImportSucceeded(host, event)
            radioId ?: event.radioId.toMc1Uuid()
        }

    private suspend fun applyRustIdentityImportSucceeded(
        host: RustRuntimeHost,
        event: PushEvent.IdentityImportSucceeded,
    ) {
        val endpoint = currentEndpoint ?: return
        val newRadioId = event.radioId.toMc1Uuid()
        publishRadioSession(
            host = host,
            endpoint = endpoint,
            radioId = newRadioId,
            sessionGen = sessionGenerationCounter.get(),
            publicKeyOverride = event.publicKey.toBytes(),
        )
        notifyDataChanged()
        onDeviceSynced()
    }

    suspend fun setRemoteFloodFallbackEnabled(enabled: Boolean) {
        rustHostProvider.awaitHost().dispatch(FfiSessionAction.SetRemoteFloodFallbackEnabled(enabled))
    }

    suspend fun lastDisconnectDiagnostic(): String? = preferences?.lastDisconnectDiagnostic()

    suspend fun connectionIntentSummary(): String = when {
        wantsConnection -> "wantsConnection"
        intentStore?.restore() == ConnectionIntent.UserDisconnected -> "userDisconnected"
        else -> "none"
    }

    private suspend fun persistConnectionIntent(intent: ConnectionIntent) =
        applyLastConnectionPersist({ intentStore?.persist(intent) }, logger, "Failed to persist connection intent")

    private suspend fun persistDisconnectDiagnostic(summary: String) = applyLastConnectionPersist(
        { preferences?.persistDisconnectDiagnostic(summary, nowEpochSeconds().toString()) },
        logger,
        FAILED_PERSIST_DISCONNECT_DIAGNOSTIC,
    )

    private suspend fun lastConnectionForgotten(): Boolean =
        preferences?.let { readLastConnectionForgotten(it::lastConnectedReconnectRadioId, logger::warning) } ?: false

    private suspend fun syncRustActiveConversation(host: RustRuntimeHost, radioId: Uuid) {
        val contactId = activeConversation.activeContactID()?.toFfiBytes()
        val chId = activeConversation.activeChannel()?.takeIf { it.radioID == radioId }?.channelID?.toFfiChannelId()
        val roomId = activeConversation.activeRoomMembershipID()?.toFfiBytes()
        suspendRunCatching { host.dispatch(FfiSessionAction.SetActiveConversation(contactId, chId)) }
        suspendRunCatching { host.dispatch(FfiSessionAction.SetActiveRoomMembership(roomId)) }
    }
}

internal fun RadioConnectionState.diagnosticName(): String = when (this) {
    is RadioConnectionState.Disconnected -> "DISCONNECTED"
    is RadioConnectionState.Connecting -> "CONNECTING"
    is RadioConnectionState.Syncing -> "SYNCING"
    is RadioConnectionState.Ready -> "READY"
    is RadioConnectionState.BondLost -> "DISCONNECTED"
}
