package one.meshcore.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustDebugLogStore
import one.meshcore.testing.sequentialTestUuid
import one.meshcore.testing.settings.enableDebugLogCollectionForTest
import one.meshcore.testing.settings.resetDebugLogCollectionAfterTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DebugLogBufferTest {
    @BeforeTest
    fun turnCollectionOn() = runBlocking { enableDebugLogCollectionForTest() }

    @AfterTest
    fun turnCollectionOff() = runBlocking { resetDebugLogCollectionAfterTest() }

    private var idCounter = 0

    private fun entry(
        message: String,
        category: String = "c",
        level: DebugLogLevel = DebugLogLevel.INFO,
    ): DebugLogEntryDto {
        val index = idCounter++
        return DebugLogEntryDto(
            id = sequentialTestUuid(index),
            timestamp = (index + 1).toLong() * 1_000L,
            level = level,
            subsystem = "test",
            category = category,
            message = message,
        )
    }

    private suspend fun RustDebugLogStore.savedMessages(): List<String> =
        fetchDebugLogEntries(since = 0L, limit = 1_000).reversed().map { it.message }

    @Test
    fun flushSavesBufferedEntries() = runTest {
        TestRustRuntime("mc1-dbg-flush-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            val store = RustDebugLogStore(runtime.hostProvider)
            val buffer = DebugLogBuffer(store, backgroundScope)
            buffer.append(entry("one"))
            buffer.append(entry("two"))
            buffer.flush()

            assertEquals(listOf("one", "two"), store.savedMessages())
        }
    }

    @Test
    fun reachingCapacityFlushesImmediately() = runTest {
        TestRustRuntime("mc1-dbg-cap-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            val store = RustDebugLogStore(runtime.hostProvider)
            val buffer = DebugLogBuffer(store, backgroundScope)
            repeat(DebugLogBuffer.MAX_BUFFER_SIZE) { buffer.append(entry("m$it")) }
            runCurrent()

            assertEquals(DebugLogBuffer.MAX_BUFFER_SIZE, store.countDebugLogEntries())
        }
    }

    @Test
    fun scheduledFlushFiresAfterInterval() = runTest {
        TestRustRuntime("mc1-dbg-sched-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            val store = RustDebugLogStore(runtime.hostProvider)
            val buffer = DebugLogBuffer(store, backgroundScope)
            buffer.append(entry("later"))
            assertEquals(0, store.countDebugLogEntries())

            advanceTimeBy(DebugLogBuffer.FLUSH_INTERVAL_MS)
            runCurrent()
            assertEquals(1, store.countDebugLogEntries())
        }
    }

    @Test
    fun flushPrunesWhenTheHourlyIntervalHasElapsed() = runTest {
        TestRustRuntime("mc1-dbg-prune-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            val store = CountingPruneStore(RustDebugLogStore(runtime.hostProvider))
            var nowMs = 0L
            val buffer = DebugLogBuffer(store, backgroundScope, now = { nowMs })
            nowMs = DebugLogRetention.PRUNE_INTERVAL_MS
            buffer.append(entry("one"))
            buffer.flush()
            assertEquals(1, store.pruneCount)
            buffer.append(entry("two"))
            buffer.flush()
            assertEquals(1, store.pruneCount, "a second flush inside the interval must not prune again")
        }
    }

    @Test
    fun droppedEntriesReportedOnceStoreRecovers() = runTest {
        val store = GatedDebugLogStore()
        val buffer = DebugLogBuffer(store, backgroundScope, now = { 0 }, newId = { entry("x").id })

        repeat(DebugLogBuffer.MAX_BUFFER_SIZE) { buffer.append(entry("a$it")) }
        runCurrent()
        repeat(DebugLogBuffer.MAX_BUFFER_SIZE) { buffer.append(entry("b$it")) }
        runCurrent()
        assertEquals(2, store.pendingSaveCount)

        store.releaseAndSucceed()
        runCurrent()
        buffer.flush()
        runCurrent()

        val saved = store.snapshot()
        assertEquals(DebugLogBuffer.MAX_BUFFER_SIZE, saved.count { it.level != DebugLogLevel.WARNING })
        val summary = saved.singleOrNull { it.level == DebugLogLevel.WARNING }
        assertTrue(summary != null && summary.message.contains("${DebugLogBuffer.MAX_BUFFER_SIZE}"))
    }

    @Test
    fun failedSummarySaveCarriesDropCountForward() = runTest {
        val store = GatedDebugLogStore()
        val buffer = DebugLogBuffer(store, backgroundScope, now = { 0 }, newId = { entry("x").id })

        repeat(DebugLogBuffer.MAX_BUFFER_SIZE) { buffer.append(entry("a$it")) }
        runCurrent()
        repeat(DebugLogBuffer.MAX_BUFFER_SIZE) { buffer.append(entry("b$it")) }
        runCurrent()
        store.releaseAndSucceed()
        store.failNextSummarySave = true
        runCurrent()

        buffer.flush()
        runCurrent()
        assertTrue(store.snapshot().none { it.level == DebugLogLevel.WARNING })

        buffer.append(entry("post-recovery"))
        buffer.flush()
        runCurrent()
        val summary = store.snapshot().singleOrNull { it.level == DebugLogLevel.WARNING }
        assertTrue(summary != null && summary.message.contains("${DebugLogBuffer.MAX_BUFFER_SIZE}"))
    }

    @Test
    fun entriesRecordedBeforeAssignmentDrainInOrder() = runTest {
        TestRustRuntime("mc1-dbg-drain-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            DebugLogBuffer.setShared(null)
            val store = RustDebugLogStore(runtime.hostProvider)
            val buffer = DebugLogBuffer(store, backgroundScope)

            DebugLogBuffer.record(entry("first"))
            DebugLogBuffer.record(entry("second"))
            DebugLogBuffer.setShared(buffer)
            runCurrent()
            buffer.flush()

            assertEquals(listOf("first", "second"), store.savedMessages())
            DebugLogBuffer.setShared(null)
        }
    }

    @Test
    fun pendingQueueDropsOldestPastBound() = runTest {
        TestRustRuntime("mc1-dbg-bound-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            DebugLogBuffer.setShared(null)
            val store = RustDebugLogStore(runtime.hostProvider)
            val buffer = DebugLogBuffer(store, backgroundScope)
            val overflow = 3
            val total = DebugLogBuffer.MAX_PENDING_ENTRIES + overflow

            repeat(total) { DebugLogBuffer.record(entry("$it")) }
            DebugLogBuffer.setShared(buffer)
            runCurrent()
            buffer.flush()
            runCurrent()

            val saved = store.savedMessages()
            assertEquals(DebugLogBuffer.MAX_PENDING_ENTRIES, saved.size)
            assertEquals("$overflow", saved.first())
            assertEquals("${total - 1}", saved.last())
            DebugLogBuffer.setShared(null)
        }
    }
}

