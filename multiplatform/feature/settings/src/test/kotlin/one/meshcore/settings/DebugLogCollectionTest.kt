package one.meshcore.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.backupUserDefaultsDto
import one.meshcore.backup.backupUserDefaultsSnapshot
import one.meshcore.backup.restoreInto
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.settings.ui.DiagnosticsCollectionToggle
import one.meshcore.settings.ui.diagnosticsCollectionToggle
import one.meshcore.testing.sequentialTestUuid
import one.meshcore.testing.settings.InMemoryDebugLogStore
import one.meshcore.testing.settings.resetDebugLogCollectionAfterTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DebugLogCollectionTest {
    private var idCounter = 0

    @BeforeTest
    fun isolateCollection() = runBlocking { resetDebugLogCollectionAfterTest() }

    @AfterTest
    fun releaseCollection() = runBlocking { resetDebugLogCollectionAfterTest() }

    @Test
    fun aMissingPreferenceStaysOff() = runTest {
        val preferences = InMemoryPreferencesStore()
        restoreDebugLogCollection(preferences)

        assertFalse(DebugLogBuffer.isCollectionEnabled())
        assertEquals(null, preferences.getBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS))
        assertEquals(emptyList(), recordThroughSharedBuffer("dropped"))
    }

    @Test
    fun aNonBooleanPreferenceStaysOff() = runTest {
        val preferences = InMemoryPreferencesStore(
            mapOf(PersistenceKeys.COLLECT_DEBUG_LOGS to "yes"),
        )
        restoreDebugLogCollection(preferences)

        assertFalse(DebugLogBuffer.isCollectionEnabled())
        assertEquals(emptyList(), recordThroughSharedBuffer("dropped"))
    }

    @Test
    fun recordAndAppendWhileOffDoNotStore() = runTest {
        val preferences = InMemoryPreferencesStore()
        restoreDebugLogCollection(preferences)
        val store = InMemoryDebugLogStore()
        val buffer = DebugLogBuffer(store, backgroundScope)
        DebugLogBuffer.setShared(buffer)

        DebugLogBuffer.record(entry("recorded"))
        buffer.append(entry("appended"))
        runCurrent()
        buffer.flush()

        assertEquals(emptyList(), store.snapshot())
        DebugLogBuffer.setShared(null)
        assertEquals(emptyList(), recordThroughSharedBuffer("later"))
    }

    @Test
    fun enableThenRecordSavesAndWritesTheKey() = runTest {
        val preferences = InMemoryPreferencesStore()
        val store = InMemoryDebugLogStore()
        val buffer = DebugLogBuffer(store, backgroundScope)

        assertTrue(
            setDebugLogCollection(turnOn = true, preferences = preferences) {
                error("enable does not delete rows")
            },
        )
        DebugLogBuffer.setShared(buffer)
        DebugLogBuffer.record(entry("kept"))
        runCurrent()
        buffer.flush()

        assertEquals(listOf("kept"), store.snapshot().map { it.message })
        assertEquals(true, preferences.getBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS))
        assertTrue(DebugLogBuffer.isCollectionEnabled())
    }

    @Test
    fun disableDropsAQueuedEntryAndDeletesStoredRows() = runTest {
        val preferences = InMemoryPreferencesStore()
        val store = InMemoryDebugLogStore()
        val buffer = DebugLogBuffer(store, backgroundScope)
        store.saveDebugLogEntries(listOf(entry("stored")))
        assertTrue(setDebugLogCollection(turnOn = true, preferences = preferences) { store.clearDebugLogEntries() })
        DebugLogBuffer.setShared(buffer)
        buffer.append(entry("queued"))

        setDebugLogCollection(turnOn = false, preferences = preferences) { store.clearDebugLogEntries() }
        advanceTimeBy(DebugLogBuffer.FLUSH_INTERVAL_MS)
        runCurrent()

        assertEquals(emptyList(), store.snapshot())
        assertEquals(false, preferences.getBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS))
        assertFalse(DebugLogBuffer.isCollectionEnabled())
    }

    @Test
    fun disableWaitsForAnInFlightSaveThenDeletesTheRow() = runTest {
        val preferences = InMemoryPreferencesStore()
        val store = BlockingDebugLogStore()
        val buffer = DebugLogBuffer(store, backgroundScope)
        store.preload(entry("stored"))
        assertTrue(setDebugLogCollection(turnOn = true, preferences = preferences) { store.clearDebugLogEntries() })
        DebugLogBuffer.setShared(buffer)
        buffer.append(entry("queued"))

        val flushing = launch { buffer.flush() }
        store.entered.await()
        val disabling = launch {
            setDebugLogCollection(turnOn = false, preferences = preferences) { store.clearDebugLogEntries() }
        }
        runCurrent()

        assertFalse(disabling.isCompleted)
        assertFalse(DebugLogBuffer.isCollectionEnabled())
        assertEquals(listOf("stored"), store.snapshot().map { it.message })

        store.release.complete(Unit)
        flushing.join()
        disabling.join()

        assertEquals(emptyList(), store.snapshot())
        assertEquals(false, preferences.getBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS))
        assertFalse(DebugLogBuffer.isCollectionEnabled())
    }

    @Test
    fun enableDuringDisableStaysOff() = runTest {
        val preferences = InMemoryPreferencesStore()
        val release = CompletableDeferred<Unit>()
        assertTrue(setDebugLogCollection(turnOn = true, preferences = preferences) { })
        val disabling = launch {
            setDebugLogCollection(turnOn = false, preferences = preferences) { release.await() }
        }
        runCurrent()

        assertEquals(false, preferences.getBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS))
        assertFalse(DebugLogBuffer.isCollectionEnabled())
        assertFalse(DebugLogBuffer.enableCollection())
        assertFalse(
            setDebugLogCollection(turnOn = true, preferences = preferences) {
                error("a rejected enable does not delete rows")
            },
        )
        assertEquals(false, preferences.getBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS))

        release.complete(Unit)
        disabling.join()
        assertFalse(DebugLogBuffer.isCollectionEnabled())
        assertEquals(false, preferences.getBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS))
    }

    @Test
    fun aFailedDeleteTurnsCollectionBackOn() = runTest {
        val preferences = InMemoryPreferencesStore()
        val store = ClearFailsDebugLogStore()
        val kept = entry("kept")
        store.preload(kept)
        assertTrue(setDebugLogCollection(turnOn = true, preferences = preferences) { store.clearDebugLogEntries() })
        val failure = IllegalStateException("disk")
        store.clearFault = failure

        val thrown = assertFailsWith<IllegalStateException> {
            setDebugLogCollection(turnOn = false, preferences = preferences) { store.clearDebugLogEntries() }
        }

        assertSame(failure, thrown)
        assertTrue(DebugLogBuffer.isCollectionEnabled())
        assertEquals(true, preferences.getBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS))
        assertEquals(listOf("kept"), store.snapshot().map { it.message })
    }

    @Test
    fun aCancelledDeleteLeavesCollectionOff() = runTest {
        val preferences = InMemoryPreferencesStore()
        val store = InMemoryDebugLogStore()
        val kept = entry("kept")
        store.saveDebugLogEntries(listOf(kept))
        assertTrue(setDebugLogCollection(turnOn = true, preferences = preferences) { store.clearDebugLogEntries() })
        val cancelled = CancellationException("stop")

        val thrown = assertFailsWith<CancellationException> {
            setDebugLogCollection(turnOn = false, preferences = preferences) { throw cancelled }
        }

        assertSame(cancelled, thrown)
        assertFalse(DebugLogBuffer.isCollectionEnabled())
        assertEquals(false, preferences.getBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS))
        assertEquals(listOf("kept"), store.snapshot().map { it.message })
    }

    @Test
    fun turningTheSwitchOffDoesNotWriteTheKeyUntilConfirm() = runTest {
        val preferences = InMemoryPreferencesStore()
        assertTrue(setDebugLogCollection(turnOn = true, preferences = preferences) { })

        assertEquals(
            DiagnosticsCollectionToggle.ConfirmDisable,
            diagnosticsCollectionToggle(turnOn = false),
        )
        assertEquals(true, preferences.getBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS))
        assertTrue(DebugLogBuffer.isCollectionEnabled())

        assertEquals(DiagnosticsCollectionToggle.EnableNow, diagnosticsCollectionToggle(turnOn = true))
        setDebugLogCollection(turnOn = false, preferences = preferences) { }
        assertEquals(false, preferences.getBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS))
        assertFalse(DebugLogBuffer.isCollectionEnabled())
    }

    @Test
    fun collectDebugLogsStaysOutOfTheBackupEnvelope() = runTest {
        val preferences = InMemoryPreferencesStore(
            mapOf(PersistenceKeys.COLLECT_DEBUG_LOGS to true),
        )
        val snapshot = preferences.backupUserDefaultsSnapshot()
        val written = backupUserDefaultsDto().restoreInto(preferences) { }

        assertFalse(snapshot.toString().contains(PersistenceKeys.COLLECT_DEBUG_LOGS))
        assertFalse(written.contains(PersistenceKeys.COLLECT_DEBUG_LOGS))
        assertEquals(true, preferences.getBoolean(PersistenceKeys.COLLECT_DEBUG_LOGS))
    }

    private fun entry(message: String) = DebugLogEntryDto(
        id = sequentialTestUuid(idCounter++),
        timestamp = 0,
        level = DebugLogLevel.INFO,
        subsystem = "test",
        category = "collection",
        message = message,
    )

    private suspend fun TestScope.recordThroughSharedBuffer(message: String): List<String> {
        val store = InMemoryDebugLogStore()
        val buffer = DebugLogBuffer(store, backgroundScope)
        DebugLogBuffer.record(entry(message))
        DebugLogBuffer.setShared(buffer)
        runCurrent()
        buffer.flush()
        DebugLogBuffer.setShared(null)
        return store.snapshot().map { it.message }
    }

    @Test
    fun flushAwaitsInFlightPersistence() = runTest {
        assertTrue(setDebugLogCollection(turnOn = true, preferences = InMemoryPreferencesStore()) {})
        val store = BlockingDebugLogStore()
        val buffer = DebugLogBuffer(store, backgroundScope)
        val firstFlush = launch {
            buffer.append(entry("first"))
            buffer.flush()
        }
        store.entered.await()

        var secondFlushCompleted = false
        val secondFlush = launch {
            buffer.flush()
            secondFlushCompleted = true
        }
        runCurrent()
        assertFalse(secondFlushCompleted)

        store.release.complete(Unit)
        firstFlush.join()
        secondFlush.join()
        assertTrue(secondFlushCompleted)
        assertEquals(listOf("first"), store.snapshot().map { it.message })
    }
}

