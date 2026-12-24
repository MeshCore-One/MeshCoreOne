package one.meshcore.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okio.Path.Companion.toPath
import one.meshcore.runLoggedException
import java.io.File
import java.util.concurrent.atomic.AtomicLong

interface PreferencesStore {
    val writeGeneration: Long get() = 0L
    val restoreGeneration: Long get() = 0L

    fun observeString(key: String): Flow<String?> = flow { emit(getString(key)) }

    fun observeBoolean(key: String): Flow<Boolean?> = flow { emit(getBoolean(key)) }

    fun observeInt(key: String): Flow<Int?> = flow { emit(getInt(key)) }

    fun observeDouble(key: String): Flow<Double?> = flow { emit(getDouble(key)) }

    suspend fun getString(key: String): String?

    suspend fun getBoolean(key: String): Boolean?

    suspend fun getInt(key: String): Int?

    suspend fun getDouble(key: String): Double?

    suspend fun putString(key: String, value: String)

    suspend fun putBoolean(key: String, value: Boolean)

    suspend fun putInt(key: String, value: Int)

    suspend fun putDouble(key: String, value: Double)

    suspend fun remove(key: String)

    suspend fun snapshot(): Map<String, Any>

    suspend fun putIfAbsent(key: String, value: PreferenceWrite): Boolean = storeSplitIfAbsent(key, value)

    suspend fun putAllIfAbsent(entries: Map<String, PreferenceWrite>): List<String> {
        if (entries.isEmpty()) return emptyList()
        val written = mutableListOf<String>()
        for ((key, value) in entries) {
            if (putIfAbsent(key, value)) written += key
        }
        return written
    }
}

private suspend fun PreferencesStore.storeSplitIfAbsent(key: String, value: PreferenceWrite): Boolean {
    val absent = when (value) {
        is PreferenceWrite.Text -> getString(key) == null
        is PreferenceWrite.Bool -> getBoolean(key) == null
        is PreferenceWrite.Count -> getInt(key) == null
    }
    if (absent) {
        when (value) {
            is PreferenceWrite.Text -> putString(key, value.value)
            is PreferenceWrite.Bool -> putBoolean(key, value.value)
            is PreferenceWrite.Count -> putInt(key, value.value)
        }
    }
    return absent
}

sealed interface PreferenceWrite {
    data class Text(val value: String) : PreferenceWrite
    data class Bool(val value: Boolean) : PreferenceWrite
    data class Count(val value: Int) : PreferenceWrite
}

class ObservedPref<T>(
    initial: T,
    private val scope: CoroutineScope,
    flow: Flow<T>,
    private val onChanged: ((T) -> Unit)? = null,
    private val write: suspend (T) -> Unit,
) {
    private val lock = Any()
    private val _state = MutableStateFlow(initial)
    val state: StateFlow<T> = _state.asStateFlow()
    private var inFlight = 0
    private var hasPending = false
    private var pending: T? = null
    private var writeToken = 0L

    init {
        scope.launch {
            flow.collect { emitted ->
                val notifyValue: T? = synchronized(lock) {
                    if (hasPending) {
                        if (emitted == pending) {
                            hasPending = false
                            pending = null
                            _state.value = emitted
                            emitted
                        } else {
                            null
                        }
                    } else if (inFlight == 0) {
                        _state.value = emitted
                        emitted
                    } else {
                        null
                    }
                }
                if (notifyValue != null) onChanged?.invoke(notifyValue)
            }
        }
    }

    fun set(value: T) {
        val token: Long = synchronized(lock) {
            inFlight += 1
            writeToken += 1
            pending = value
            hasPending = true
            _state.value = value
            writeToken
        }
        onChanged?.invoke(value)
        scope.launch {
            try {
                write(value)
            } finally {
                synchronized(lock) {
                    inFlight = (inFlight - 1).coerceAtLeast(0)
                    // Clear un-echoed pending (thrown write or distinctUntilChanged no-op) once no write supersedes it.
                    if (inFlight == 0 && writeToken == token) {
                        hasPending = false
                        pending = null
                    }
                }
            }
        }
    }
}

