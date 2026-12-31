@file:Suppress("TooManyFunctions")

package one.meshcore.rust.bridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.connection.RadioEndpoint
import one.meshcore.model.Uuid
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.TransportBatchSink
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.stores.toFfiEndpoint
import one.meshcore.rust.toMeshBridgeException
import one.meshcore.rustffi.RadioId
import one.meshcore.settings.PersistentLogger
import one.meshcore.transport.BleLinkDefaults
import one.meshcore.transport.BondLostException
import one.meshcore.transport.FrameTooLargeException
import one.meshcore.transport.LinkDropReason
import one.meshcore.transport.MeshLink
import one.meshcore.transport.MeshLinkConnectException
import one.meshcore.transport.MeshLinkListener
import one.meshcore.transport.WakeLockGuard
import one.meshcore.transport.WakefulScheduler
import one.meshcore.transport.withOptionalWakeLock
import uniffi.mc1_app.EngineClock
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.TransportDirective
import uniffi.mc1_app.WriteOutcome
import uniffi.mc1_ffi.FfiDeadlineUpdate
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiSessionAction
import uniffi.mc1_ffi.Mc1Runtime
import uniffi.mc1_store.BluetoothAddress
import uniffi.mc1_store.CheckpointReport
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import uniffi.mc1_app.LinkDropReason as FfiLinkDropReason

