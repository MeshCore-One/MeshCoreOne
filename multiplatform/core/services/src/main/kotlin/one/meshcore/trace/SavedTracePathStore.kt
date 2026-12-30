package one.meshcore.trace

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.backup.SavedTracePathDto
import one.meshcore.backup.TracePathRunDto
import one.meshcore.model.Uuid
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

interface SavedTracePathStore {
    suspend fun fetchSavedTracePaths(radioID: Uuid): List<SavedTracePathDto>

    suspend fun fetchSavedTracePath(id: Uuid): SavedTracePathDto?

    suspend fun createSavedTracePath(
        radioID: Uuid,
        name: String,
        pathBytes: ByteArray,
        hashSize: Int,
        initialRun: TracePathRunDto?,
    ): SavedTracePathDto

    suspend fun createSavedTracePath(
        radioID: Uuid,
        name: String,
        pathBytes: ByteArray,
        hashWidth: TraceHashWidth,
        isAutoReturn: Boolean = false,
        initialRun: TracePathRunDto? = null,
    ): SavedTracePathDto = createSavedTracePath(radioID, name, pathBytes, hashWidth.byteCount, initialRun)

    suspend fun updateSavedTracePathName(id: Uuid, name: String)

    suspend fun deleteSavedTracePath(id: Uuid)

    suspend fun appendTracePathRun(pathID: Uuid, run: TracePathRunDto)
}

@OptIn(ExperimentalTime::class)
class InMemorySavedTracePathStore(
    private val newId: () -> Uuid = Uuid::random,
    private val now: () -> Double = { Clock.System.now().epochSeconds.toDouble() },
) : SavedTracePathStore {
    private val mutex = Mutex()
    private val paths = mutableListOf<SavedTracePathDto>()

    override suspend fun fetchSavedTracePaths(radioID: Uuid): List<SavedTracePathDto> = mutex.withLock {
        paths.filter { it.radioID == radioID }.sortedByDescending { it.createdDate }
    }

    override suspend fun fetchSavedTracePath(id: Uuid): SavedTracePathDto? = mutex.withLock {
        paths.firstOrNull { it.id == id }
    }

    override suspend fun createSavedTracePath(
        radioID: Uuid,
        name: String,
        pathBytes: ByteArray,
        hashSize: Int,
        initialRun: TracePathRunDto?,
    ): SavedTracePathDto = mutex.withLock {
        val dto = SavedTracePathDto(
            id = newId(),
            radioID = radioID,
            name = name,
            pathBytes = pathBytes,
            hashSize = hashSize,
            createdDate = now(),
            runs = initialRun?.let { listOf(it) } ?: emptyList(),
        )
        paths += dto
        dto
    }

    override suspend fun createSavedTracePath(
        radioID: Uuid,
        name: String,
        pathBytes: ByteArray,
        hashWidth: TraceHashWidth,
        isAutoReturn: Boolean,
        initialRun: TracePathRunDto?,
    ): SavedTracePathDto = mutex.withLock {
        val dto = SavedTracePathDto(
            id = newId(),
            radioID = radioID,
            name = name,
            pathBytes = pathBytes,
            hashSize = hashWidth.byteCount,
            createdDate = now(),
            runs = initialRun?.let { listOf(it) } ?: emptyList(),
            isAutoReturn = isAutoReturn,
        )
        paths += dto
        dto
    }

    override suspend fun updateSavedTracePathName(id: Uuid, name: String) = mutex.withLock {
        val index = paths.indexOfFirst { it.id == id }
        if (index >= 0) paths[index] = paths[index].copy(name = name)
        Unit
    }

    override suspend fun deleteSavedTracePath(id: Uuid) = mutex.withLock {
        paths.removeAll { it.id == id }
        Unit
    }

    override suspend fun appendTracePathRun(pathID: Uuid, run: TracePathRunDto) = mutex.withLock {
        val index = paths.indexOfFirst { it.id == pathID }
        if (index >= 0) paths[index] = paths[index].copy(runs = paths[index].runs + run)
        Unit
    }
}
