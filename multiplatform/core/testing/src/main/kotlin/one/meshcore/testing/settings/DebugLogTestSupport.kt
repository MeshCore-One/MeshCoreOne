package one.meshcore.testing.settings

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.settings.DebugLogBuffer
import one.meshcore.settings.DebugLogEntryDto
import one.meshcore.settings.DebugLogStore

suspend fun enableDebugLogCollectionForTest() {
    DebugLogBuffer.resetCollectionForTest()
    check(DebugLogBuffer.enableCollection())
}

suspend fun resetDebugLogCollectionAfterTest() {
    DebugLogBuffer.setShared(null)
    DebugLogBuffer.resetCollectionForTest()
}

class InMemoryDebugLogStore : DebugLogStore {
    private val mutex = Mutex()
    private val entries = mutableListOf<DebugLogEntryDto>()

    override suspend fun saveDebugLogEntries(entries: List<DebugLogEntryDto>) = mutex.withLock {
        this.entries += entries
    }

    override suspend fun fetchDebugLogEntries(since: Long, limit: Int): List<DebugLogEntryDto> = mutex.withLock {
        entries.asReversed().asSequence().filter { it.timestamp >= since }.take(limit).toList()
    }

    override suspend fun countDebugLogEntries(): Int = mutex.withLock { entries.size }

    override suspend fun pruneDebugLogEntries(olderThanMillis: Long, keepCount: Int) = mutex.withLock {
        entries.removeAll { it.timestamp < olderThanMillis }
        if (entries.size > keepCount) {
            val drop = entries.size - keepCount
            entries.sortedBy { it.timestamp }.take(drop).forEach { entries.remove(it) }
        }
        Unit
    }

    override suspend fun clearDebugLogEntries() = mutex.withLock { entries.clear() }

    suspend fun snapshot(): List<DebugLogEntryDto> = mutex.withLock { entries.toList() }
}