private class BlockingDebugLogStore : DebugLogStore {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    private val inner = InMemoryDebugLogStore()

    suspend fun preload(entry: DebugLogEntryDto) = inner.saveDebugLogEntries(listOf(entry))

    suspend fun snapshot(): List<DebugLogEntryDto> = inner.snapshot()

    override suspend fun saveDebugLogEntries(entries: List<DebugLogEntryDto>) {
        if (!entered.isCompleted) entered.complete(Unit)
        release.await()
        inner.saveDebugLogEntries(entries)
    }

    override suspend fun fetchDebugLogEntries(since: Long, limit: Int) = inner.fetchDebugLogEntries(since, limit)

    override suspend fun countDebugLogEntries() = inner.countDebugLogEntries()

    override suspend fun pruneDebugLogEntries(olderThanMillis: Long, keepCount: Int) {
        inner.pruneDebugLogEntries(olderThanMillis, keepCount)
    }

    override suspend fun clearDebugLogEntries() = inner.clearDebugLogEntries()
}

private class ClearFailsDebugLogStore : DebugLogStore {
    var clearFault: Throwable? = null
    private val inner = InMemoryDebugLogStore()

    suspend fun preload(entry: DebugLogEntryDto) = inner.saveDebugLogEntries(listOf(entry))

    suspend fun snapshot(): List<DebugLogEntryDto> = inner.snapshot()

    override suspend fun saveDebugLogEntries(entries: List<DebugLogEntryDto>) = inner.saveDebugLogEntries(entries)

    override suspend fun fetchDebugLogEntries(since: Long, limit: Int) = inner.fetchDebugLogEntries(since, limit)

    override suspend fun countDebugLogEntries() = inner.countDebugLogEntries()

    override suspend fun pruneDebugLogEntries(olderThanMillis: Long, keepCount: Int) {
        inner.pruneDebugLogEntries(olderThanMillis, keepCount)
    }

    override suspend fun clearDebugLogEntries() {
        clearFault?.let { throw it }
        inner.clearDebugLogEntries()
    }
}
