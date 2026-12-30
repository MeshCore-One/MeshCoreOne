package one.meshcore.tools

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import one.meshcore.backup.SavedTracePathDto
import one.meshcore.contact.UserLocation
import one.meshcore.map.LatLng
import one.meshcore.map.MapFilterHost
import one.meshcore.map.MapFilterState
import one.meshcore.model.Uuid
import one.meshcore.pathedit.RecentHopsStore
import one.meshcore.runExceptionFallback
import one.meshcore.tools.TracePathViewModel.ResultPresentation
import one.meshcore.trace.SavedTracePathStore
import one.meshcore.trace.TracePathBuilder
import one.meshcore.trace.TracePathWaiter
import one.meshcore.trace.TraceResult

fun TracePathViewModel.setVisible(value: Boolean) {
    visible = value
    if (!value) {
        errorJob?.cancel()
        errorJob = null
    }
}
fun TracePathViewModel.consumeStoredResult(): Boolean {
    val snapshot = state.value
    val eligible = visible && resultPresentation == ResultPresentation.PENDING && snapshot.successId != null
    val canPresent = !snapshot.isRunning || snapshot.batchProgress != null
    val hasResult = snapshot.result?.success == true && !snapshot.mapMode
    if (eligible && canPresent && hasResult) {
        resultPresentation = ResultPresentation.PRESENTED
        return true
    }
    return false
}
fun TracePathViewModel.dismissResult() {
    if (!visible) {
        if (resultPresentation == ResultPresentation.PRESENTED) resultPresentation = ResultPresentation.PENDING
        return
    }
    resultPresentation = ResultPresentation.DISMISSED
    if (state.value.batchProgress != null && state.value.isRunning) cancelRun()
}
fun TracePathViewModel.cancelRun() {
    epoch += 1L
    runJob?.cancel()
    runJob = null
    mutableState.update { it.copy(isRunning = false, batchProgress = null) }
}

fun TracePathViewModel.isBatchInProgress(): Boolean {
    val current = state.value
    val index = current.batchProgress?.first ?: 0
    return current.batchEnabled && index > 0 && index <= current.batchCount
}

fun TracePathViewModel.isBatchComplete(): Boolean {
    val current = state.value
    return current.batchEnabled && current.batchResults.size == current.batchCount
}
fun TracePathViewModel.clearPath() {
    cancelRun()
    builder.clearPath()
    setError(null)
    mutableState.update { it.copy(result = null, batchResults = emptyList(), successId = null) }
    resultPresentation = ResultPresentation.PENDING
}
fun TracePathViewModel.reset() {
    cancelRun()
    loadJob?.cancel()
    errorJob?.cancel()
    builder.reset()
    mutableState.update { options ->
        TracePathViewModel.State(
            autoReturn = options.autoReturn,
            batchEnabled = options.batchEnabled,
            batchCount = options.batchCount,
            mapMode = options.mapMode,
            mapFilter = options.mapFilter,
            ownerGeneration = options.ownerGeneration + 1L,
        )
    }
    resultPresentation = ResultPresentation.PENDING
}

fun TracePathViewModel.attach(): Long {
    visibilityGeneration += 1L
    setVisible(true)
    return visibilityGeneration
}
fun TracePathViewModel.detach(token: Long, showingResult: Boolean) {
    if (token != visibilityGeneration) return
    setVisible(false)
    if (showingResult) dismissResult()
}