class RustEngineBridge(
    private val host: RustRuntimeHost,
    private val wakefulScheduler: WakefulScheduler,
    private val clock: RustBridgeClock,
    private val ioDispatcher: CoroutineDispatcher,
    private val scope: CoroutineScope,
    private val wakeLockGuard: WakeLockGuard? = null,
    private val onRemovePairing: (suspend (radioId: RadioId, bluetoothAddress: BluetoothAddress?) -> Unit)? = null,
    private val onWarning: ((String) -> Unit)? = null,
) : Closeable {
    private val logger = PersistentLogger(scope, category = "RustEngineBridge")
    private fun logWarning(message: String) {
        onWarning?.invoke(message) ?: logger.warning(message)
    }

    private class ActiveLink(val link: MeshLink, val generation: CompletableDeferred<ULong> = CompletableDeferred()) {
        val state = AtomicInteger(STATE_ATTACHING)
        val abortedDropReason = AtomicReference<LinkDropReason?>(null)
        val disconnectedReported = AtomicBoolean(false)

        @OptIn(ExperimentalCoroutinesApi::class)
        fun generationOrNull(): ULong? =
            if (generation.isCompleted && !generation.isCancelled) generation.getCompleted() else null

        companion object {
            const val STATE_ATTACHING = 0
            const val STATE_ATTACHED = 1
            const val STATE_ABORTED = 2
        }
    }

    private sealed interface InboundSignal {
        data class Frame(val holder: ActiveLink, val bytes: ByteArray) : InboundSignal
        data class Dropped(val holder: ActiveLink, val reason: LinkDropReason) : InboundSignal
    }

    private val closed = AtomicBoolean(false)
    private val activeLink = AtomicReference<ActiveLink?>(null)
    private val cancelledWrites = ConcurrentHashMap.newKeySet<Pair<ULong, ULong>>()
    private val outboundQueue = Channel<TransportDirective.SendFrame>(BleLinkDefaults.MAX_INBOUND_QUEUE)
    private val inboundQueue = Channel<InboundSignal>(BleLinkDefaults.MAX_INBOUND_QUEUE)
    private val teardownScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val closeLock = Any()

    private val mutablePairingRemovalSettled = MutableSharedFlow<Uuid>(
        replay = PAIRING_REMOVAL_REPLAY,
        extraBufferCapacity = PAIRING_REMOVAL_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val pairingRemovalSettled: SharedFlow<Uuid> = mutablePairingRemovalSettled.asSharedFlow()
    val hasPairingRemovalHandler: Boolean get() = onRemovePairing != null
    val connectionState: StateFlow<EngineConnectionState> = host.connectionState
    private val timerLock = Any()
    private var timerJob: Job? = null
    private val transportSink = TransportBatchSink { directives, deadlineUpdate ->
        handleTransportBatch(directives, deadlineUpdate)
    }
    private val outboundJob = scope.launch(ioDispatcher) {
        for (f in outboundQueue) {
            runLoopStep("outbound") { dispatchOutboundFrame(f) }
        }
    }
    private val inboundJob = scope.launch(ioDispatcher) {
        for (s in inboundQueue) {
            runLoopStep("inbound") { dispatchInboundSignal(s) }
        }
    }

    init {
        host.attachTransportSink(transportSink)
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend inline fun runLoopStep(lane: String, block: () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logWarning("RustEngineBridge $lane step failed: ${error::class.simpleName}: ${error.message}")
        }
    }

    suspend fun attachLink(link: MeshLink, endpoint: RadioEndpoint?, utcOffsetSecs: Int? = null): ULong {
        detachActiveLink(notifyEngine = true)
        val holder = ActiveLink(link)
        activeLink.set(holder)
        link.setListener(object : MeshLinkListener {
            override fun onReceived(bytes: ByteArray) {
                if (inboundQueue.trySend(InboundSignal.Frame(holder, bytes)).isFailure && !closed.get()) {
                    logWarning("RustEngineBridge inbound queue full; dropping frame (${bytes.size} bytes)")
                }
            }

            override fun onDisconnected(reason: LinkDropReason) {
                if (holder.state.get() == ActiveLink.STATE_ATTACHING) {
                    holder.abortedDropReason.compareAndSet(null, reason)
                }
                if (holder.state.compareAndSet(ActiveLink.STATE_ATTACHING, ActiveLink.STATE_ABORTED)) {
                    return
                }
                if (holder.state.get() == ActiveLink.STATE_ATTACHED) {
                    val signal = InboundSignal.Dropped(holder, reason)
                    if (inboundQueue.trySend(signal).isFailure && !closed.get()) {
                        scope.launch(ioDispatcher) {
                            runCatching { inboundQueue.send(signal) }
                        }
                    }
                }
            }
        })
        var attached = false
        try {
            link.connect()
            val gen = connectTransportGeneration(holder, endpoint, utcOffsetSecs)
            cancelledWrites.removeIf { it.first < gen }
            attached = true
            return gen
        } finally {
            if (!attached) {
                holder.state.compareAndSet(ActiveLink.STATE_ATTACHING, ActiveLink.STATE_ABORTED)
                val gen = holder.generationOrNull()
                holder.generation.cancel()
                clearLinkHolder(holder)
                withContext(NonCancellable) {
                    if (gen != null) {
                        val reason = holder.abortedDropReason.get() ?: LinkDropReason.LOCAL_DISCONNECT
                        reportDisconnectedOnce(holder, gen, reason)
                    }
                    link.disconnect()
                }
            }
        }
    }

    private suspend fun connectTransportGeneration(
        holder: ActiveLink,
        endpoint: RadioEndpoint?,
        utcOffsetSecs: Int?,
    ): ULong = host.runBlockingWrite { rt ->
        if (activeLink.get() !== holder || closed.get() || holder.state.get() != ActiveLink.STATE_ATTACHING) {
            throw attachAbortedException(holder, "before transportConnected")
        }
        val gen = rt.transportConnected(
            endpoint?.toFfiEndpoint(),
            utcOffsetSecs,
            clock.monotonicMs(),
            clock.unixSeconds(),
        )
        if (activeLink.get() === holder &&
            !closed.get() &&
            holder.state.compareAndSet(ActiveLink.STATE_ATTACHING, ActiveLink.STATE_ATTACHED)
        ) {
            holder.generation.complete(gen)
            gen
        } else {
            holder.state.set(ActiveLink.STATE_ABORTED)
            holder.generation.cancel()
            if (holder.disconnectedReported.compareAndSet(false, true)) {
                clearCancelledWritesUpTo(gen)
                val reason = (holder.abortedDropReason.get() ?: LinkDropReason.LOCAL_DISCONNECT).toFfi()
                runCatching { rt.transportDisconnected(gen, reason, currentClock()) }
            }
            throw attachAbortedException(holder, "during transportConnected")
        }
    }

    private fun attachAbortedException(holder: ActiveLink, phase: String): Exception {
        val dropReason = if (activeLink.get() === holder && !closed.get()) holder.abortedDropReason.get() else null
        return when (dropReason) {
            null -> CancellationException("Link superseded $phase")
            LinkDropReason.BOND_LOST -> BondLostException("Link dropped $phase: bond lost")
            else -> MeshLinkConnectException("Link dropped $phase: $dropReason")
        }
    }

    suspend fun disconnectRequested(failPendingAcks: Boolean = false) {
        val holder = activeLink.getAndSet(null)
        holder?.state?.set(ActiveLink.STATE_ABORTED)
        holder?.link?.setListener(null)
        val gen = holder?.generationOrNull()
        holder?.generation?.cancel()
        if (gen != null) {
            holder.disconnectedReported.set(true)
            clearCancelledWritesUpTo(gen)
        }
        try {
            callIgnoringClosed {
                it.dispatchSessionAction(FfiSessionAction.RequestDisconnect(failPendingAcks), currentClock())
            }
        } finally {
            if (holder != null) withContext(NonCancellable) { holder.link.disconnect() }
        }
    }

    suspend fun disconnectGeneration(generation: ULong, reason: LinkDropReason = LinkDropReason.LOCAL_DISCONNECT) {
        val holder = activeLink.get()
        if (holder != null && holder.generationOrNull() == generation && activeLink.compareAndSet(holder, null)) {
            holder.state.set(ActiveLink.STATE_ABORTED)
            holder.link.setListener(null)
            holder.generation.cancel()
            try {
                reportDisconnectedOnce(holder, generation, reason)
            } finally {
                withContext(NonCancellable) { holder.link.disconnect() }
            }
        } else {
            reportTransportDisconnected(generation, reason)
        }
    }

    suspend fun appWillEnterForeground(utcOffsetSecs: Int? = null) =
        host.runBlockingWrite { it.appWillEnterForeground(utcOffsetSecs, currentClock()) }

    suspend fun triggerFullSync(forceFullSync: Boolean) = host.dispatch(FfiSessionAction.TriggerFullSync(forceFullSync))

    suspend fun importIdentityKey(privateKey64: ByteArray) =
        host.runBlockingWrite { it.importIdentityKey(privateKey64, currentClock()) }

    suspend fun prepareForBackground(checkpointBudgetMs: UInt = DEFAULT_CHECKPOINT_BUDGET_MS): CheckpointReport =
        host.runBlockingOn(ioDispatcher) {
            it.prepareForBackground(checkpointBudgetMs, clock.monotonicMs(), clock.unixSeconds())
        }

    override fun close() {
        synchronized(closeLock) {
            if (closed.get()) return
            val holder = beginClose() ?: run {
                teardownScope.cancel()
                return
            }
            teardownScope.launch {
                try {
                    withContext(NonCancellable) { holder.link.disconnect() }
                } finally {
                    teardownScope.cancel()
                }
            }
        }
    }

    private fun beginClose(): ActiveLink? {
        if (!closed.compareAndSet(false, true)) return null
        host.detachTransportSink(transportSink)
        synchronized(timerLock) {
            timerJob?.cancel()
            timerJob = null
        }
        outboundJob.cancel()
        inboundJob.cancel()
        outboundQueue.cancel()
        inboundQueue.cancel()
        cancelledWrites.clear()
        return activeLink.getAndSet(null)?.also {
            it.state.set(ActiveLink.STATE_ABORTED)
            it.generation.cancel()
            it.link.setListener(null)
        }
    }

    private fun handleTransportBatch(directives: List<TransportDirective>, deadlineUpdate: FfiDeadlineUpdate) {
        if (closed.get()) return
        for (directive in directives) {
            handleControlDirective(directive)
        }
        when (deadlineUpdate) {
            FfiDeadlineUpdate.Unchanged -> Unit
            FfiDeadlineUpdate.Cleared -> rescheduleTimer(null)
            is FfiDeadlineUpdate.At -> rescheduleTimer(deadlineUpdate.monotonicMs)
        }
    }

    private fun handleControlDirective(directive: TransportDirective) {
        when (directive) {
            is TransportDirective.SendFrame -> {
                if (outboundQueue.trySend(directive).isFailure && !closed.get()) {
                    logWarning("RustEngineBridge outbound queue full; rejecting write ${directive.writeId}")
                    scope.launch(ioDispatcher) {
                        reportWriteCompleted(
                            directive.generation,
                            directive.writeId,
                            WriteOutcome.LINK_REJECTED_BEFORE_SUBMIT,
                        )
                    }
                }
            }
            is TransportDirective.CancelWrite -> cancelledWrites.add(directive.generation to directive.writeId)
            is TransportDirective.TransportClose -> closeMatchingGenerationAsync(directive.generation)
            TransportDirective.PrepareForBackground -> Unit
            is TransportDirective.RemovePairing -> onRemovePairing?.let { handler ->
                scope.launch(ioDispatcher) {
                    @Suppress("TooGenericExceptionCaught")
                    try {
                        handler(directive.radioId, directive.bluetoothAddress)
                        mutablePairingRemovalSettled.tryEmit(directive.radioId.toMc1Uuid())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        logWarning(
                            "RemovePairing handler failed for ${directive.radioId.toMc1Uuid()}: " +
                                "${error::class.simpleName}: ${error.message}",
                        )
                    }
                }
            }
        }
    }

    private suspend fun dispatchOutboundFrame(frame: TransportDirective.SendFrame) {
        val writeKey = frame.generation to frame.writeId
        if (cancelledWrites.remove(writeKey)) {
            reportWriteCompleted(frame.generation, frame.writeId, WriteOutcome.CANCELLED_BEFORE_SUBMIT)
            return
        }
        try {
            val holder = activeLink.get()
            val holderGen = holder?.let { awaitGenerationOrNull(it) }
            if (holder == null || !holder.link.isConnected || holderGen != frame.generation) {
                reportWriteCompleted(frame.generation, frame.writeId, WriteOutcome.LINK_REJECTED_BEFORE_SUBMIT)
                return
            }
            @Suppress("TooGenericExceptionCaught")
            val outcome = try {
                if (holder.link.writeFrame(frame.bytes)) {
                    WriteOutcome.ACKED
                } else {
                    WriteOutcome.FAILED_AFTER_POSSIBLE_SUBMIT
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: FrameTooLargeException) {
                WriteOutcome.LINK_REJECTED_BEFORE_SUBMIT
            } catch (error: Exception) {
                logWarning("Outbound writeFrame failed: ${error::class.simpleName}: ${error.message}")
                WriteOutcome.FAILED_AFTER_POSSIBLE_SUBMIT
            }
            reportWriteCompleted(frame.generation, frame.writeId, outcome)
        } finally {
            cancelledWrites.remove(writeKey)
        }
    }

    private suspend fun dispatchInboundSignal(signal: InboundSignal) {
        when (signal) {
            is InboundSignal.Frame -> {
                val gen = awaitGenerationOrNull(signal.holder) ?: return
                if (activeLink.get() !== signal.holder) return
                callIgnoringClosed { it.inboundFrame(gen, signal.bytes, currentClock()) }
            }
            is InboundSignal.Dropped -> {
                val gen = awaitGenerationOrNull(signal.holder)
                if (clearLinkHolder(signal.holder) && gen != null) {
                    reportDisconnectedOnce(signal.holder, gen, signal.reason)
                }
            }
        }
    }

    private suspend fun awaitGenerationOrNull(holder: ActiveLink): ULong? = try {
        holder.generation.await()
    } catch (error: CancellationException) {
        if (!currentCoroutineContext().isActive) throw error
        null
    }

    private fun rescheduleTimer(deadlineMonotonicMs: ULong?) {
        synchronized(timerLock) {
            timerJob?.cancel()
            timerJob = if (closed.get() || deadlineMonotonicMs == null) {
                null
            } else {
                scope.launch(ioDispatcher) {
                    runLoopStep("timer") {
                        while (true) {
                            val now = clock.monotonicMs()
                            if (now >= deadlineMonotonicMs) break
                            wakefulScheduler.awaitDelay(
                                (deadlineMonotonicMs - now).toLong().coerceAtLeast(1L).milliseconds,
                            )
                        }
                        wakeLockGuard.withOptionalWakeLock(TIMER_TICK_WAKE_LOCK_TAG, TIMER_TICK_WAKE_LOCK_TIMEOUT) {
                            callIgnoringClosed { it.tick(currentClock()) }
                        }
                    }
                }
            }
        }
    }

    private suspend fun detachActiveLink(
        notifyEngine: Boolean,
        reason: LinkDropReason = LinkDropReason.LOCAL_DISCONNECT,
    ) {
        val holder = activeLink.getAndSet(null) ?: return
        holder.state.set(ActiveLink.STATE_ABORTED)
        holder.link.setListener(null)
        val gen = holder.generationOrNull()
        holder.generation.cancel()
        if (gen != null) clearCancelledWritesUpTo(gen)
        try {
            holder.link.disconnect()
        } finally {
            if (notifyEngine && gen != null) {
                withContext(NonCancellable) { reportDisconnectedOnce(holder, gen, reason) }
            }
        }
    }

    private fun closeMatchingGenerationAsync(generation: ULong) {
        val holder = activeLink.get() ?: return
        val currentGen = holder.generationOrNull()
        if (currentGen != null) {
            if (currentGen == generation && activeLink.compareAndSet(holder, null)) {
                holder.state.set(ActiveLink.STATE_ABORTED)
                holder.link.setListener(null)
                clearCancelledWritesUpTo(generation)
                scope.launch(ioDispatcher + NonCancellable) { holder.link.disconnect() }
            }
        } else if (!holder.generation.isCompleted) {
            scope.launch(ioDispatcher + NonCancellable) {
                if (awaitGenerationOrNull(holder) == generation && activeLink.compareAndSet(holder, null)) {
                    holder.state.set(ActiveLink.STATE_ABORTED)
                    holder.link.setListener(null)
                    clearCancelledWritesUpTo(generation)
                    holder.link.disconnect()
                }
            }
        }
    }

    private fun clearLinkHolder(holder: ActiveLink): Boolean {
        val cleared = activeLink.compareAndSet(holder, null)
        if (cleared) holder.link.setListener(null)
        return cleared
    }

    private fun clearCancelledWritesUpTo(generation: ULong) {
        cancelledWrites.removeIf { it.first <= generation }
    }

    private fun currentClock(): EngineClock = EngineClock(clock.monotonicMs(), clock.unixSeconds())

    private suspend fun reportWriteCompleted(generation: ULong, writeId: ULong, outcome: WriteOutcome) =
        callIgnoringClosed { it.writeCompleted(generation, writeId, outcome, currentClock()) }

    private suspend fun reportDisconnectedOnce(holder: ActiveLink, generation: ULong, reason: LinkDropReason) {
        if (holder.disconnectedReported.compareAndSet(false, true)) {
            clearCancelledWritesUpTo(generation)
            reportTransportDisconnected(generation, reason)
        }
    }

    private suspend fun reportTransportDisconnected(generation: ULong, reason: LinkDropReason) =
        callIgnoringClosed { it.transportDisconnected(generation, reason.toFfi(), currentClock()) }

    private suspend fun callIgnoringClosed(block: (Mc1Runtime) -> Unit) {
        try {
            host.runBlockingWrite(block)
        } catch (_: FfiException.Closed) {
        } catch (_: FfiException.DeviceLocked) {
        } catch (_: FfiException.InvalidState) {
        } catch (error: FfiException.Storage) {
            logWarning("Transient Rust storage error in bridge worker: ${error.detail}")
        } catch (error: FfiException.Io) {
            logWarning("Transient Rust I/O error in bridge worker: ${error.detail}")
        } catch (error: FfiException.InvalidArgument) {
            logWarning("Transient Rust invalid argument in bridge worker: ${error.detail}")
        } catch (error: FfiException) {
            logWarning("Transient Rust error in bridge worker: ${error.toMeshBridgeException().detail}")
        }
    }

    private companion object {
        const val DEFAULT_CHECKPOINT_BUDGET_MS = 500u
        const val PAIRING_REMOVAL_REPLAY = 16
        const val PAIRING_REMOVAL_BUFFER = 16
        const val TIMER_TICK_WAKE_LOCK_TAG = "meshcore:rust-timer-tick"
        val TIMER_TICK_WAKE_LOCK_TIMEOUT = 10_000.milliseconds
    }
}

interface RustBridgeClock {
    fun monotonicMs(): ULong
    fun unixSeconds(): UInt
}

class SystemRustBridgeClock(private val wakefulScheduler: WakefulScheduler = WakefulScheduler.CoroutineDelay) :
    RustBridgeClock {
    override fun monotonicMs(): ULong = wakefulScheduler.elapsedRealtimeMillis().coerceAtLeast(0L).toULong()

    override fun unixSeconds(): UInt = (System.currentTimeMillis() / MILLIS_PER_SECOND).coerceAtLeast(0L).toUInt()

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
    }
}

fun interface RustEngineBridgeProvider {
    suspend fun awaitBridge(): RustEngineBridge
}

internal fun LinkDropReason.toFfi(): FfiLinkDropReason = when (this) {
    LinkDropReason.CONNECTION_LOST -> FfiLinkDropReason.CONNECTION_LOST
    LinkDropReason.AUTO_RECONNECTING -> FfiLinkDropReason.AUTO_RECONNECTING
    LinkDropReason.BOND_LOST -> FfiLinkDropReason.BOND_LOST
    LinkDropReason.PEER_REMOVED -> FfiLinkDropReason.PEER_REMOVED
    LinkDropReason.LOCAL_DISCONNECT -> FfiLinkDropReason.LOCAL_DISCONNECT
}

internal fun FfiLinkDropReason.toTransport(): LinkDropReason = when (this) {
    FfiLinkDropReason.CONNECTION_LOST -> LinkDropReason.CONNECTION_LOST
    FfiLinkDropReason.AUTO_RECONNECTING -> LinkDropReason.AUTO_RECONNECTING
    FfiLinkDropReason.BOND_LOST -> LinkDropReason.BOND_LOST
    FfiLinkDropReason.PEER_REMOVED -> LinkDropReason.PEER_REMOVED
    FfiLinkDropReason.LOCAL_DISCONNECT -> LinkDropReason.LOCAL_DISCONNECT
}
