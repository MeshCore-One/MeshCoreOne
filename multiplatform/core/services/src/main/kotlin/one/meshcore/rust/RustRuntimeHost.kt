@file:Suppress("TooManyFunctions")

package one.meshcore.rust

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.crypto.secureRandomBytes
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.remotenode.NodePasswordLoadOutcome
import one.meshcore.remotenode.NodePasswordScope
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.rust.bridge.RustBridgeClock
import one.meshcore.rust.bridge.SystemRustBridgeClock
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.ffi.withFfiCancelToken
import one.meshcore.rust.stores.toDomainEntry
import one.meshcore.rustffi.PublicKey
import one.meshcore.rustffi.RadioId
import one.meshcore.rustffi.Seed32
import one.meshcore.settings.IdentityKeyGenerator
import one.meshcore.settings.KeyGenerationService
import one.meshcore.settings.VanityPrefix
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.RxPacketPulse
import uniffi.mc1_app.CoordinateField
import uniffi.mc1_app.EngineClock
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.IdentityReceiptFailure
import uniffi.mc1_app.OpError
import uniffi.mc1_app.PushEvent
import uniffi.mc1_app.RadioCapabilities
import uniffi.mc1_app.RadioField
import uniffi.mc1_app.TransportDirective
import uniffi.mc1_ffi.EngineStoreMutation
import uniffi.mc1_ffi.FfiCancelToken
import uniffi.mc1_ffi.FfiDeadlineUpdate
import uniffi.mc1_ffi.FfiEventBatch
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiFloodRetryObserver
import uniffi.mc1_ffi.FfiRadioWrite
import uniffi.mc1_ffi.FfiRxPacketPulse
import uniffi.mc1_ffi.FfiSecretLoadResult
import uniffi.mc1_ffi.FfiSecretStore
import uniffi.mc1_ffi.FfiSecretWriteResult
import uniffi.mc1_ffi.FfiSessionAction
import uniffi.mc1_ffi.Mc1EventObserver
import uniffi.mc1_ffi.Mc1Runtime
import uniffi.mc1_ffi.PureStoreMutation
import uniffi.mc1_ffi.generateVanityKeypair
import uniffi.mc1_store.SecretScope
import uniffi.mc1_store.WatchlistFailureEntry
import java.io.Closeable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.ContinuationInterceptor
import uniffi.mc1_codecs.BatteryInfo as RustBatteryInfo

private const val FLOOD_RETRY_BUFFER_CAPACITY = 16
private const val RX_LOG_EVENTS_CAPACITY = 256
private const val SUBSCRIBER_QUEUE_CAPACITY = 512

internal object DirtyScopeBits {
    const val MESSAGES: Int = 1 shl 0
    const val CONTACTS: Int = 1 shl 1
    const val CHANNELS: Int = 1 shl 2
    const val ROOMS: Int = 1 shl 3
    const val WATCHLIST: Int = 1 shl 4
    const val DEVICES: Int = 1 shl 5
    const val RX_LOG: Int = 1 shl 6
    const val SETTINGS: Int = 1 shl 7
}

data class DirtyScopeEpochs(
    val messages: Long = 0L,
    val contacts: Long = 0L,
    val channels: Long = 0L,
    val rooms: Long = 0L,
    val watchlist: Long = 0L,
    val devices: Long = 0L,
    val rxLog: Long = 0L,
    val settings: Long = 0L,
) {
    fun bump(scopesBits: UByte): DirtyScopeEpochs {
        val b = scopesBits.toInt()
        return copy(
            messages = if (b and DirtyScopeBits.MESSAGES != 0) messages + 1L else messages,
            contacts = if (b and DirtyScopeBits.CONTACTS != 0) contacts + 1L else contacts,
            channels = if (b and DirtyScopeBits.CHANNELS != 0) channels + 1L else channels,
            rooms = if (b and DirtyScopeBits.ROOMS != 0) rooms + 1L else rooms,
            watchlist = if (b and DirtyScopeBits.WATCHLIST != 0) watchlist + 1L else watchlist,
            devices = if (b and DirtyScopeBits.DEVICES != 0) devices + 1L else devices,
            rxLog = if (b and DirtyScopeBits.RX_LOG != 0) rxLog + 1L else rxLog,
            settings = if (b and DirtyScopeBits.SETTINGS != 0) settings + 1L else settings,
        )
    }
}

val EngineConnectionState.generationOrNull: ULong?
    get() = when (this) {
        is EngineConnectionState.Disconnected -> generation
        is EngineConnectionState.Handshaking -> generation
        is EngineConnectionState.Syncing -> generation
        is EngineConnectionState.Ready -> generation
    }

val EngineConnectionState.radioIdOrNull: RadioId?
    get() = when (this) {
        is EngineConnectionState.Syncing -> radioId
        is EngineConnectionState.Ready -> radioId
        is EngineConnectionState.Disconnected, is EngineConnectionState.Handshaking -> null
    }

