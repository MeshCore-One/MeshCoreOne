package one.meshcore.cache

class CostBoundedLruCache<K : Any, V : Any>(
    private val maxCount: Int,
    private val maxCostBytes: Int,
    private val sizeOf: (V) -> Int,
) {
    private val entries = LinkedHashMap<K, V>(0, LOAD_FACTOR, true)
    private var totalCost = 0

    fun get(key: K): V? = entries[key]

    // Reads without touching access order; iteration never mutates access-order state.
    fun peek(key: K): V? {
        for ((entryKey, value) in entries) {
            if (entryKey == key) return value
        }
        return null
    }

    fun snapshot(): Map<K, V> {
        val copy = HashMap<K, V>(entries.size)
        for ((key, value) in entries) copy[key] = value
        return copy
    }

    fun put(key: K, value: V) {
        entries.remove(key)?.let { totalCost -= sizeOf(it) }
        entries[key] = value
        totalCost += sizeOf(value)
        evictWhileOverBudget()
    }

    fun clear() {
        entries.clear()
        totalCost = 0
    }

    private fun evictWhileOverBudget() {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext() && (entries.size > maxCount || totalCost > maxCostBytes)) {
            val eldest = iterator.next()
            totalCost -= sizeOf(eldest.value)
            iterator.remove()
        }
    }

    private companion object {
        const val LOAD_FACTOR = 0.75f
    }
}