private class GatedDebugLogStore : DebugLogStore {
    private val saved = mutableListOf<DebugLogEntryDto>()
    private var gate = CompletableDeferred<Unit>()
    private var shouldFail = true
    var failNextSummarySave = false
    var pendingSaveCount = 0
        private set

    override suspend fun saveDebugLogEntries(entries: List<DebugLogEntryDto>) {
        if (shouldFail) {
            pendingSaveCount++
            try {
                gate.await()
            } finally {
                pendingSaveCount--
            }
            error("save failed")
        }
        if (failNextSummarySave && entries.size == 1) {
            failNextSummarySave = false
            error("summary save failed")
        }
        saved += entries
    }

    override suspend fun fetchDebugLogEntries(since: Long, limit: Int): List<DebugLogEntryDto> = emptyList()

    override suspend fun countDebugLogEntries(): Int = saved.size

    override suspend fun pruneDebugLogEntries(olderThanMillis: Long, keepCount: Int) = Unit

    override suspend fun clearDebugLogEntries() = Unit

    fun releaseAndSucceed() {
        shouldFail = false
        gate.complete(Unit)
        gate = CompletableDeferred()
    }

    fun snapshot(): List<DebugLogEntryDto> = saved.toList()
}

private class CountingPruneStore(private val inner: DebugLogStore) : DebugLogStore by inner {
    var pruneCount = 0
        private set

    override suspend fun pruneDebugLogEntries(olderThanMillis: Long, keepCount: Int) {
        pruneCount++
        inner.pruneDebugLogEntries(olderThanMillis, keepCount)
    }
}
