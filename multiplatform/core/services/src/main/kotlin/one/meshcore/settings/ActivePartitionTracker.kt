package one.meshcore.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.chat.ChatCoordinatorRegistry
import one.meshcore.chat.ChatThreadStore
import one.meshcore.connection.lastConnectedRadioId
import one.meshcore.model.Uuid
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.stores.RustChatThreadStore
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class ActivePartitionTracker private constructor(
    private val storeFactory: (Uuid) -> ChatThreadStore,
    private val scope: CoroutineScope,
    private val preferences: PreferencesStore,
    private val liveRadioId: () -> Uuid?,
    private val fixtureRadioId: () -> Uuid? = { null },
    activeRadioIdFlow: StateFlow<Uuid?>? = null,
) {
    constructor(
        rustHostProvider: RustRuntimeHostProvider,
        scope: CoroutineScope,
        preferences: PreferencesStore,
        liveRadioId: () -> Uuid?,
        fixtureRadioId: () -> Uuid? = { null },
        activeRadioIdFlow: StateFlow<Uuid?>? = null,
    ) : this(
        storeFactory = { radioId -> RustChatThreadStore({ radioId }, rustHostProvider) },
        scope = scope,
        preferences = preferences,
        liveRadioId = liveRadioId,
        fixtureRadioId = fixtureRadioId,
        activeRadioIdFlow = activeRadioIdFlow,
    )

    @kotlin.concurrent.Volatile
    private var lastKnownRadioId: Uuid? = null
    private val stateLock = ReentrantLock()
    private val partitionMutex = Mutex()
    private val _currentRadioId = MutableStateFlow<Uuid?>(null)
    private val _dataRestoredGeneration = MutableStateFlow(0)

    private var threadRegistryRadioId: Uuid? = null
    private var threadRegistry: ChatCoordinatorRegistry? = null
    private var threadStore: ChatThreadStore? = null

    val currentRadioId: StateFlow<Uuid?> = _currentRadioId.asStateFlow()
    val dataRestoredGeneration: StateFlow<Int> = _dataRestoredGeneration.asStateFlow()

    init {
        _currentRadioId.value = currentRadioId()
        if (activeRadioIdFlow != null) {
            scope.launch {
                activeRadioIdFlow.collect {
                    _currentRadioId.value = currentRadioId()
                }
            }
        }
    }

    fun currentRadioId(): Uuid? = liveRadioId() ?: fixtureRadioId() ?: lastKnownRadioId

    suspend fun refresh() {
        partitionMutex.withLock {
            lastKnownRadioId = preferences.lastConnectedRadioId()
            _currentRadioId.value = currentRadioId()
            if (lastKnownRadioId == null) {
                dropThreads()
            }
        }
    }

    suspend fun resetAfterDataRestore() {
        partitionMutex.withLock {
            lastKnownRadioId = preferences.lastConnectedRadioId()
            dropThreads()
            _currentRadioId.value = currentRadioId()
            _dataRestoredGeneration.value += 1
        }
    }

    suspend fun dropOfflinePartition() {
        partitionMutex.withLock {
            lastKnownRadioId = null
            dropThreads()
            _currentRadioId.value = currentRadioId()
        }
    }

    fun threadCoordinatorRegistry(radioId: Uuid): ChatCoordinatorRegistry = ensureThreadPartition(radioId).registry

    fun threadChatStore(radioId: Uuid): ChatThreadStore = ensureThreadPartition(radioId).store

    private fun ensureThreadPartition(radioId: Uuid): ThreadPartition = stateLock.withLock {
        val existingRegistry = threadRegistry
        val existingStore = threadStore
        if (threadRegistryRadioId == radioId && existingRegistry != null && existingStore != null) {
            return@withLock ThreadPartition(existingRegistry, existingStore)
        }
        dropThreads()
        val store = storeFactory(radioId)
        val registry = ChatCoordinatorRegistry(store, scope)
        threadStore = store
        threadRegistry = registry
        threadRegistryRadioId = radioId
        ThreadPartition(registry, store)
    }

    private fun dropThreads() = stateLock.withLock {
        threadRegistry?.tearDown()
        threadRegistry = null
        threadStore = null
        threadRegistryRadioId = null
    }

    private class ThreadPartition(val registry: ChatCoordinatorRegistry, val store: ChatThreadStore)
}