val EngineConnectionState.publicKeyOrNull: PublicKey?
    get() = when (this) {
        is EngineConnectionState.Syncing -> publicKey
        is EngineConnectionState.Ready -> publicKey
        is EngineConnectionState.Disconnected, is EngineConnectionState.Handshaking -> null
    }

val EngineConnectionState.capabilitiesOrNull: RadioCapabilities?
    get() = when (this) {
        is EngineConnectionState.Syncing -> capabilities
        is EngineConnectionState.Ready -> capabilities
        is EngineConnectionState.Disconnected, is EngineConnectionState.Handshaking -> null
    }

internal fun interface TransportBatchSink {
    fun onTransportBatch(directives: List<TransportDirective>, deadlineUpdate: FfiDeadlineUpdate)
}

class RustRuntimeHost private constructor(
    internal val runtime: Mc1Runtime,
    internal val ioDispatcher: CoroutineDispatcher,
    internal val writeDispatcher: CoroutineDispatcher,
    private val clock: RustBridgeClock,
    private val transportRelay: TransportRelay,
    private val connectionStateFlow: MutableStateFlow<EngineConnectionState>,
    private val dirtyEpochsState: MutableStateFlow<DirtyScopeEpochs>,
    private val rxPacketPulsesFlow: MutableSharedFlow<RxPacketPulse>,
    private val rxLogEventsFlow: MutableSharedFlow<RxLogEntry>,
    private val subscriberHub: SubscriberHub,
    private val secretStore: NodePasswordFfiSecretStore,
    internal val eventObserver: Mc1EventObserver,
) : Closeable {
    private class TransportRelay {
        private val lock = Any()
        private var sink: TransportBatchSink? = null
        private val pending = ArrayDeque<Pair<List<TransportDirective>, FfiDeadlineUpdate>>()
        private var closed = false

        fun attach(newSink: TransportBatchSink) {
            synchronized(lock) {
                if (closed) return
                sink = newSink
                while (pending.isNotEmpty()) {
                    val (directives, deadline) = pending.removeFirst()
                    newSink.onTransportBatch(directives, deadline)
                }
            }
        }

        fun detach(target: TransportBatchSink) {
            synchronized(lock) {
                if (sink === target) sink = null
            }
        }

        fun dispatch(directives: List<TransportDirective>, deadlineUpdate: FfiDeadlineUpdate) {
            if (directives.isEmpty() && deadlineUpdate is FfiDeadlineUpdate.Unchanged) return
            synchronized(lock) {
                if (closed) return
                val active = sink
                if (active != null) {
                    active.onTransportBatch(directives, deadlineUpdate)
                } else {
                    pending.addLast(directives to deadlineUpdate)
                }
            }
        }

        fun close() {
            synchronized(lock) {
                closed = true
                sink = null
                pending.clear()
            }
        }
    }

    private class SubscriberHub {
        class Subscription {
            val queue = ArrayDeque<PushEvent>()
            val signal = Channel<Unit>(Channel.CONFLATED)

            fun isEmpty(): Boolean = queue.isEmpty()
        }

        private val lock = Any()
        private val subscribers = LinkedHashSet<Subscription>()
        private var closed = false

        fun register(): Subscription? = synchronized(lock) {
            if (closed) null else Subscription().also(subscribers::add)
        }

        fun unregister(sub: Subscription) {
            synchronized(lock) { subscribers.remove(sub) }
            sub.signal.close()
        }

        fun drain(sub: Subscription): List<PushEvent> = synchronized(lock) {
            if (sub.isEmpty()) return emptyList()
            val out = ArrayList<PushEvent>(sub.queue.size)
            while (sub.queue.isNotEmpty()) out.add(sub.queue.removeFirst())
            out
        }

        fun snapshotSubscribers(): List<Subscription> = synchronized(lock) {
            if (closed || subscribers.isEmpty()) emptyList() else subscribers.toList()
        }

        fun publishBatch(targets: List<Subscription>, events: List<PushEvent>) {
            if (targets.isEmpty()) return
            synchronized(lock) {
                if (closed) return
                for (sub in targets) {
                    if (sub in subscribers) {
                        for (event in events) {
                            if (sub.queue.size >= SUBSCRIBER_QUEUE_CAPACITY) {
                                sub.queue.removeFirst()
                            }
                            sub.queue.addLast(event)
                        }
                        sub.signal.trySend(Unit)
                    }
                }
            }
        }

        fun close() {
            val active = synchronized(lock) {
                if (closed) return
                closed = true
                subscribers.toList().also { subscribers.clear() }
            }
            active.forEach { it.signal.close() }
        }
    }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class LeasedRxLogSharedFlow(
        private val upstream: SharedFlow<RxLogEntry>,
        private val acquireLease: () -> Closeable,
    ) : SharedFlow<RxLogEntry> {
        override val replayCache: List<RxLogEntry> get() = upstream.replayCache

        override suspend fun collect(collector: FlowCollector<RxLogEntry>): Nothing {
            acquireLease().use {
                upstream.collect(collector)
            }
        }
    }

    private val closed = AtomicBoolean(false)
    private val traceTagCounter = AtomicInteger(1)
    private val inFlightAsyncOps = AtomicInteger(0)
    private val rxLogStreamingLock = Any()
    private val rxLogStreamingLeases = AtomicInteger(0)
    private val rxLogStreamingEnabledFlow = MutableStateFlow(false)
    internal val rxLogStreamingLeaseCount: Int get() = rxLogStreamingLeases.get()
    val isRxLogStreamingEnabled: StateFlow<Boolean> = rxLogStreamingEnabledFlow.asStateFlow()
    val connectionState: StateFlow<EngineConnectionState> = connectionStateFlow.asStateFlow()
    val dirtyEpochs: StateFlow<DirtyScopeEpochs> = dirtyEpochsState.asStateFlow()
    val rxPacketPulses: SharedFlow<RxPacketPulse> = rxPacketPulsesFlow.asSharedFlow()
    val rxLogEvents: SharedFlow<RxLogEntry> =
        LeasedRxLogSharedFlow(rxLogEventsFlow.asSharedFlow(), ::acquireRxLogStreamingLease)
    val events: Flow<PushEvent> = flow {
        val sub = subscriberHub.register() ?: return@flow
        try {
            for (ignored in sub.signal) {
                for (event in subscriberHub.drain(sub)) emit(event)
            }
            for (event in subscriberHub.drain(sub)) emit(event)
        } finally {
            subscriberHub.unregister(sub)
        }
    }

    internal fun attachTransportSink(sink: TransportBatchSink) = transportRelay.attach(sink)
    internal fun detachTransportSink(sink: TransportBatchSink) = transportRelay.detach(sink)

    fun nextTraceTag(): UInt = traceTagCounter.getAndIncrement().toUInt()
    val hasActiveOps: Boolean get() = inFlightAsyncOps.get() > 0
    fun nowMonotonicMs(): ULong = clock.monotonicMs()
    fun nowUnixSecs(): UInt = clock.unixSeconds()
    fun currentClock(): EngineClock = EngineClock(clock.monotonicMs(), clock.unixSeconds())

    suspend fun <T> runBlockingIo(block: (Mc1Runtime) -> T): T = runBlockingOn(ioDispatcher, block)
    suspend fun <T> runBlockingWrite(block: (Mc1Runtime) -> T): T = runBlockingOn(writeDispatcher, block)
    suspend fun <T> runBlockingOn(dispatcher: CoroutineDispatcher, block: (Mc1Runtime) -> T): T =
        withContext(dispatcher) { withOpenRuntime(block) }

    suspend fun fetchWatchlistFailures(radioId: RadioId): List<WatchlistFailureEntry> =
        runBlockingIo { it.fetchWatchlistFailures(radioId) }

    suspend fun applyPureStoreMutation(mutation: PureStoreMutation) =
        runBlockingWrite { it.applyPureStoreMutation(mutation) }

    suspend fun applyEngineMutation(mutation: EngineStoreMutation) =
        runBlockingWrite { it.applyEngineMutation(mutation, nowMonotonicMs(), nowUnixSecs()) }

    suspend fun dispatch(action: FfiSessionAction) =
        runBlockingWrite { it.dispatchSessionAction(action, currentClock()) }

    fun acquireRxLogStreamingLease(): Closeable {
        if (closed.get()) return Closeable {}
        synchronized(rxLogStreamingLock) {
            if (closed.get()) return Closeable {}
            if (rxLogStreamingLeases.incrementAndGet() == 1) {
                setRxLogStreamingEnabledSafely(true)
            }
        }
        val released = AtomicBoolean(false)
        return Closeable {
            if (!released.compareAndSet(false, true)) return@Closeable
            synchronized(rxLogStreamingLock) {
                val remaining = rxLogStreamingLeases.decrementAndGet()
                if (remaining == 0 && !closed.get()) {
                    setRxLogStreamingEnabledSafely(false)
                }
            }
        }
    }

    private fun setRxLogStreamingEnabledSafely(enabled: Boolean) {
        if (closed.get()) return
        try {
            runtime.setRxLogStreamingEnabled(enabled)
            rxLogStreamingEnabledFlow.value = enabled
        } catch (error: IllegalStateException) {
            if (!closed.get()) throw error
        }
    }

    fun clearDiagnosticsLogRing() {
        if (closed.get()) return
        try {
            runtime.clearDiagnosticsLogRing()
        } catch (error: IllegalStateException) {
            if (!closed.get()) throw error
        }
    }

    // UniFFI async continuations resume on the Rust worker thread; an unconfined dispatcher would re-enter
    // rust_future_poll from inside waker.wake() while the worker holds UniFFI's internal future lock.
    suspend fun <T> runAsyncOp(block: suspend (Mc1Runtime, EngineClock) -> T): T {
        if (closed.get()) throw CancellationException("RustRuntimeHost closed")
        inFlightAsyncOps.incrementAndGet()
        return try {
            val ctx = currentCoroutineContext()
            val dispatcher = ctx[ContinuationInterceptor] as? CoroutineDispatcher
            if (dispatcher == null || !dispatcher.isDispatchNeeded(ctx)) {
                withContext(Dispatchers.Default) { block(runtime, currentClock()) }
            } else {
                block(runtime, currentClock())
            }
        } catch (error: FfiException.Closed) {
            throw CancellationException("RustRuntimeHost closed", error)
        } catch (error: IllegalStateException) {
            throw if (closed.get()) CancellationException("RustRuntimeHost closed", error) else error
        } finally {
            inFlightAsyncOps.decrementAndGet()
        }
    }

    @Suppress("SwallowedException")
    internal suspend inline fun <T> execOp(
        crossinline errorMapper: (FfiException) -> Throwable = FfiException::toException,
        crossinline block: suspend (Mc1Runtime, EngineClock) -> T,
    ): T = try {
        runAsyncOp { rt, c -> block(rt, c) }
    } catch (error: FfiException) {
        throw errorMapper(error)
    }

    internal suspend fun applyRadioWrite(write: FfiRadioWrite) = execOp { rt, c -> rt.applyRadioWrite(write, c) }

    suspend fun <T> runCancellableIo(block: (Mc1Runtime, FfiCancelToken) -> T): T =
        runCancellableOn(ioDispatcher, block)

    suspend fun <T> runCancellableOn(dispatcher: CoroutineDispatcher, block: (Mc1Runtime, FfiCancelToken) -> T): T =
        try {
            withFfiCancelToken(dispatcher) { cancel -> withOpenRuntime { block(it, cancel) } }
        } catch (error: FfiException.Cancelled) {
            throw CancellationException("Rust FFI operation cancelled", error)
        }

    internal inline fun <T> withOpenRuntime(block: (Mc1Runtime) -> T): T {
        if (closed.get()) throw FfiException.Closed()
        return try {
            block(runtime)
        } catch (error: IllegalStateException) {
            if (closed.get()) throw FfiException.Closed() else throw error
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun <T> observeScope(epochSelector: (DirtyScopeEpochs) -> Long, loader: (Mc1Runtime) -> T): Flow<T> = dirtyEpochs
        .map(epochSelector)
        .distinctUntilChanged()
        .mapLatest { withContext(ioDispatcher) { withOpenRuntime(loader) } }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(rxLogStreamingLock) {
            rxLogStreamingEnabledFlow.value = false
        }
        connectionStateFlow.value = EngineConnectionState.Disconnected(null, null)
        secretStore.close()
        transportRelay.close()
        subscriberHub.close()
        runtime.shutdown()
        runtime.close()
    }

    companion object {
        fun open(
            dbDir: String,
            stagingDir: String,
            ioDispatcher: CoroutineDispatcher,
            writeDispatcher: CoroutineDispatcher = ioDispatcher,
            secretStoreDispatcher: CoroutineDispatcher = Dispatchers.IO,
            clock: RustBridgeClock = SystemRustBridgeClock(),
            passwordStore: NodePasswordStore? = null,
        ): RustRuntimeHost {
            val transportRelay = TransportRelay()
            val connectionStateFlow = MutableStateFlow<EngineConnectionState>(
                EngineConnectionState.Disconnected(null, null),
            )
            val dirtyEpochs = MutableStateFlow(DirtyScopeEpochs())
            val rxPacketPulsesFlow = MutableSharedFlow<RxPacketPulse>(
                extraBufferCapacity = RX_LOG_EVENTS_CAPACITY,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
            val rxLogEventsFlow = MutableSharedFlow<RxLogEntry>(
                extraBufferCapacity = RX_LOG_EVENTS_CAPACITY,
                onBufferOverflow = BufferOverflow.SUSPEND,
            )
            val subscriberHub = SubscriberHub()
            val observer = object : Mc1EventObserver {
                override fun onEvents(batch: FfiEventBatch) {
                    transportRelay.dispatch(batch.transportControl, batch.deadlineUpdate)
                    // Snapshot subscribers before updating StateFlows so waiters woken by a transition
                    // never receive events from that same batch.
                    val targets = subscriberHub.snapshotSubscribers()
                    var dirtyBits = batch.dirtyScopesBits.toInt()
                    var nonRxEvents: MutableList<PushEvent>? = null
                    for (event in batch.events) {
                        if (event is PushEvent.ConnectionStateChanged) connectionStateFlow.value = event.v1
                        if (event !is PushEvent.RxLogEntryRecorded) {
                            if (nonRxEvents == null) nonRxEvents = ArrayList(batch.events.size)
                            nonRxEvents.add(event)
                        }
                    }
                    for (pulse in batch.rxPulses) {
                        if (rxPacketPulsesFlow.subscriptionCount.value > 0) {
                            rxPacketPulsesFlow.tryEmit(pulse.toDomainPulse())
                        }
                    }
                    for (entry in batch.rxLogEntries) {
                        if (rxLogEventsFlow.subscriptionCount.value > 0 &&
                            !rxLogEventsFlow.tryEmit(entry.toDomainEntry())
                        ) {
                            dirtyBits = dirtyBits or DirtyScopeBits.RX_LOG
                        }
                    }
                    if (dirtyBits != 0) {
                        dirtyEpochs.update { it.bump(dirtyBits.toUByte()) }
                    }
                    nonRxEvents?.let { subscriberHub.publishBatch(targets, it) }
                }
            }
            val secretStore = NodePasswordFfiSecretStore(passwordStore, secretStoreDispatcher)

            @Suppress("TooGenericExceptionCaught")
            val runtime = try {
                Mc1Runtime.open(dbDir, stagingDir, observer, secretStore)
            } catch (error: Throwable) {
                secretStore.close()
                throw error
            }
            return RustRuntimeHost(
                runtime,
                ioDispatcher,
                writeDispatcher,
                clock,
                transportRelay,
                connectionStateFlow,
                dirtyEpochs,
                rxPacketPulsesFlow,
                rxLogEventsFlow,
                subscriberHub,
                secretStore,
                observer,
            )
        }
    }
}

private class NodePasswordFfiSecretStore(
    private val passwordStore: NodePasswordStore?,
    secretStoreDispatcher: CoroutineDispatcher,
) : FfiSecretStore,
    Closeable {
    private val scope = CoroutineScope(SupervisorJob() + secretStoreDispatcher)

    @Suppress("TooGenericExceptionCaught")
    private fun <T> awaitSuspend(block: suspend () -> T): T {
        val future = CompletableFuture<T>()
        scope.launch {
            try {
                future.complete(block())
            } catch (error: Throwable) {
                future.completeExceptionally(error)
            }
        }.invokeOnCompletion { cause ->
            if (cause != null) {
                future.completeExceptionally(cause)
            } else if (!future.isDone) {
                future.completeExceptionally(CancellationException("NodePasswordFfiSecretStore closed"))
            }
        }
        return try {
            future.get()
        } catch (error: ExecutionException) {
            throw (error.cause ?: error)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun loadSecret(scope: SecretScope, publicKey: PublicKey): FfiSecretLoadResult {
        val store = passwordStore ?: return FfiSecretLoadResult.NotFound
        val rawKey = publicKey.toBytes()
        val domainScope = scope.toDomainScope()
        return try {
            when (val r = awaitSuspend { store.retrievePasswordOutcome(domainScope, rawKey) }) {
                is NodePasswordLoadOutcome.Found -> FfiSecretLoadResult.Found(r.password.encodeToByteArray())
                NodePasswordLoadOutcome.NotFound -> FfiSecretLoadResult.NotFound
                NodePasswordLoadOutcome.DeviceLocked -> FfiSecretLoadResult.DeviceLocked
                is NodePasswordLoadOutcome.IoError -> FfiSecretLoadResult.IoError(r.reason)
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            FfiSecretLoadResult.IoError(error.message ?: "Interrupted")
        } catch (error: Throwable) {
            FfiSecretLoadResult.IoError(error.message ?: error::class.simpleName.orEmpty())
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun runWrite(block: suspend () -> Unit): FfiSecretWriteResult = try {
        awaitSuspend(block)
        FfiSecretWriteResult.Ok
    } catch (_: RemoteNodeError.DeviceLocked) {
        FfiSecretWriteResult.DeviceLocked
    } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        FfiSecretWriteResult.IoError(error.message ?: "Interrupted")
    } catch (error: Throwable) {
        FfiSecretWriteResult.IoError(error.message ?: error::class.simpleName.orEmpty())
    }

    override fun saveSecret(scope: SecretScope, publicKey: PublicKey, secretUtf8: ByteArray): FfiSecretWriteResult =
        try {
            val store = passwordStore
            if (store == null) {
                FfiSecretWriteResult.Ok
            } else {
                val rawKey = publicKey.toBytes()
                val domainScope = scope.toDomainScope()
                runWrite { store.storePassword(domainScope, rawKey, secretUtf8.decodeToString()) }
            }
        } finally {
            secretUtf8.fill(0)
        }

    override fun deleteSecret(scope: SecretScope, publicKey: PublicKey): FfiSecretWriteResult {
        val store = passwordStore ?: return FfiSecretWriteResult.Ok
        val rawKey = publicKey.toBytes()
        val domainScope = scope.toDomainScope()
        return runWrite { store.deletePassword(domainScope, rawKey) }
    }

    override fun close() = scope.cancel()
}

internal fun SecretScope.toDomainScope(): NodePasswordScope = when (this) {
    SecretScope.ROOM_MEMBER -> NodePasswordScope.ROOM_MEMBER
    SecretScope.REMOTE_ADMIN -> NodePasswordScope.REMOTE_ADMIN
}

internal fun <T> RustRuntimeHostProvider.observeDistinct(
    epoch: (DirtyScopeEpochs) -> Long,
    loader: (Mc1Runtime) -> T,
): Flow<T> = flow { emitAll(awaitHost().observeScope(epoch, loader).distinctUntilChanged()) }

fun interface RustRuntimeHostProvider {
    suspend fun awaitHost(): RustRuntimeHost
}

object RustIdentityKeyGenerator : IdentityKeyGenerator {
    @Suppress("ThrowsCount")
    override suspend fun generateIdentity(hexPrefix: String?): KeyGenerationService.GeneratedIdentity {
        val cleaned = hexPrefix?.trim().orEmpty()
        if (cleaned.isNotEmpty()) {
            when (VanityPrefix.validate(cleaned)) {
                VanityPrefix.Validation.Reserved -> throw KeyGenerationService.Error.ReservedPrefix
                VanityPrefix.Validation.InvalidLength, VanityPrefix.Validation.InvalidHex,
                -> throw IllegalArgumentException("Invalid vanity prefix: $cleaned")
                VanityPrefix.Validation.Ok -> Unit
            }
        }
        return try {
            withFfiCancelToken(Dispatchers.Default) { cancel ->
                val seed = secureRandomBytes(KeyGenerationService.SEED_SIZE)
                try {
                    val g = generateVanityKeypair(Seed32.fromBytes(seed), cleaned.ifEmpty { null }, cancel)
                    KeyGenerationService.GeneratedIdentity(g.expandedPrivateKey, g.publicKey.toBytes())
                } finally {
                    seed.fill(0)
                }
            }
        } catch (error: FfiException.Cancelled) {
            throw CancellationException("Identity generation cancelled", error)
        } catch (_: FfiException.Keygen) {
            throw KeyGenerationService.Error.MaxAttemptsExceeded
        }
    }
}

internal suspend fun <T> withFloodRetryObserver(
    onRetryingViaFlood: (suspend () -> Unit)?,
    block: suspend (FfiFloodRetryObserver?) -> T,
): T {
    if (onRetryingViaFlood == null) return block(null)
    return coroutineScope {
        val signals = Channel<Unit>(FLOOD_RETRY_BUFFER_CAPACITY, BufferOverflow.DROP_OLDEST)
        val listener = object : FfiFloodRetryObserver {
            override fun onRetryingViaFlood() {
                signals.trySend(Unit)
            }
        }
        val forwarder = launch(start = CoroutineStart.UNDISPATCHED) {
            for (signal in signals) onRetryingViaFlood()
        }
        try {
            block(listener)
        } finally {
            signals.close()
            forwarder.cancel()
        }
    }
}

internal fun RustBatteryInfo.toDomain(): BatteryInfo =
    BatteryInfo(levelMv.toInt(), storage?.usedKb?.toLong(), storage?.totalKb?.toLong())

private fun FfiRxPacketPulse.toDomainPulse(): RxPacketPulse = RxPacketPulse(
    radioID = radioId.toMc1Uuid(),
    entryId = entryId.toMc1Uuid(),
    receivedAtEpochMs = receivedAtMs,
)

@Suppress("CyclomaticComplexMethod")
fun FfiException.toMeshBridgeException(): MeshBridgeException = when (this) {
    is FfiException.Op -> error.toMeshBridgeException()
    is FfiException.NotConnected -> MeshBridgeException(BridgeErrorCode.NOT_CONNECTED, "Not connected", this)
    is FfiException.Closed -> MeshBridgeException(BridgeErrorCode.CONNECTION_LOST, "Connection lost", this)
    is FfiException.DeviceLocked -> MeshBridgeException(BridgeErrorCode.DEVICE_LOCKED, "Device is locked", this)
    is FfiException.Cancelled -> MeshBridgeException(BridgeErrorCode.CANCELLED, "Cancelled", this)
    is FfiException.InvalidArgument -> MeshBridgeException(BridgeErrorCode.INVALID_INPUT, detail, this)
    is FfiException.InvalidState -> MeshBridgeException(BridgeErrorCode.INVALID_RESPONSE, detail, this)
    is FfiException.MessageTooLong -> MeshBridgeException(
        BridgeErrorCode.DATA_TOO_LARGE,
        "Message too long ($actual > $max bytes)",
        this,
        dataTooLargeActual = actual.toInt(),
        dataTooLargeMax = max.toInt(),
    )
    is FfiException.FrameTooLarge -> MeshBridgeException(
        BridgeErrorCode.DATA_TOO_LARGE,
        "Frame too large ($actual > $max bytes)",
        this,
        dataTooLargeActual = actual.toInt(),
        dataTooLargeMax = max.toInt(),
    )
    is FfiException.ChannelDataUnsupported -> MeshBridgeException(
        BridgeErrorCode.FEATURE_DISABLED,
        "Channel data requires firmware version 11 or newer",
        this,
    )
    is FfiException.NotFound -> MeshBridgeException(BridgeErrorCode.CONTACT_NOT_FOUND, detail, this)
    is FfiException.Crypto -> MeshBridgeException(BridgeErrorCode.SIGNING_FAILED, detail, this)
    is FfiException.Session -> MeshBridgeException(BridgeErrorCode.SESSION_NOT_STARTED, detail, this)
    is FfiException.Io -> MeshBridgeException(BridgeErrorCode.TRANSPORT_SEND_FAILED, detail, this)
    is FfiException.Storage -> MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, detail, this)
    is FfiException.DiskFull -> MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, "Disk full", this)
    is FfiException.RadioConnected ->
        MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, "Radio is connected", this)
    is FfiException.BackgroundDrainTimeout -> MeshBridgeException(
        BridgeErrorCode.TIMEOUT,
        "Background drain timed out with $activeReaders active reader(s)",
        this,
    )
    is FfiException.UnsupportedSchemaVersion -> MeshBridgeException(
        BridgeErrorCode.COMMAND_FAILED,
        "Unsupported schema version $found (max supported $maxSupported)",
        this,
    )
    is FfiException.RadioErasePending ->
        MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, "Radio erase pending", this)
    is FfiException.VirtualLocalCliNotAllowed ->
        MeshBridgeException(BridgeErrorCode.INVALID_INPUT, "Virtual local CLI contact not allowed", this)
    is FfiException.BackupFileTooLarge -> MeshBridgeException(
        BridgeErrorCode.DATA_TOO_LARGE,
        "Backup file exceeds limit ($actualBytes > $maxBytes bytes)",
        this,
    )
    is FfiException.BackupDecompressedTooLarge -> MeshBridgeException(
        BridgeErrorCode.DATA_TOO_LARGE,
        "Decompressed backup exceeds limit ($maxBytes bytes)",
        this,
    )
    is FfiException.BackupUnsupportedVersion -> MeshBridgeException(
        BridgeErrorCode.COMMAND_FAILED,
        "Unsupported backup version $found (max supported $maxSupported)",
        this,
    )
    is FfiException.BackupCorruptedManifest ->
        MeshBridgeException(BridgeErrorCode.PARSE_ERROR, "Corrupted backup manifest", this)
    is FfiException.BackupInvalidFile -> MeshBridgeException(BridgeErrorCode.PARSE_ERROR, detail, this)
    is FfiException.Backup -> MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, detail, this)
    is FfiException.Keygen -> MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, detail, this)
    is FfiException.KeygenInvalidPrefix -> MeshBridgeException(BridgeErrorCode.INVALID_INPUT, detail, this)
    is FfiException.KeygenReservedPrefix -> MeshBridgeException(BridgeErrorCode.INVALID_INPUT, detail, this)
}

