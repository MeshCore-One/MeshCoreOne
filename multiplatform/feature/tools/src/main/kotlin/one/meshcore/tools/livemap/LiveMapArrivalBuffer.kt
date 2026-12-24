package one.meshcore.tools.livemap

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import one.meshcore.tools.RxLogEntry

class LiveMapArrivalBuffer(val maxCapacity: Int = DEFAULT_MAX_CAPACITY) {
    private val entries = ArrayDeque<RxLogEntry>(maxCapacity.coerceAtLeast(1))

    val size: Int get() = entries.size

    fun isEmpty(): Boolean = entries.isEmpty()

    fun clear() {
        entries.clear()
    }

    fun snapshot(): List<RxLogEntry> = entries.toList()

    fun replaceAll(items: List<RxLogEntry>) {
        entries.clear()
        val sorted = items.sortedByDescending { it.receivedAtEpochMs }.take(maxCapacity)
        entries.addAll(sorted)
    }

    fun insert(entry: RxLogEntry): RxLogEntry? {
        if (maxCapacity <= 0) return entry
        if (entries.isEmpty() || entry.receivedAtEpochMs >= entries.first().receivedAtEpochMs) {
            entries.addFirst(entry)
        } else if (entries.size >= maxCapacity && entry.receivedAtEpochMs <= entries.last().receivedAtEpochMs) {
            return entry
        } else {
            val insertIndex = findDescendingInsertIndex(entry.receivedAtEpochMs)
            entries.add(insertIndex, entry)
        }
        return if (entries.size > maxCapacity) entries.removeLast() else null
    }

    private fun findDescendingInsertIndex(timestampMs: Long): Int {
        var low = 0
        var high = entries.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (entries[mid].receivedAtEpochMs >= timestampMs) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return low
    }

    companion object {
        const val DEFAULT_MAX_CAPACITY = 1000
    }
}

class LiveMapTimelineCoalescer(
    private val scope: CoroutineScope,
    private val windowMs: Long = DEFAULT_COALESCE_WINDOW_MS,
    private val onFlush: () -> Unit,
) {
    private var pendingJob: Job? = null
    private var dirty = false

    fun schedule() {
        dirty = true
        if (pendingJob?.isActive == true) return
        pendingJob = scope.launch {
            delay(windowMs)
            pendingJob = null
            if (dirty) {
                dirty = false
                onFlush()
            }
        }
    }

    fun flushNow() {
        pendingJob?.cancel()
        pendingJob = null
        if (dirty) {
            dirty = false
            onFlush()
        }
    }

    fun cancel() {
        pendingJob?.cancel()
        pendingJob = null
        dirty = false
    }

    companion object {
        const val DEFAULT_COALESCE_WINDOW_MS = 100L
    }
}
