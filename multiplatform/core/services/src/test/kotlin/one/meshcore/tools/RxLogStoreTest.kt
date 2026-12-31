package one.meshcore.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.model.Uuid
import one.meshcore.rust.DirtyScopeBits
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.bridge.RustBridgeClock
import one.meshcore.rust.ffi.toFfiRadioId
import one.meshcore.rust.generationOrNull
import one.meshcore.rust.stores.RustRxLogStore
import uniffi.mc1_ffi.FfiDeadlineUpdate
import uniffi.mc1_ffi.FfiEventBatch
import uniffi.mc1_ffi.FfiRxPacketPulse
import uniffi.mc1_ffi.FfiScopedInvalidation
import uniffi.mc1_ffi.PureStoreMutation
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RxLogStoreTest {
    private class FixedClock(private var mono: ULong = 10_000UL, private val unix: UInt = 1_700_000_000u) :
        RustBridgeClock {
        override fun monotonicMs(): ULong {
            mono += 10UL
            return mono
        }

        override fun unixSeconds(): UInt = unix
    }

    private class GateDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        val dispatches = AtomicInteger(0)
        private val gate = AtomicReference<Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>?>(null)

        fun armOnce(entered: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>) {
            gate.set(entered to release)
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatches.incrementAndGet()
            val active = gate.getAndSet(null)
            if (active != null) {
                val (entered, release) = active
                entered.complete(Unit)
                release.invokeOnCompletion { delegate.dispatch(context, block) }
            } else {
                delegate.dispatch(context, block)
            }
        }
    }

    private fun rxFrame(tag: Byte): ByteArray =
        byteArrayOf(0x88.toByte(), 24, (-70).toByte(), 0x15, 0, 0x11, 0x22, 0x33, tag)

    @Test
    fun packetRateCountsEntriesWithinWindow() {
        val nowMs = 100_000L
        assertEquals(
            2,
            PacketRate.packetsPerMinute(listOf(39_999L, 40_000L, 95_000L), nowMs = nowMs),
        )
    }

    @Test
    fun rxLogEventsSharedFlowDeliversToMultipleSubscribers() = runTest {
        TestRustRuntime("mc1-rx-log-stream-").use { rt ->
            val link = TestMeshLink(publicKey = ByteArray(32) { 0x33 }, nodeName = "RxNode")
            rt.connectLink(link)
            val gen = checkNotNull(rt.host.connectionState.value.generationOrNull)
            val heardA = CompletableDeferred<String>()
            val heardB = CompletableDeferred<String>()
            val watchA = launch(start = CoroutineStart.UNDISPATCHED) {
                rt.host.rxLogEvents.collect { heardA.complete(it.packetHash) }
            }
            val watchB = launch(start = CoroutineStart.UNDISPATCHED) {
                rt.host.rxLogEvents.collect { heardB.complete(it.packetHash) }
            }
            try {
                val frame = rxFrame(0x44)
                rt.host.runBlockingWrite { it.inboundFrame(gen, frame, rt.host.currentClock()) }
                val (a, b) = withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { heardA.await() to heardB.await() }
                }
                assertEquals(a, b)
            } finally {
                watchA.cancel()
                watchB.cancel()
            }
        }
    }

    @Test
    fun coalescedClearAndLiveRxLogBatchRefreshesObserversCleanly() = runTest {
        val clock = FixedClock()
        val nowMs = clock.unixSeconds().toLong() * 1_000L + 1_000L
        TestRustRuntime("mc1-rx-log-coalesced-", clock = clock).use { rt ->
            val link = TestMeshLink(publicKey = ByteArray(32) { 0x44 }, nodeName = "RxCoalesce")
            val radioId = rt.connectLink(link)
            val gen = checkNotNull(rt.host.connectionState.value.generationOrNull)
            val activeRadio = MutableStateFlow<Uuid?>(radioId)
            val store = RustRxLogStore(rt.hostProvider, activeRadioId = activeRadio)
            val observed = MutableStateFlow<List<RxLogEntry>>(emptyList())
            val observedRate = MutableStateFlow(-1)
            val entriesJob = launch(Dispatchers.Default) {
                store.observeByRadio(radioId).collect { observed.value = it }
            }
            val rateJob = launch(Dispatchers.Default) {
                store.observePacketsPerMinute(nowMsProvider = { nowMs }).collect { observedRate.value = it }
            }
            try {
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { observedRate.first { it == 0 } }
                }
                val epochBeforeAppend = rt.host.dirtyEpochs.value.rxLog

                rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x01), rt.host.currentClock()) }
                val afterFirst = withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { observed.first { it.size == 1 } }
                }
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { observedRate.first { it == 1 } }
                }
                assertEquals(epochBeforeAppend, rt.host.dirtyEpochs.value.rxLog)

                val firstRaw = rt.host.runBlockingIo {
                    it.fetchRxLogEntries(radioId.toFfiRadioId(), 10u, 0u)
                }.single()

                rt.host.runBlockingWrite { runtime ->
                    val now = rt.host.currentClock()
                    runtime.applyPureStoreMutation(
                        PureStoreMutation.ClearRxLogEntries(radioId.toFfiRadioId()),
                    )
                    runtime.inboundFrame(gen, rxFrame(0x02), now)
                }
                val afterClearAndLive = withContext(Dispatchers.Default) {
                    withTimeout(5_000L) {
                        observed.first { list -> list.size == 1 && list.single().id != afterFirst.single().id }
                    }
                }
                assertEquals(1, afterClearAndLive.size)
                assertTrue(rt.host.dirtyEpochs.value.rxLog > epochBeforeAppend)

                val secondRaw = rt.host.runBlockingIo {
                    it.fetchRxLogEntries(radioId.toFfiRadioId(), 10u, 0u)
                }.single()

                store.clear(radioId)
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { observed.first { it.isEmpty() } }
                }
                rt.host.eventObserver.onEvents(
                    FfiEventBatch(
                        transportControl = emptyList(),
                        deadlineUpdate = FfiDeadlineUpdate.Unchanged,
                        events = emptyList(),
                        rxPulses = listOf(
                            FfiRxPacketPulse(
                                radioId = radioId.toFfiRadioId(),
                                entryId = firstRaw.id,
                                receivedAtMs = firstRaw.receivedAtMs,
                            ),
                        ),
                        rxLogEntries = listOf(firstRaw),
                    ),
                )
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) {
                        observed.first { it.size == 1 && it.single().id == afterFirst.single().id }
                        observedRate.first { it == 1 }
                    }
                }
                val epochBeforeCoalesced = rt.host.dirtyEpochs.value.rxLog
                rt.host.eventObserver.onEvents(
                    FfiEventBatch(
                        transportControl = emptyList(),
                        deadlineUpdate = FfiDeadlineUpdate.Unchanged,
                        events = emptyList(),
                        rxPulses = listOf(
                            FfiRxPacketPulse(
                                radioId = radioId.toFfiRadioId(),
                                entryId = secondRaw.id,
                                receivedAtMs = secondRaw.receivedAtMs,
                            ),
                        ),
                        rxLogEntries = listOf(secondRaw),
                        scopedInvalidations = listOf(
                            FfiScopedInvalidation(null, DirtyScopeBits.RX_LOG.toUByte()),
                        ),
                    ),
                )
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) {
                        rt.host.dirtyEpochs.first { it.rxLog == epochBeforeCoalesced + 1L }
                        observed.first { it.isEmpty() }
                        observedRate.first { it == 0 }
                    }
                }
            } finally {
                entriesJob.cancel()
                rateJob.cancel()
            }
        }
    }

    @Test
    fun seedWindowPacketsAreRetainedWithoutDuplication() = runTest {
        val clock = FixedClock()
        val nowMs = clock.unixSeconds().toLong() * 1_000L + 1_000L
        val ioGate = GateDispatcher(Dispatchers.IO)
        val collectorGate = GateDispatcher(Dispatchers.Default.limitedParallelism(1))
        TestRustRuntime("mc1-rx-log-seed-", ioDispatcher = ioGate, clock = clock).use { rt ->
            val link = TestMeshLink(publicKey = ByteArray(32) { 0x55 }, nodeName = "RxSeedWindow")
            val radioId = rt.connectLink(link)
            val gen = checkNotNull(rt.host.connectionState.value.generationOrNull)
            val activeRadio = MutableStateFlow<Uuid?>(radioId)
            val store = RustRxLogStore(rt.hostProvider, activeRadioId = activeRadio)

            val witnessHashes = Channel<String>(Channel.UNLIMITED)
            val witnessJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                rt.host.rxLogEvents.collect { witnessHashes.trySend(it.packetHash) }
            }
            try {
                rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x11), rt.host.currentClock()) }
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { witnessHashes.receive() }
                }
                assertEquals(1, store.list(radioId).size)

                val beforeEntriesEntered = CompletableDeferred<Unit>()
                val beforeEntriesRelease = CompletableDeferred<Unit>()
                val afterEntriesEntered = CompletableDeferred<Unit>()
                val afterEntriesRelease = CompletableDeferred<Unit>()
                ioGate.armOnce(beforeEntriesEntered, beforeEntriesRelease)

                val observedEntries = MutableStateFlow<List<RxLogEntry>>(emptyList())
                val entriesJob = launch(collectorGate) {
                    store.observeByRadio(radioId).collect { observedEntries.value = it }
                }
                try {
                    withContext(Dispatchers.Default) {
                        withTimeout(5_000L) { beforeEntriesEntered.await() }
                    }
                    rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x22), rt.host.currentClock()) }
                    withContext(Dispatchers.Default) {
                        withTimeout(5_000L) { witnessHashes.receive() }
                    }
                    withContext(collectorGate) {}

                    collectorGate.armOnce(afterEntriesEntered, afterEntriesRelease)
                    beforeEntriesRelease.complete(Unit)
                    withContext(Dispatchers.Default) {
                        withTimeout(5_000L) { afterEntriesEntered.await() }
                    }
                    rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x33), rt.host.currentClock()) }
                    withContext(Dispatchers.Default) {
                        withTimeout(5_000L) { witnessHashes.receive() }
                    }
                    afterEntriesRelease.complete(Unit)

                    val finalEntries = withContext(Dispatchers.Default) {
                        withTimeout(5_000L) { observedEntries.first { it.size == 3 } }
                    }
                    assertEquals(3, finalEntries.distinctBy { it.id }.size)
                    assertEquals(store.list(radioId).map { it.id }.toSet(), finalEntries.map { it.id }.toSet())
                } finally {
                    beforeEntriesRelease.complete(Unit)
                    afterEntriesRelease.complete(Unit)
                    entriesJob.cancel()
                }
            } finally {
                witnessJob.cancel()
            }
        }
    }

    @Test
    fun packetsPerMinuteUsesPulsesWithoutSqliteFetchesOrStreamingLease() = runTest {
        val clock = FixedClock()
        val nowMs = clock.unixSeconds().toLong() * 1_000L + 1_000L
        val countingIo = GateDispatcher(Dispatchers.IO)
        TestRustRuntime(
            "mc1-rx-log-ppm-pulse-",
            ioDispatcher = countingIo,
            writeDispatcher = Dispatchers.IO,
            clock = clock,
        ).use { rt ->
            val link = TestMeshLink(publicKey = ByteArray(32) { 0x66 }, nodeName = "RxPulseOnly")
            val radioId = rt.connectLink(link)
            val gen = checkNotNull(rt.host.connectionState.value.generationOrNull)
            val store = RustRxLogStore(rt.hostProvider, activeRadioId = MutableStateFlow(radioId))
            val observedRate = MutableStateFlow(-1)
            val streamingStates = CopyOnWriteArrayList<Boolean>()
            val streamingWatch = launch(start = CoroutineStart.UNDISPATCHED) {
                rt.host.isRxLogStreamingEnabled.collect { streamingStates += it }
            }
            val ioDispatchesAtStart = countingIo.dispatches.get()
            val rateJob = launch(Dispatchers.Default) {
                store.observePacketsPerMinute(nowMsProvider = { nowMs }).collect { observedRate.value = it }
            }
            try {
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { observedRate.first { it == 0 } }
                }
                for (tag in listOf<Byte>(0x61, 0x62, 0x63)) {
                    rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(tag), rt.host.currentClock()) }
                }
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { observedRate.first { it == 3 } }
                }
                assertEquals(ioDispatchesAtStart, countingIo.dispatches.get())
                assertTrue(streamingStates.none { it })
                assertFalse(rt.host.isRxLogStreamingEnabled.value)
                assertEquals(0, rt.host.rxLogStreamingLeaseCount)
            } finally {
                rateJob.cancel()
                streamingWatch.cancel()
            }
        }
    }

    @Test
    fun dirtyEpochResyncPerformsSingleFetchWithoutDroppingStreamingLease() = runTest {
        val clock = FixedClock()
        val countingIo = GateDispatcher(Dispatchers.IO)
        TestRustRuntime(
            "mc1-rx-log-resync-",
            ioDispatcher = countingIo,
            writeDispatcher = Dispatchers.IO,
            clock = clock,
        ).use { rt ->
            val link = TestMeshLink(publicKey = ByteArray(32) { 0x77 }, nodeName = "RxResync")
            val radioId = rt.connectLink(link)
            val gen = checkNotNull(rt.host.connectionState.value.generationOrNull)
            val store = RustRxLogStore(rt.hostProvider, activeRadioId = MutableStateFlow(radioId))
            val observed = MutableStateFlow<List<RxLogEntry>>(emptyList())
            val entriesJob = launch(Dispatchers.Default) {
                store.observeByRadio(radioId).collect { observed.value = it }
            }
            try {
                rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x71), rt.host.currentClock()) }
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { observed.first { it.size == 1 } }
                }
                val fetchesAfterInitial = countingIo.dispatches.get()
                assertTrue(fetchesAfterInitial >= 1)
                assertTrue(rt.host.isRxLogStreamingEnabled.value)

                val streamingStates = CopyOnWriteArrayList<Boolean>()
                val streamingWatch = launch(start = CoroutineStart.UNDISPATCHED) {
                    rt.host.isRxLogStreamingEnabled.collect { streamingStates += it }
                }
                try {
                    val epochBefore = rt.host.dirtyEpochs.value.rxLog
                    rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x72), rt.host.currentClock()) }
                    rt.host.eventObserver.onEvents(
                        FfiEventBatch(
                            transportControl = emptyList(),
                            deadlineUpdate = FfiDeadlineUpdate.Unchanged,
                            events = emptyList(),
                            rxPulses = emptyList(),
                            rxLogEntries = emptyList(),
                            scopedInvalidations = listOf(
                                FfiScopedInvalidation(null, DirtyScopeBits.RX_LOG.toUByte()),
                            ),
                        ),
                    )
                    rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x73), rt.host.currentClock()) }
                    withContext(Dispatchers.Default) {
                        withTimeout(5_000L) {
                            rt.host.dirtyEpochs.first { it.rxLog == epochBefore + 1L }
                            observed.first { it.size == 3 }
                        }
                    }
                    assertEquals(1, countingIo.dispatches.get() - fetchesAfterInitial)
                    assertTrue(streamingStates.none { !it })
                    assertTrue(rt.host.isRxLogStreamingEnabled.value)
                } finally {
                    streamingWatch.cancel()
                }
            } finally {
                entriesJob.cancel()
            }
        }
    }

    @Test
    fun packetsPerMinuteReseedsFromSqliteOnNonClearDirtyBumpAndResetsOnClear() = runTest {
        val clock = FixedClock()
        val nowMs = clock.unixSeconds().toLong() * 1_000L + 1_000L
        val countingIo = GateDispatcher(Dispatchers.IO)
        TestRustRuntime(
            "mc1-rx-log-ppm-reseed-",
            ioDispatcher = countingIo,
            writeDispatcher = Dispatchers.IO,
            clock = clock,
        ).use { rt ->
            val link = TestMeshLink(publicKey = ByteArray(32) { 0x88.toByte() }, nodeName = "RxPpmReseed")
            val radioId = rt.connectLink(link)
            val gen = checkNotNull(rt.host.connectionState.value.generationOrNull)
            val store = RustRxLogStore(rt.hostProvider, activeRadioId = MutableStateFlow(radioId))
            val observedRate = MutableStateFlow(-1)
            val ioDispatchesAtStart = countingIo.dispatches.get()
            val rateJob = launch(Dispatchers.Default) {
                store.observePacketsPerMinute(nowMsProvider = { nowMs }).collect { observedRate.value = it }
            }
            try {
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { observedRate.first { it == 0 } }
                }
                rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x81.toByte()), rt.host.currentClock()) }
                rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x82.toByte()), rt.host.currentClock()) }
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { observedRate.first { it == 2 } }
                }
                assertEquals(ioDispatchesAtStart, countingIo.dispatches.get())

                val epochBeforeDirty = rt.host.dirtyEpochs.value.rxLog
                rt.host.eventObserver.onEvents(
                    FfiEventBatch(
                        transportControl = emptyList(),
                        deadlineUpdate = FfiDeadlineUpdate.Unchanged,
                        events = emptyList(),
                        rxPulses = emptyList(),
                        rxLogEntries = emptyList(),
                        scopedInvalidations = listOf(
                            FfiScopedInvalidation(null, DirtyScopeBits.RX_LOG.toUByte()),
                        ),
                    ),
                )
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) {
                        rt.host.dirtyEpochs.first { it.rxLog == epochBeforeDirty + 1L }
                    }
                }
                rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x83.toByte()), rt.host.currentClock()) }
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { observedRate.first { it == 3 } }
                }
                assertTrue(countingIo.dispatches.get() > ioDispatchesAtStart)

                store.clear(radioId)
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { observedRate.first { it == 0 } }
                }
            } finally {
                rateJob.cancel()
            }
        }
    }

    @Test
    fun filterRouteAndDecrypt() {
        val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
        val floodOk = filterEntry(radio, route = 1, decrypt = DecryptStatus.SUCCESS)
        val floodFail = filterEntry(radio, route = 0, decrypt = DecryptStatus.NO_MATCHING_KEY)
        val directOk = filterEntry(radio, route = 2, decrypt = DecryptStatus.SUCCESS)
        val directDm = filterEntry(radio, route = 2, decrypt = DecryptStatus.DM_NO_MATCHING_KEY)
        val all = listOf(floodOk, floodFail, directOk, directDm)

        fun count(route: RxLogRouteFilter, decrypt: RxLogDecryptFilter) =
            all.count { RxLogFilter(route = route, decrypt = decrypt).matches(it) }
        assertEquals(2, count(RxLogRouteFilter.FLOOD_ONLY, RxLogDecryptFilter.ALL))
        assertEquals(2, count(RxLogRouteFilter.DIRECT_ONLY, RxLogDecryptFilter.ALL))
        assertEquals(2, count(RxLogRouteFilter.ALL, RxLogDecryptFilter.DECRYPTED))
        assertEquals(2, count(RxLogRouteFilter.ALL, RxLogDecryptFilter.FAILED))
        assertEquals(1, count(RxLogRouteFilter.FLOOD_ONLY, RxLogDecryptFilter.FAILED))
    }

    private fun filterEntry(radio: Uuid, route: Int, decrypt: DecryptStatus): RxLogEntry = RxLogEntry(
        id = newRxLogEntryId(),
        radioID = radio,
        receivedAtEpochMs = 0L,
        snr = null,
        rssi = null,
        routeType = route,
        payloadType = 0,
        pathLength = 0,
        packetHash = "H",
        packetPayloadSize = 0,
        decryptStatus = decrypt,
    )
}
