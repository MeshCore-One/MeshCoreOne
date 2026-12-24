package one.meshcore.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

class InMemoryPreferencesStore(initial: Map<String, Any> = emptyMap(), val mutex: Mutex = Mutex()) :
    PreferencesStore {
    val values = initial.toMutableMap()
    private val snapshotState = MutableStateFlow(initial.toMap())

    @Volatile
    override var writeGeneration: Long = 0L
        private set

    @Volatile
    override var restoreGeneration: Long = 0L
        private set

    override suspend fun snapshot(): Map<String, Any> = mutex.withLock { values.toMap() }

    override fun observeString(key: String): Flow<String?> =
        snapshotState.map { it[key] as? String }.distinctUntilChanged()

    override fun observeBoolean(key: String): Flow<Boolean?> =
        snapshotState.map { it[key] as? Boolean }.distinctUntilChanged()

    override fun observeInt(key: String): Flow<Int?> = snapshotState.map { it[key] as? Int }.distinctUntilChanged()

    override fun observeDouble(key: String): Flow<Double?> =
        snapshotState.map { it[key] as? Double }.distinctUntilChanged()

    override suspend fun getString(key: String): String? = mutex.withLock { values[key] as? String }

    override suspend fun getBoolean(key: String): Boolean? = mutex.withLock { values[key] as? Boolean }

    override suspend fun getInt(key: String): Int? = mutex.withLock { values[key] as? Int }

    override suspend fun getDouble(key: String): Double? = mutex.withLock { values[key] as? Double }

    override suspend fun putString(key: String, value: String) = writeValue(key, value)

    override suspend fun putBoolean(key: String, value: Boolean) = writeValue(key, value)

    override suspend fun putInt(key: String, value: Int) = writeValue(key, value)

    override suspend fun putDouble(key: String, value: Double) = writeValue(key, value)

    override suspend fun remove(key: String) {
        mutex.withLock {
            values.remove(key)
            publishMutation()
        }
    }

    override suspend fun putIfAbsent(key: String, value: PreferenceWrite): Boolean = mutex.withLock {
        val absent = !values.containsKey(key)
        if (absent) {
            values[key] = value.stored()
            publishMutation()
        }
        absent
    }

    override suspend fun putAllIfAbsent(entries: Map<String, PreferenceWrite>): List<String> {
        if (entries.isEmpty()) return emptyList()
        return mutex.withLock {
            val written = mutableListOf<String>()
            for ((key, value) in entries) {
                if (!values.containsKey(key)) {
                    values[key] = value.stored()
                    written += key
                }
            }
            if (written.isNotEmpty()) publishRestore()
            written
        }
    }

    private suspend fun writeValue(key: String, value: Any) {
        mutex.withLock {
            values[key] = value
            publishMutation()
        }
    }

    private fun publishRestore() {
        restoreGeneration += 1
        publishMutation()
    }

    private fun publishMutation() {
        writeGeneration += 1
        snapshotState.value = values.toMap()
    }
}

private fun PreferenceWrite.stored(): Any = when (this) {
    is PreferenceWrite.Text -> value
    is PreferenceWrite.Bool -> value
    is PreferenceWrite.Count -> value
}