class TracePathViewModel(
    val scope: CoroutineScope,
    val dependencies: Dependencies,
    recents: RecentHopsStore? = null,
    initialState: State = State(),
) {
    data class Dependencies(
        val runner: () -> (suspend (ByteArray, Int, Int) -> TraceResult)?,
        val builder: TracePathBuilder.Dependencies,
        val deviceHashMode: suspend () -> Int?,
        val deviceLocation: () -> LatLng?,
        val savedPathStore: SavedTracePathStore?,
        val messages: () -> Messages,
    )
    data class Messages(val emptyPath: String, val failed: String, val allFailed: String, val loadFailed: String)

    @Immutable
    data class State(
        val autoReturn: Boolean = true,
        val batchEnabled: Boolean = false,
        val batchCount: Int = DEFAULT_BATCH_COUNT,
        val isRunning: Boolean = false,
        val batchProgress: Pair<Int, Int>? = null,
        val result: TraceResult? = null,
        val batchResults: List<TraceResult> = emptyList(),
        val errorMessage: String? = null,
        val savedPaths: List<SavedTracePathDto> = emptyList(),
        val deviceHashMode: Int? = null,
        val mapMode: Boolean = false,
        val mapFilter: MapFilterState = MapFilterState.seed(MapFilterHost.TRACE_PATH),
        val successId: Long? = null,
        val ownerGeneration: Long = 0L,
    )
    data class Owner(val epoch: Long, val radioId: Uuid?)
    enum class ResultPresentation { PENDING, PRESENTED, DISMISSED }

    val mutableState = MutableStateFlow(initialState)
    val state: StateFlow<State> = mutableState.asStateFlow()
    val builder = TracePathBuilder(
        scope,
        TracePathBuilder.Dependencies(
            contactService = dependencies.builder.contactService,
            radioId = dependencies.builder.radioId,
            devicePathHashMode = { state.value.deviceHashMode },
            supportsHashSizeOverride = dependencies.builder.supportsHashSizeOverride,
            discoveredNodes = dependencies.builder.discoveredNodes,
            userLocation = { dependencies.deviceLocation()?.let { UserLocation(it.latitude, it.longitude) } },
        ),
        recents,
        onHopEdited = { setError(null) },
        onTraceHashModeSet = {
            setError(null)
            mutableState.update { it.copy(result = null) }
        },
    )
    var epoch = 0L
    var runJob: Job? = null
    internal var loadJob: Job? = null
    var errorJob: Job? = null
    internal var visible = false
    internal var visibilityGeneration = 0L
    internal var loadedRadio: Uuid? = null
    var successSequence = 0L
    var resultPresentation = ResultPresentation.PENDING

    fun owner(): Owner = Owner(epoch, dependencies.builder.radioId())
    fun owns(owner: Owner): Boolean = owner.epoch == epoch &&
        (dependencies.builder.radioId() == null || dependencies.builder.radioId() == owner.radioId)

    private companion object {
        const val DEFAULT_BATCH_COUNT = 3
    }
}

class TracePathWorkspace(
    private val scope: CoroutineScope,
    private val dependencies: Dependencies,
    private val waiter: TracePathWaiter? = null,
) : SessionToolWorkspace {
    data class Dependencies(
        val runner: () -> (suspend (ByteArray, Int, Int) -> TraceResult)?,
        val builder: TracePathBuilder.Dependencies,
        val deviceHashMode: suspend () -> Int?,
        val deviceLocation: () -> LatLng?,
        val savedPathStore: SavedTracePathStore?,
        val recents: RecentHopsStore?,
    )
    data class Messages(val emptyPath: String, val failed: String, val allFailed: String, val loadFailed: String)
    private var messages: Messages? = null
    private var model: TracePathViewModel? = null

    val currentModel: TracePathViewModel? get() = model
    val savedPathStore: SavedTracePathStore? get() = dependencies.savedPathStore

    fun bind(messages: Messages): TracePathViewModel {
        this.messages = messages
        return model ?: TracePathViewModel(
            scope,
            TracePathViewModel.Dependencies(
                runner = dependencies.runner,
                builder = dependencies.builder,
                deviceHashMode = dependencies.deviceHashMode,
                deviceLocation = dependencies.deviceLocation,
                savedPathStore = dependencies.savedPathStore,
                messages = {
                    val current = requireNotNull(this.messages)
                    TracePathViewModel.Messages(
                        current.emptyPath,
                        current.failed,
                        current.allFailed,
                        current.loadFailed,
                    )
                },
            ),
            dependencies.recents,
        ).also { model = it }
    }
    fun reset() = reset { true }

    override fun reset(isCurrentOwner: () -> Boolean) {
        scope.launch {
            if (isCurrentOwner()) {
                waiter?.reset()
                model?.reset()
            }
        }
    }

    fun reattach() = reattach { true }

    override fun reattach(isCurrentOwner: () -> Boolean) {
        scope.launch {
            if (isCurrentOwner()) {
                waiter?.reattach()
                model?.load()
            }
        }
    }

    override fun expireDeadline() {
        scope.launch { waiter?.expireDeadline() }
    }
}