suspend fun <T> runPreferences(
    warning: (String) -> Unit,
    failure: String,
    fallback: () -> T,
    block: suspend () -> T,
): T = runLoggedException(warning, failure, fallback, block)

class DataStorePreferencesStore constructor(internal val dataStore: DataStore<Preferences>) : PreferencesStore {
    private val mutableWriteGeneration = AtomicLong(0L)
    private val mutableRestoreGeneration = AtomicLong(0L)

    override val writeGeneration: Long
        get() = mutableWriteGeneration.get()

    override val restoreGeneration: Long
        get() = mutableRestoreGeneration.get()

    fun <T> observe(key: Preferences.Key<T>): Flow<T?> =
        dataStore.data.map { prefs -> prefs[key] }.distinctUntilChanged()

    override fun observeString(key: String): Flow<String?> = observe(stringPreferencesKey(key))

    override fun observeBoolean(key: String): Flow<Boolean?> = observe(booleanPreferencesKey(key))

    override fun observeInt(key: String): Flow<Int?> = observe(intPreferencesKey(key))

    override fun observeDouble(key: String): Flow<Double?> = observe(doublePreferencesKey(key))

    override suspend fun getString(key: String): String? = getOrNull<String>(stringPreferencesKey(key))

    override suspend fun getBoolean(key: String): Boolean? = getOrNull<Boolean>(booleanPreferencesKey(key))

    override suspend fun getInt(key: String): Int? = getOrNull<Int>(intPreferencesKey(key))

    override suspend fun getDouble(key: String): Double? = getOrNull<Double>(doublePreferencesKey(key))

    private suspend inline fun <reified T> getOrNull(key: Preferences.Key<T>): T? =
        (dataStore.data.first()[key] as Any?) as? T

    override suspend fun putString(key: String, value: String) {
        dataStore.edit { it[stringPreferencesKey(key)] = value }
        mutableWriteGeneration.incrementAndGet()
    }

    override suspend fun putBoolean(key: String, value: Boolean) {
        dataStore.edit { it[booleanPreferencesKey(key)] = value }
        mutableWriteGeneration.incrementAndGet()
    }

    override suspend fun putInt(key: String, value: Int) {
        dataStore.edit { it[intPreferencesKey(key)] = value }
        mutableWriteGeneration.incrementAndGet()
    }

    override suspend fun putDouble(key: String, value: Double) {
        dataStore.edit { it[doublePreferencesKey(key)] = value }
        mutableWriteGeneration.incrementAndGet()
    }

    override suspend fun remove(key: String) {
        // A logical key is written with one type, but clear every typed variant so a value can never
        // survive a remove because it was stored under a different primitive than the remover assumes.
        dataStore.edit { prefs ->
            prefs.remove(stringPreferencesKey(key))
            prefs.remove(booleanPreferencesKey(key))
            prefs.remove(intPreferencesKey(key))
            prefs.remove(doublePreferencesKey(key))
        }
        mutableWriteGeneration.incrementAndGet()
    }

    override suspend fun snapshot(): Map<String, Any> =
        dataStore.data.first().asMap().entries.associate { it.key.name to it.value }

    override suspend fun putIfAbsent(key: String, value: PreferenceWrite): Boolean {
        // DataStore may run the transform again. The last run is the one that commits.
        var wrote = false
        dataStore.edit { prefs ->
            wrote = prefs.storeIfAbsent(key, value)
        }
        if (wrote) mutableWriteGeneration.incrementAndGet()
        return wrote
    }

    override suspend fun putAllIfAbsent(entries: Map<String, PreferenceWrite>): List<String> {
        if (entries.isEmpty()) return emptyList()
        var written: List<String> = emptyList()
        dataStore.edit { prefs ->
            val batchWritten = mutableListOf<String>()
            for ((key, value) in entries) {
                if (prefs.storeIfAbsent(key, value)) batchWritten += key
            }
            written = batchWritten
        }
        if (written.isNotEmpty()) {
            mutableRestoreGeneration.incrementAndGet()
            mutableWriteGeneration.incrementAndGet()
        }
        return written
    }