internal fun FfiException.toException(): Exception = when (this) {
    is FfiException.Cancelled -> CancellationException("Operation cancelled", this)
    is FfiException.Op -> error.toException()
    else -> toMeshBridgeException()
}

@Suppress("CyclomaticComplexMethod")
internal fun OpError.toMeshBridgeException(): MeshBridgeException = when (this) {
    OpError.NotConnected -> MeshBridgeException(BridgeErrorCode.NOT_CONNECTED, "Not connected")
    OpError.ConnectionLost -> MeshBridgeException(BridgeErrorCode.CONNECTION_LOST, "Connection lost")
    OpError.DeviceLocked -> MeshBridgeException(BridgeErrorCode.DEVICE_LOCKED, "Device is locked")
    OpError.Cancelled -> MeshBridgeException(BridgeErrorCode.CANCELLED, "Cancelled")
    OpError.Timeout -> MeshBridgeException(BridgeErrorCode.TIMEOUT, "Timeout")
    OpError.Busy -> MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, "Operation already in progress")
    OpError.InvalidInput -> MeshBridgeException(BridgeErrorCode.INVALID_INPUT, "Invalid parameter")
    OpError.InvalidResponse -> MeshBridgeException(BridgeErrorCode.INVALID_RESPONSE, "Invalid response")
    OpError.ParseError -> MeshBridgeException(BridgeErrorCode.PARSE_ERROR, "Parse error")
    OpError.FeatureDisabled -> MeshBridgeException(BridgeErrorCode.FEATURE_DISABLED, "Feature disabled")
    OpError.PowerOffUnsupported ->
        MeshBridgeException(BridgeErrorCode.FEATURE_DISABLED, "Power off is not supported by this device")
    OpError.WriteRejected -> MeshBridgeException(BridgeErrorCode.TRANSPORT_SEND_FAILED, "Write rejected")
    OpError.WriteFailed -> MeshBridgeException(BridgeErrorCode.TRANSPORT_SEND_FAILED, "Write failed")
    is OpError.DeviceError ->
        MeshBridgeException(BridgeErrorCode.DEVICE_ERROR, "Device error $code", firmwareErrorCode = code.toInt())
    is OpError.DataTooLarge -> MeshBridgeException(
        BridgeErrorCode.DATA_TOO_LARGE,
        "Data too large ($len > $max)",
        dataTooLargeActual = len.toInt(),
        dataTooLargeMax = max.toInt(),
    )
    is OpError.StorageError -> MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, v1)
    OpError.SessionNotFound -> MeshBridgeException(BridgeErrorCode.SESSION_NOT_STARTED, "Session not found")
    OpError.ContactNotFound -> MeshBridgeException(BridgeErrorCode.CONTACT_NOT_FOUND, "Contact not found")
    OpError.ChannelNotSlotted ->
        MeshBridgeException(BridgeErrorCode.INVALID_INPUT, "Channel is not assigned to a radio slot")
    OpError.PermissionDenied -> MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, "Permission denied")
    OpError.InvalidPasswordLength -> MeshBridgeException(BridgeErrorCode.INVALID_INPUT, "Invalid password length")
    OpError.PasswordNotFound -> MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, "Password not found")
    OpError.MessageTooLong -> MeshBridgeException(BridgeErrorCode.DATA_TOO_LARGE, "Message is too long")
    OpError.RadioContactsFull -> MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, "Radio contact table is full")
    is OpError.LoginFailed -> MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, v1)
    OpError.FloodRouted -> MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, "Route fell back to flood")
    is OpError.Preempted ->
        MeshBridgeException(BridgeErrorCode.PREEMPTED, "Preempted", afterHandOff = afterHandOff)
    OpError.InvalidSensorSetting -> MeshBridgeException(BridgeErrorCode.INVALID_INPUT, "Invalid sensor setting")
    OpError.SensorSettingRejected ->
        MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, "Sensor setting was rejected")
    OpError.SensorOutcomeUnknown ->
        MeshBridgeException(BridgeErrorCode.INVALID_RESPONSE, "Sensor operation outcome is unknown")
    OpError.RemoveFromWatchlistBeforeUnfavorite -> MeshBridgeException(
        BridgeErrorCode.INVALID_INPUT,
        "Remove contact from watchlist before unfavoriting",
    )
    OpError.VirtualLocalCliNotAllowed ->
        MeshBridgeException(BridgeErrorCode.INVALID_INPUT, "Virtual local CLI contact not allowed")
    is OpError.RadioCliRejected -> MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, v1)
    is OpError.InvalidChannelSecret -> MeshBridgeException(
        BridgeErrorCode.INVALID_INPUT,
        "Channel $index secret has invalid hex length ($hexLength)",
    )
    is OpError.InvalidContactPublicKey -> MeshBridgeException(
        BridgeErrorCode.INVALID_INPUT,
        "Contact $name has an invalid public key",
    )
    is OpError.InvalidPathHashMode -> MeshBridgeException(
        BridgeErrorCode.INVALID_INPUT,
        "Contact $name has an invalid path hash mode ($mode)",
    )
    is OpError.InvalidPrivateKey -> MeshBridgeException(
        BridgeErrorCode.INVALID_INPUT,
        "Private key has invalid hex length ($hexLength)",
    )
    is OpError.InvalidRadioSettings -> MeshBridgeException(
        BridgeErrorCode.INVALID_INPUT,
        "Invalid radio setting: ${field.describe()}",
    )
    is OpError.NoAvailableChannelSlot -> MeshBridgeException(
        BridgeErrorCode.COMMAND_FAILED,
        "No available channel slot for $name",
    )
    is OpError.InvalidCoordinate -> MeshBridgeException(
        BridgeErrorCode.INVALID_INPUT,
        "Invalid coordinate: ${field.describe()}",
    )
    is OpError.InvalidOutPath -> MeshBridgeException(
        BridgeErrorCode.INVALID_INPUT,
        "Contact $name has an invalid outbound path",
    )
    is OpError.ContactCapacityExceeded -> MeshBridgeException(
        BridgeErrorCode.COMMAND_FAILED,
        "Need $needed contact slots, but only $available are available",
    )
    is OpError.IdentityImportFailed -> v1.toMeshBridgeException()
}