fun TracePathViewModel.setAutoReturn(value: Boolean) {
    mutableState.update { it.copy(autoReturn = value) }
}

fun TracePathViewModel.loadSavedPath(pathBytes: ByteArray, hashSize: Int, isAutoReturn: Boolean = false) {
    val autoReturn = builder.loadSavedPath(pathBytes, hashSize, isAutoReturn) ?: return
    setAutoReturn(autoReturn)
}

fun TracePathViewModel.loadSavedPath(saved: SavedTracePathDto) =
    loadSavedPath(saved.pathBytes, saved.hashSize, saved.isAutoReturn)
fun TracePathViewModel.setBatchEnabled(value: Boolean) {
    mutableState.update { current ->
        if (value || current.isRunning) {
            current.copy(batchEnabled = value)
        } else {
            current.copy(batchEnabled = false, batchProgress = null, batchResults = emptyList())
        }
    }
}

fun TracePathViewModel.clearBatchState() {
    mutableState.update { it.copy(batchProgress = null, batchResults = emptyList()) }
}
fun TracePathViewModel.setBatchCount(value: Int) {
    mutableState.update { it.copy(batchCount = value.coerceIn(MIN_BATCH_COUNT, MAX_BATCH_COUNT)) }
}
fun TracePathViewModel.setMapMode(value: Boolean) {
    mutableState.update { it.copy(mapMode = value) }
}
fun TracePathViewModel.setMapFilter(value: MapFilterState) {
    mutableState.update { it.copy(mapFilter = value) }
}
fun TracePathViewModel.setError(message: String?) {
    errorJob?.cancel()
    mutableState.update { it.copy(errorMessage = message) }
    if (visible && message != null) {
        val owner = owner()
        errorJob = scope.launch {
            delay(ERROR_AUTO_CLEAR_MS)
            if (owns(owner) && state.value.errorMessage == message) {
                mutableState.update { it.copy(errorMessage = null) }
            }
        }
    }
}
const val MIN_BATCH_COUNT = 3
const val MAX_BATCH_COUNT = 5
const val INTER_TRACE_BUFFER_MS = 500L
private const val ERROR_AUTO_CLEAR_MS = 4_000L

fun TracePathViewModel.load() {
    val radio = dependencies.builder.radioId()
    if (loadedRadio != null && radio != null && loadedRadio != radio) reset()
    if (radio != null) loadedRadio = radio
    loadJob?.cancel()
    val owner = owner()
    val store = dependencies.builder.contactStore()
    loadJob = scope.launch {
        val mode = runExceptionFallback({ null }, dependencies.deviceHashMode)
        currentCoroutineContext().ensureActive()
        if (!owns(owner) || dependencies.builder.contactStore() !== store) return@launch
        mutableState.update { it.copy(deviceHashMode = mode) }
        builder.load()
        currentCoroutineContext().ensureActive()
        if (owns(owner)) reloadSaved(owner)
    }
}
suspend fun TracePathViewModel.reloadSaved(owner: TracePathViewModel.Owner = owner()) {
    val store = dependencies.savedPathStore
    val radio = owner.radioId
    if (!owns(owner)) return
    if (store == null || radio == null) {
        mutableState.update { it.copy(savedPaths = emptyList()) }
        return
    }
    try {
        val paths = store.fetchSavedTracePaths(radio)
        currentCoroutineContext().ensureActive()
        if (owns(owner)) mutableState.update { it.copy(savedPaths = paths) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        if (owns(owner)) {
            mutableState.update { it.copy(savedPaths = emptyList()) }
            setError(dependencies.messages().loadFailed)
        }
    }
}

fun TracePathViewModel.publishSavedPaths(
    owner: TracePathViewModel.Owner,
    paths: List<one.meshcore.backup.SavedTracePathDto>,
) {
    if (owns(owner)) mutableState.update { it.copy(savedPaths = paths) }
}