    companion object {
        private const val CORRUPT_SNAPSHOT_MAX_AGE_MILLIS = 7L * 24L * 60L * 60L * 1000L

        fun atPath(
            path: String,
            nowMillis: Long = System.currentTimeMillis(),
            cleanupScope: CoroutineScope? = null,
            cleanupDispatcher: CoroutineDispatcher = Dispatchers.IO,
            dataStoreScope: CoroutineScope = CoroutineScope(
                SupervisorJob(cleanupScope?.coroutineContext?.get(kotlinx.coroutines.Job)) + cleanupDispatcher,
            ),
            onCorruption: (Throwable) -> Unit = {},
        ): DataStorePreferencesStore = atPath(
            producePath = { path },
            nowMillis = nowMillis,
            cleanupScope = cleanupScope,
            cleanupDispatcher = cleanupDispatcher,
            dataStoreScope = dataStoreScope,
            onCorruption = onCorruption,
        )

        fun atPath(
            producePath: () -> String,
            nowMillis: Long = System.currentTimeMillis(),
            cleanupScope: CoroutineScope? = null,
            cleanupDispatcher: CoroutineDispatcher = Dispatchers.IO,
            dataStoreScope: CoroutineScope = CoroutineScope(
                SupervisorJob(cleanupScope?.coroutineContext?.get(kotlinx.coroutines.Job)) + cleanupDispatcher,
            ),
            onCorruption: (Throwable) -> Unit = {},
        ): DataStorePreferencesStore {
            val resolvedPath = lazy(LazyThreadSafetyMode.SYNCHRONIZED, producePath)
            val targetScope = cleanupScope ?: dataStoreScope
            targetScope.launch(cleanupDispatcher) {
                cleanupStaleCorruptSnapshot(resolvedPath.value, nowMillis)
            }
            return DataStorePreferencesStore(
                PreferenceDataStoreFactory.createWithPath(
                    corruptionHandler = ReplaceFileCorruptionHandler { error ->
                        snapshotCorruptPreferences(resolvedPath.value, error)
                        onCorruption(error)
                        emptyPreferences()
                    },
                    scope = dataStoreScope,
                    produceFile = {
                        val path = resolvedPath.value
                        File(path).parentFile?.mkdirs()
                        path.toPath()
                    },
                ),
            )
        }

        internal fun cleanupStaleCorruptSnapshot(
            path: String,
            nowMillis: Long = System.currentTimeMillis(),
            maxAgeMillis: Long = CORRUPT_SNAPSHOT_MAX_AGE_MILLIS,
        ) {
            runCatching {
                val backup = File("$path.corrupt")
                if (backup.isFile && nowMillis - backup.lastModified() >= maxAgeMillis) {
                    backup.delete()
                }
            }
        }

        internal fun snapshotCorruptPreferences(path: String, error: Throwable) {
            System.err.println(
                "DataStore corruption detected at $path; backing up before reset: " +
                    "${error::class.simpleName}: ${error.message.orEmpty()}",
            )
            runCatching {
                val source = File(path)
                if (source.isFile) {
                    source.copyTo(File("$path.corrupt"), overwrite = true)
                }
            }
        }
    }
}

private fun MutablePreferences.storeIfAbsent(key: String, value: PreferenceWrite): Boolean = when (value) {
    is PreferenceWrite.Text -> storeTypedIfAbsent(stringPreferencesKey(key), value.value)
    is PreferenceWrite.Bool -> storeTypedIfAbsent(booleanPreferencesKey(key), value.value)
    is PreferenceWrite.Count -> storeTypedIfAbsent(intPreferencesKey(key), value.value)
}

private fun <T> MutablePreferences.storeTypedIfAbsent(key: Preferences.Key<T>, value: T): Boolean {
    val absent = !contains(key)
    if (absent) this[key] = value
    return absent
}