private fun RadioField.describe(): String = when (this) {
    RadioField.FREQUENCY -> "frequency"
    RadioField.BANDWIDTH -> "bandwidth"
    RadioField.SPREADING_FACTOR -> "spreading factor"
    RadioField.CODING_RATE -> "coding rate"
    RadioField.TX_POWER -> "TX power"
}

private fun CoordinateField.describe(): String = when (this) {
    CoordinateField.PositionLatitude -> "latitude"
    CoordinateField.PositionLongitude -> "longitude"
    is CoordinateField.ContactLatitude -> "latitude for $name"
    is CoordinateField.ContactLongitude -> "longitude for $name"
}

internal fun IdentityReceiptFailure.toMeshBridgeException(): MeshBridgeException = when (this) {
    is IdentityReceiptFailure.StaleSource ->
        MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, "Identity import failed: stale source")
    is IdentityReceiptFailure.DeviceError ->
        MeshBridgeException(
            BridgeErrorCode.DEVICE_ERROR,
            "Device error $code",
            firmwareErrorCode = code.toInt(),
        )
    is IdentityReceiptFailure.FeatureDisabled ->
        MeshBridgeException(BridgeErrorCode.FEATURE_DISABLED, "Feature disabled")
    is IdentityReceiptFailure.IdentityImportFailed ->
        MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, "Identity import failed")
}

internal fun OpError.toException(): Exception = when (this) {
    OpError.Cancelled -> CancellationException("Operation cancelled")
    is OpError.RadioCliRejected -> IllegalStateException("Radio CLI rejected: $v1")
    OpError.PowerOffUnsupported -> MeshBridgeException(BridgeErrorCode.FEATURE_DISABLED, "Power off unsupported")
    else -> toMeshBridgeException()
}
