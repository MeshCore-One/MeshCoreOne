@file:OptIn(ExperimentalUuidApi::class)

package one.meshcore.transport.android

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import no.nordicsemi.kotlin.ble.client.RemoteCharacteristic
import no.nordicsemi.kotlin.ble.client.RemoteService
import no.nordicsemi.kotlin.ble.client.RemoteServices
import no.nordicsemi.kotlin.ble.client.android.CentralManager
import no.nordicsemi.kotlin.ble.client.android.ConnectionPriority
import no.nordicsemi.kotlin.ble.client.android.Peripheral
import no.nordicsemi.kotlin.ble.core.ConnectionState
import no.nordicsemi.kotlin.ble.core.WriteType
import one.meshcore.connection.LinkPeripheralState
import one.meshcore.connection.RadioEndpoint
import one.meshcore.settings.PersistentLogger
import one.meshcore.transport.BleConnectMode
import one.meshcore.transport.BleDisconnectSnapshot
import one.meshcore.transport.BleFrameReader
import one.meshcore.transport.BleLinkDefaults
import one.meshcore.transport.BluetoothUnauthorizedException
import one.meshcore.transport.CharacteristicNotFoundException
import one.meshcore.transport.FrameTooLargeException
import one.meshcore.transport.LinkDropReason
import one.meshcore.transport.MeshLink
import one.meshcore.transport.MeshLinkConnectException
import one.meshcore.transport.MeshLinkListener
import one.meshcore.transport.NotificationsNotEnabledException
import one.meshcore.transport.WakeLockGuard
import one.meshcore.transport.WriteQueuePressure
import one.meshcore.transport.WriteRequestTimeout
import one.meshcore.transport.bleDidDisconnectLine
import one.meshcore.transport.bleWriteErrorLine
import one.meshcore.transport.formatElapsedSeconds
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.Volatile
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi

@Suppress("TooGenericExceptionCaught", "TooManyFunctions", "LargeClass")
class AndroidBleMeshLink internal constructor(
    private val scope: CoroutineScope,
    private val context: Context?,
    rawDeviceId: String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    options: Options = Options(),
    private val customOpenCentralManager:
    ((address: String, autoConnect: Boolean, scope: CoroutineScope) -> CentralManager)? = null,
    private val sharedCentralManager: (() -> CentralManager)? =
        options.centralManagerProvider?.let { it::getOrCreate },
    private val subscribeRx: suspend (RemoteCharacteristic, () -> Unit) -> Flow<ByteArray> = { rx, onReady ->
        rx.subscribe { onReady() }
    },
) : MeshLink {
    constructor(
        scope: CoroutineScope,
        context: Context?,
        deviceId: String,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        options: Options = Options(),
    ) : this(
        scope = scope,
        context = context,
        rawDeviceId = deviceId,
        ioDispatcher = ioDispatcher,
        options = options,
        customOpenCentralManager = null,
    )

    val endpoint: RadioEndpoint.Ble = RadioEndpoint.Ble(rawDeviceId)
    internal val address: String get() = endpoint.macAddress

    private val gattConnectTimeoutOverride = options.gattConnectTimeoutOverride
    private val discoveryWindow = options.discoveryWindow
    private val writeTimeout = options.writeTimeout
    private val autoConnect = options.autoConnect
    private val directConnectTimeout = options.directConnectTimeout
    private val directConnectRetries = options.directConnectRetries
    private val directConnectRetryDelay = options.directConnectRetryDelay
    private val bluetoothConnectAuthorized = options.bluetoothConnectAuthorized
    private val bondEvents = options.bondEvents
    private val isBonded = options.isBonded
    private val wakeLockGuard = options.wakeLockGuard
    private val logger = PersistentLogger(scope, category = BleLinkDefaults.LOGGER_CATEGORY)

    private val connectJobLock = ReentrantLock()
    private var activeConnectAttempt: Job? = null
    private val lifecycleMutex = Mutex()

    private val centralManagerRef = AtomicReference<CentralManager?>(null)
    private val ownsCentralManager = AtomicBoolean(false)
    private val peripheralRef = AtomicReference<Peripheral?>(null)
    private val activeTxRef = AtomicReference<RemoteCharacteristic?>(null)
    private val rxCollectorJobRef = AtomicReference<Job?>(null)

    private val mutableLinkState = MutableStateFlow(LinkPeripheralState.DISCONNECTED)
    internal val linkState: StateFlow<LinkPeripheralState> = mutableLinkState.asStateFlow()

    @Volatile private var listener: MeshLinkListener? = null

    @Volatile private var lastDisconnectReason: ConnectionState.Disconnected.Reason? = null

    @Volatile private var closed = false

    private val rxNotificationsReady = AtomicBoolean(false)

    @Volatile private var activeSession: LinkSession? = null

    @Volatile private var connectedAt: TimeSource.Monotonic.ValueTimeMark? = null

    private var writeSequence: Int = 0
    private val queuePressure = WriteQueuePressure { depth, consecutive ->
        logger.warning("[BLE] Write queue pressure: depth=$depth, consecutive=$consecutive")
    }

    private class LinkSession(val connScope: CoroutineScope, val outbound: Channel<OutboundFrame>) {
        val stateMirrorJob = AtomicReference<Job?>(null)
        val writesReady = AtomicBoolean(false)
    }

    private class OutboundFrame(val bytes: ByteArray, val completion: CompletableDeferred<Boolean>)

    private sealed interface WriteAttemptResult {
        data object Acked : WriteAttemptResult
        data class RejectedBeforeSubmit(val error: FrameTooLargeException) : WriteAttemptResult
        data class LinkFailed(val cause: Throwable? = null) : WriteAttemptResult
    }

    internal val negotiatedMtu: Int?
        get() = peripheralRef.get()?.mtu?.value

    internal fun maximumWriteValueLength(writeType: WriteType): Int? =
        peripheralRef.get()?.maximumWriteValueLength(writeType)

    override val isConnected: Boolean
        get() = mutableLinkState.value == LinkPeripheralState.CONNECTED

    override fun setListener(listener: MeshLinkListener?) {
        this.listener = listener
    }

    override suspend fun connect() {
        val parentJob = currentCoroutineContext()[Job]
        lifecycleMutex.withLock {
            tearDownSessionLocked()
            if (!bluetoothConnectAuthorized()) throw BluetoothUnauthorizedException()
            require(address.isNotEmpty()) { "AndroidBleMeshLink requires a non-blank BLE MAC address" }
            val attemptJob = Job(parentJob)
            connectJobLock.withLock { activeConnectAttempt = attemptJob }
            closed = false
            lastDisconnectReason = null
            mutableLinkState.value = LinkPeripheralState.DISCONNECTED
            val connScope = CoroutineScope(
                scope.coroutineContext + ioDispatcher + SupervisorJob(scope.coroutineContext[Job]),
            )
            val outbound = Channel<OutboundFrame>(
                capacity = BleLinkDefaults.MAX_OUTBOUND_QUEUE,
                onUndeliveredElement = { undelivered ->
                    queuePressure.dequeue()
                    undelivered.bytes.fill(0)
                    undelivered.completion.complete(false)
                },
            )
            val session = LinkSession(connScope = connScope, outbound = outbound)
            activeSession = session
            try {
                withContext(attemptJob) {
                    connectUnlessBondingFails(
                        bondEvents = bondEvents,
                        disconnect = ::closePeripheralOnly,
                    ) {
                        connectAndEnableRx(session)
                    }
                }
                negotiatedMtu?.let { logger.info("[BLE] Connected with mtu: $it") }
                connectedAt = TimeSource.Monotonic.markNow()
                startWriter(session)
                session.writesReady.set(true)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { tearDownSessionLocked() }
                throw cancelled
            } catch (error: Exception) {
                val mapped = classifyNordicError(error, ::lastDisconnectReason, wrapGattAsConnectFailure = true)
                withContext(NonCancellable) { tearDownSessionLocked() }
                throw mapped
            } finally {
                connectJobLock.withLock {
                    if (activeConnectAttempt === attemptJob) activeConnectAttempt = null
                }
                attemptJob.complete()
            }
        }
    }

    override suspend fun writeFrame(bytes: ByteArray): Boolean {
        val session = activeSession ?: return false
        if (!session.writesReady.get() || !rxNotificationsReady.get() || closed) return false
        val copy = bytes.copyOf()
        val completion = CompletableDeferred<Boolean>()
        queuePressure.enqueue()
        val result = session.outbound.trySend(OutboundFrame(bytes = copy, completion = completion))
        if (result.isFailure) {
            queuePressure.dequeue()
            copy.fill(0)
            if (!result.isClosed) {
                logger.warning("[BLE] Outbound queue full (${BleLinkDefaults.MAX_OUTBOUND_QUEUE}); closing link")
                scope.launch(ioDispatcher) { tearDownInvoluntaryFailure(session) }
            }
            return false
        }
        return completion.await()
    }

    override suspend fun disconnect() {
        connectJobLock.withLock { activeConnectAttempt }?.cancel()
        lifecycleMutex.withLock { tearDownSessionLocked() }
    }

    override suspend fun setHighThroughput(enabled: Boolean) {
        val peripheral = peripheralRef.get() ?: return
        val priority = if (enabled) ConnectionPriority.HIGH else ConnectionPriority.BALANCED
        try {
            peripheral.requestConnectionPriority(priority)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    internal fun lastDisconnectError(): String? = lastDisconnectReason.toDiagnosticString()

    internal fun lastDropReason(): LinkDropReason = lastDisconnectReason.toDropReason()

    private suspend fun tearDownSessionLocked() {
        closed = true
        rxNotificationsReady.set(false)
        val session = activeSession.also { activeSession = null }
        session?.writesReady?.set(false)
        session?.stateMirrorJob?.getAndSet(null)?.cancel()
        session?.outbound?.let { outbound ->
            outbound.close()
            drainPendingOutboundFrames(outbound)
        }
        session?.connScope?.cancel()
        try {
            closePeripheralOnly()
        } finally {
            mutableLinkState.value = LinkPeripheralState.DISCONNECTED
        }
    }

    private suspend fun tearDownInvoluntaryFailure(expectedSession: LinkSession, cause: Throwable? = null) {
        withContext(NonCancellable) {
            val notification = lifecycleMutex.withLock {
                if (activeSession !== expectedSession) return@withLock null
                activeSession = null
                expectedSession.writesReady.set(false)
                val shouldNotify = rxNotificationsReady.getAndSet(false) && !closed
                closed = true
                expectedSession.stateMirrorJob.getAndSet(null)?.cancel()
                mutableLinkState.value = LinkPeripheralState.DISCONNECTED
                expectedSession.outbound.close()
                drainPendingOutboundFrames(expectedSession.outbound)
                try {
                    closePeripheralOnly()
                } finally {
                    expectedSession.connScope.cancel()
                    mutableLinkState.value = LinkPeripheralState.DISCONNECTED
                }
                if (shouldNotify) {
                    val dropReason = dropReasonForNordicError(cause, lastDisconnectReason)
                    val detail = lastDisconnectError() ?: cause?.let(::findNordicGattStatusCode)?.let { "status=$it" }
                    dropReason to bleDisconnectDumpLine(address, connectedAt, detail)
                } else {
                    null
                }
            }
            if (notification != null) {
                logger.info(notification.second)
                listener?.onDisconnected(notification.first)
            }
        }
    }

    private fun drainPendingOutboundFrames(outbound: Channel<OutboundFrame>) {
        while (true) {
            val pending = outbound.tryReceive().getOrNull() ?: break
            queuePressure.dequeue()
            pending.bytes.fill(0)
            pending.completion.complete(false)
        }
    }

    private suspend fun connectAndEnableRx(session: LinkSession) {
        val gattTimeout = gattConnectTimeoutOverride ?: BleConnectMode.gattConnectTimeout(autoConnect, isBonded())
        val (manager, peripheral) = openAndClaimPeripheral(session.connScope)
        startStateMirror(session, peripheral)
        val gattConnected = withTimeoutOrNull(gattTimeout) {
            connectPeripheral(manager, peripheral)
            true
        }
        if (gattConnected != true) {
            closePeripheralOnly()
            throw MeshLinkConnectException("connect timed out in state ${mutableLinkState.value}")
        }
        val servicesFlow = peripheral.services()
        val ready = withTimeoutOrNull(discoveryWindow) {
            val initialServices = discoverServicesWithRecovery(peripheral, servicesFlow)
            val (tx, rx) = initialServices.findNordicUartCharacteristics() ?: throw CharacteristicNotFoundException()
            activeTxRef.set(tx)
            subscribeRxWithFailureHandling(session, rx)
            true
        }
        if (ready != true) {
            closePeripheralOnly()
            throw MeshLinkConnectException("BLE discovery or RX subscribe timed out")
        }
    }

    private suspend fun openAndClaimPeripheral(connScope: CoroutineScope): Pair<CentralManager, Peripheral> {
        if (closed) throw GattDisconnectedException(lastDisconnectReason.toGattStatusOrNull())
        val (manager, owned) = openCentralManager(address, autoConnect, connScope)
        centralManagerRef.set(manager)
        ownsCentralManager.set(owned)
        val peripheral = manager.getPeripheralById(address)
            ?: throw MeshLinkConnectException("BLE peripheral unavailable for $address")
        peripheralRef.set(peripheral)
        if (closed) {
            closePeripheralOnly()
            throw GattDisconnectedException(lastDisconnectReason.toGattStatusOrNull())
        }
        return manager to peripheral
    }

    private fun openCentralManager(
        target: String,
        auto: Boolean,
        managerScope: CoroutineScope,
    ): Pair<CentralManager, Boolean> {
        customOpenCentralManager?.let { return it(target, auto, managerScope) to true }
        sharedCentralManager?.let { provider ->
            context?.let { resolveRemoteDevice(it, target) }
            return provider() to false
        }
        val appContext = checkNotNull(context) { "Android Context is required for BLE connect" }
        resolveRemoteDevice(appContext, target)
        return AndroidCentralManagerProvider.sharedFor(appContext, scope) to false
    }

    private fun resolveRemoteDevice(appContext: Context, target: String): BluetoothDevice {
        val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw MeshLinkConnectException("BluetoothAdapter unavailable")
        return try {
            adapter.getNormalizedRemoteDevice(target)
        } catch (error: SecurityException) {
            throw BluetoothUnauthorizedException(error)
        } catch (error: IllegalArgumentException) {
            throw MeshLinkConnectException("Invalid BLE handle: $target").apply { initCause(error) }
        }
    }

    private suspend fun connectPeripheral(manager: CentralManager, peripheral: Peripheral) {
        val options = if (autoConnect) {
            CentralManager.ConnectionOptions.AutoConnect(automaticallyRequestHighestValueLength = true)
        } else {
            CentralManager.ConnectionOptions.Direct(
                timeout = directConnectTimeout,
                retry = directConnectRetries,
                retryDelay = directConnectRetryDelay,
                automaticallyRequestHighestValueLength = true,
            )
        }
        try {
            manager.connect(peripheral, options)
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw MeshLinkConnectException(timeout.message ?: "BLE GATT connect timed out", timeout)
        }
    }

    private fun startStateMirror(session: LinkSession, peripheral: Peripheral) {
        val job = session.connScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var sawConnected = false
            peripheral.state.collect { connectionState ->
                if (activeSession !== session) return@collect
                when (connectionState) {
                    ConnectionState.Connected -> {
                        sawConnected = true
                        connectedAt = TimeSource.Monotonic.markNow()
                        mutableLinkState.value = LinkPeripheralState.CONNECTED
                    }
                    ConnectionState.Connecting -> mutableLinkState.value = LinkPeripheralState.CONNECTING
                    ConnectionState.Disconnecting -> mutableLinkState.value = LinkPeripheralState.DISCONNECTING
                    is ConnectionState.Disconnected -> {
                        if (connectionState.reason != null &&
                            connectionState.reason != ConnectionState.Disconnected.Reason.Success
                        ) {
                            lastDisconnectReason = connectionState.reason
                        }
                        mutableLinkState.value = LinkPeripheralState.DISCONNECTED
                        if (sawConnected) {
                            sawConnected = false
                            if (!closed) tearDownInvoluntaryFailure(session)
                        }
                    }
                }
            }
        }
        session.stateMirrorJob.getAndSet(job)?.cancel()
    }

    private suspend fun discoverServicesWithRecovery(
        peripheral: Peripheral,
        servicesFlow: StateFlow<RemoteServices>,
    ): List<RemoteService> {
        val initial = awaitFreshDiscoverySnapshot(servicesFlow, prior = null)
            ?: throw GattDisconnectedException(lastDisconnectReason.toGattStatusOrNull())
        val initialList = extractServices(initial)
        if (initialList.findNordicUartCharacteristics() == null) {
            val postRefresh = refreshCacheAndAwaitDiscovery(peripheral, servicesFlow, initial)
            if (postRefresh != null) return extractServices(postRefresh)
        }
        return initialList
    }

    private suspend fun refreshCacheAndAwaitDiscovery(
        peripheral: Peripheral,
        servicesFlow: StateFlow<RemoteServices>,
        initial: RemoteServices,
    ): RemoteServices? = coroutineScope {
        val sameFlowWaiter = async(start = CoroutineStart.UNDISPATCHED) {
            awaitFreshDiscoverySnapshot(servicesFlow, initial)
        }
        try {
            if (!tryRefreshCache(peripheral)) return@coroutineScope null
            val refreshedFlow = peripheral.services()
            val result = if (refreshedFlow !== servicesFlow) {
                sameFlowWaiter.cancel()
                awaitFreshDiscoverySnapshot(refreshedFlow, initial)
            } else {
                sameFlowWaiter.await()
            }
            result ?: throw GattDisconnectedException(lastDisconnectReason.toGattStatusOrNull())
        } finally {
            sameFlowWaiter.cancel()
        }
    }

    internal suspend fun awaitFreshDiscoverySnapshot(
        servicesFlow: StateFlow<RemoteServices>,
        prior: RemoteServices?,
        linkStateFlow: StateFlow<LinkPeripheralState> = mutableLinkState,
    ): RemoteServices? {
        var sawTransition = prior == null
        val snapshot = combine(servicesFlow, linkStateFlow) { remote, linkState ->
            when {
                linkState == LinkPeripheralState.DISCONNECTED -> null
                remote is RemoteServices.Unknown || remote is RemoteServices.Discovering -> {
                    sawTransition = true
                    Unit
                }
                remote is RemoteServices.Discovered || remote is RemoteServices.Failed -> {
                    if (sawTransition || remote != prior) remote else Unit
                }
                else -> Unit
            }
        }.first { it !== Unit }
        return snapshot as RemoteServices?
    }

    private suspend fun tryRefreshCache(peripheral: Peripheral): Boolean = try {
        peripheral.refreshCache()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun extractServices(remote: RemoteServices): List<RemoteService> = when (remote) {
        is RemoteServices.Discovered -> remote.services
        is RemoteServices.Failed -> when (remote.reason) {
            RemoteServices.Failed.Reason.EmptyResult -> emptyList()
            else -> throw MeshLinkConnectException("service discovery failed: ${remote.reason}")
        }
        RemoteServices.Unknown,
        RemoteServices.Discovering,
        -> emptyList()
    }

    private suspend fun subscribeRxWithFailureHandling(session: LinkSession, rx: RemoteCharacteristic) {
        try {
            startRxSubscription(session, rx)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw handleRxEnableFailure(error)
        }
    }

    private suspend fun startRxSubscription(session: LinkSession, rx: RemoteCharacteristic) {
        val ready = CompletableDeferred<Unit>()
        val earlyTermination = AtomicReference<Throwable?>(null)
        val job = session.connScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                subscribeRx(rx) {
                    if (activeSession === session && !closed) rxNotificationsReady.set(true)
                    ready.complete(Unit)
                }.collect { payload ->
                    if (activeSession === session && !closed) deliverNotification(payload)
                }
                val failure = MeshLinkConnectException("RX notification stream ended")
                if (!ready.isCompleted) {
                    ready.completeExceptionally(
                        NotificationsNotEnabledException("RX subscription ended before enabling notifications"),
                    )
                } else {
                    earlyTermination.compareAndSet(null, failure)
                    if (shouldTearDownRxTermination(session)) {
                        tearDownRxFailure(session, failure)
                    }
                }
            } catch (cancelled: CancellationException) {
                ready.cancel(cancelled)
                throw cancelled
            } catch (error: Exception) {
                if (!ready.isCompleted) {
                    ready.completeExceptionally(error)
                } else {
                    earlyTermination.compareAndSet(null, error)
                    if (shouldTearDownRxTermination(session)) {
                        tearDownRxFailure(session, error)
                    }
                }
            }
        }
        rxCollectorJobRef.getAndSet(job)?.cancel()
        ready.await()
        earlyTermination.get()?.let { throw it }
    }

    private fun shouldTearDownRxTermination(session: LinkSession): Boolean {
        if (activeSession !== session || closed) return false
        return rxNotificationsReady.get() && mutableLinkState.value == LinkPeripheralState.CONNECTED
    }

    private fun deliverNotification(payload: ByteArray) {
        wakeLockGuard?.acquireLease(BleLinkDefaults.BLE_RX_WAKE_LOCK_TAG, BleLinkDefaults.RX_WAKE_LOCK_LEASE)
        BleFrameReader.frameFrom(payload)?.let { listener?.onReceived(it.copyOf()) }
    }

    private suspend fun handleRxEnableFailure(error: Exception): Throwable {
        val resolved = classifyNordicError(error, ::lastDisconnectReason, rxSubscribe = true)
        if (resolved !is BluetoothUnauthorizedException) {
            runBleObserved(
                onFailure = { cleanupError ->
                    if (cleanupError !== resolved) resolved.addSuppressed(cleanupError)
                },
            ) {
                closePeripheralOnly()
            }
        }
        return resolved
    }

    private suspend fun tearDownRxFailure(session: LinkSession, error: Exception) {
        val failure = classifyNordicError(error, ::lastDisconnectReason, rxSubscribe = true)
        logger.warning("[BLE] Notification pump failed: ${failure.message ?: failure}")
        tearDownInvoluntaryFailure(session, failure)
    }

    private fun startWriter(session: LinkSession) {
        session.connScope.launch {
            runBleObserved(
                onFailure = { error ->
                    logger.warning(bleWriteErrorLine(writeSequence, error.message ?: error.toString()))
                    tearDownInvoluntaryFailure(session, error)
                },
            ) {
                for (frame in session.outbound) {
                    var dequeued = false
                    try {
                        val outcome = writeWithResponse(frame.bytes)
                        frame.bytes.fill(0)
                        queuePressure.dequeue()
                        dequeued = true
                        when (outcome) {
                            WriteAttemptResult.Acked -> frame.completion.complete(true)
                            is WriteAttemptResult.RejectedBeforeSubmit ->
                                frame.completion.completeExceptionally(outcome.error)
                            is WriteAttemptResult.LinkFailed -> {
                                tearDownInvoluntaryFailure(session, outcome.cause)
                                frame.completion.complete(false)
                                break
                            }
                        }
                    } finally {
                        frame.bytes.fill(0)
                        if (!dequeued) queuePressure.dequeue()
                        if (!frame.completion.isCompleted) frame.completion.complete(false)
                    }
                }
            }
        }
    }

    private suspend fun writeWithResponse(bytes: ByteArray): WriteAttemptResult {
        writeSequence += 1
        val seq = writeSequence
        return runBleObserved(
            onFailure = { error ->
                logger.warning(bleWriteErrorLine(seq, error.message ?: error.toString()))
                if (error is FrameTooLargeException) {
                    WriteAttemptResult.RejectedBeforeSubmit(error)
                } else {
                    WriteAttemptResult.LinkFailed(error)
                }
            },
        ) {
            val completed = WriteRequestTimeout.write(
                timeout = writeTimeout,
                onTimeout = {
                    logger.warning("[BLE] Write timeout: seq=$seq, elapsed=${writeTimeout.inWholeSeconds}s")
                },
            ) {
                writeGatt(bytes)
            }
            if (completed) WriteAttemptResult.Acked else WriteAttemptResult.LinkFailed()
        }
    }

    private fun requireActiveTx(): RemoteCharacteristic {
        if (closed || mutableLinkState.value == LinkPeripheralState.DISCONNECTED) {
            throw GattDisconnectedException(lastDisconnectReason.toGattStatusOrNull())
        }
        return activeTxRef.get() ?: throw CharacteristicNotFoundException()
    }

    private suspend fun writeGatt(bytes: ByteArray) {
        val tx = requireActiveTx()
        val writeType = WriteType.WITH_RESPONSE
        requireWithinWriteLimit(writeType, bytes.size)
        try {
            tx.write(bytes, writeType)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw mapNordicWriteError(error)
        }
    }

    private fun requireWithinWriteLimit(writeType: WriteType, frameBytes: Int) {
        val peripheralLimit = peripheralRef.get()?.maximumWriteValueLength(writeType) ?: MAX_FRAME_SIZE
        val maxPayloadBytes = minOf(peripheralLimit, MAX_FRAME_SIZE).coerceAtLeast(0)
        if (frameBytes > maxPayloadBytes) {
            throw FrameTooLargeException(frameBytes = frameBytes, maxPayloadBytes = maxPayloadBytes)
        }
    }

    private suspend fun closePeripheralOnly() {
        rxNotificationsReady.set(false)
        activeSession?.stateMirrorJob?.getAndSet(null)?.cancel()
        rxCollectorJobRef.getAndSet(null)?.cancel()
        activeTxRef.set(null)
        val peripheral = peripheralRef.getAndSet(null)
        val manager = centralManagerRef.getAndSet(null)
        val shouldCloseManager = ownsCentralManager.getAndSet(false)
        withContext(NonCancellable) {
            if (peripheral != null) {
                try {
                    peripheral.disconnect()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }
            if (manager != null && shouldCloseManager) runCatching { manager.close() }
        }
    }

    data class Options(
        val gattConnectTimeoutOverride: Duration? = null,
        val discoveryWindow: Duration = BleLinkDefaults.DEFAULT_DISCOVERY_WINDOW,
        val writeTimeout: Duration = BleLinkDefaults.DEFAULT_WRITE_TIMEOUT,
        val autoConnect: Boolean = false,
        val directConnectTimeout: Duration = DEFAULT_DIRECT_CONNECT_TIMEOUT,
        val directConnectRetries: Int = DEFAULT_DIRECT_CONNECT_RETRIES,
        val directConnectRetryDelay: Duration = DEFAULT_DIRECT_CONNECT_RETRY_DELAY,
        val bluetoothConnectAuthorized: () -> Boolean = { true },
        val bondEvents: Flow<BleBondStateEvent>? = null,
        val isBonded: () -> Boolean = { true },
        val wakeLockGuard: WakeLockGuard? = null,
        val centralManagerProvider: AndroidCentralManagerProvider? = null,
    )

    companion object {
        const val MAX_FRAME_SIZE: Int = 176
        val DEFAULT_DIRECT_CONNECT_TIMEOUT: Duration = 3.seconds
        const val DEFAULT_DIRECT_CONNECT_RETRIES: Int = 2
        val DEFAULT_DIRECT_CONNECT_RETRY_DELAY: Duration = 300.milliseconds
        val DIRECT_CONNECT_RETRY_BUDGET: Duration =
            DEFAULT_DIRECT_CONNECT_TIMEOUT * (DEFAULT_DIRECT_CONNECT_RETRIES + 1) +
                DEFAULT_DIRECT_CONNECT_RETRY_DELAY * DEFAULT_DIRECT_CONNECT_RETRIES
    }
}

private fun bleDisconnectDumpLine(
    deviceId: String,
    connectedAt: TimeSource.Monotonic.ValueTimeMark?,
    disconnectError: String?,
): String {
    val elapsed = connectedAt?.elapsedNow()?.inWholeMilliseconds ?: 0L
    val error = disconnectError ?: "none"
    return bleDidDisconnectLine(
        BleDisconnectSnapshot(
            handle = deviceId.ifEmpty { "none" },
            peripheralState = "disconnected",
            isReconnecting = false,
            phase = "ready",
            elapsedSeconds = formatElapsedSeconds(elapsed / BleLinkDefaults.MILLIS_PER_SECOND),
            error = error,
        ),
    )
}
