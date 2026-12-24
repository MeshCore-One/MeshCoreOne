package one.meshcore.tools

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.di.AppClock
import one.meshcore.model.Uuid
import one.meshcore.settings.ActivePartitionTracker
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
@ContributesIntoMap(AppScope::class)
@ViewModelKey
class NoiseFloorViewModel(
    parentScope: CoroutineScope? = null,
    private val dependencies: Dependencies,
    private val nowEpochMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : ViewModel() {
    @Inject
    constructor(
        activeSession: ActiveSessionProvider,
        activePartition: ActivePartitionTracker,
        clock: AppClock,
    ) : this(
        parentScope = null,
        dependencies = Dependencies(
            fetchReading = {
                val services = activeSession.services
                if (activeSession.connectionState.value.isReady && services != null) {
                    suspend { services.fetchNoiseFloorReading(clock.nowEpochMillis()) }
                } else {
                    null
                }
            },
            sessionOwner = { activeSession.services },
            radioId = { activePartition.currentRadioId() },
        ),
        nowEpochMillis = clock::nowEpochMillis,
    )
    data class Dependencies(
        val fetchReading: () -> (suspend () -> NoiseFloorReading?)?,
        val sessionOwner: () -> Any?,
        val radioId: () -> Uuid?,
    )

    data class Messages(val disconnected: String, val unableToRead: String)

    @Immutable
    data class State(
        val readings: List<NoiseFloorReading> = emptyList(),
        val chartStartEpochMs: Long? = null,
        val isPolling: Boolean = false,
        val errorMessage: String? = null,
    )

    private class Binding(val fetch: (suspend () -> NoiseFloorReading?)?, val owner: Any?, val radio: Uuid?) {
        fun matches(other: Binding): Boolean = owner === other.owner &&
            radio == other.radio &&
            (fetch != null) == (other.fetch != null) &&
            (owner != null || fetch === other.fetch)
    }

    private val ownerJob = if (parentScope != null) SupervisorJob(parentScope.coroutineContext[Job]) else null
    private val scope = if (parentScope != null) {
        CoroutineScope(parentScope.coroutineContext + checkNotNull(ownerJob))
    } else {
        viewModelScope
    }
    private val updates = MutableStateFlow(State())
    val state = updates.asStateFlow()
    private val mounts = mutableSetOf<Long>()
    private var nextMount = 0L
    private var generation = 0L
    private var pollJob: Job? = null
    private var activeBinding: Binding? = null
    private var radioId: Uuid? = null
    private var messages: Messages? = null
    private var lastPoll: NoiseFloorPoll? = null

    fun updateMessages(messages: Messages) {
        this.messages = messages
        updates.update {
            it.copy(
                errorMessage = when (lastPoll) {
                    NoiseFloorPoll.Disconnected -> messages.disconnected
                    NoiseFloorPoll.ReadFailed -> messages.unableToRead
                    else -> null
                },
            )
        }
    }

    fun shown(messages: Messages): Long {
        updateMessages(messages)
        reconcileRadio()
        val token = ++nextMount
        mounts.add(token)
        startPolling()
        return token
    }

    fun hidden(token: Long) {
        mounts.remove(token)
        if (mounts.isEmpty()) stopPolling()
    }

    fun close() {
        mounts.clear()
        stopPolling()
        ownerJob?.cancel()
    }

    override fun onCleared() {
        close()
        super.onCleared()
    }

    private fun binding() = Binding(dependencies.fetchReading(), dependencies.sessionOwner(), dependencies.radioId())

    private fun reconcileRadio() {
        val current = dependencies.radioId() ?: return
        if (radioId != null && radioId != current) {
            lastPoll = null
            updates.update { State(isPolling = it.isPolling) }
        }
        radioId = current
    }

    private fun startPolling() {
        if (!scope.isActive) return
        val binding = binding()
        if (pollJob?.isActive == true && activeBinding?.matches(binding) == true) return
        val token = ++generation
        pollJob?.cancel()
        activeBinding = binding
        updates.update { it.copy(isPolling = true, chartStartEpochMs = it.chartStartEpochMs ?: nowEpochMillis()) }
        pollJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                pollWhileShown(token)
            } finally {
                if (scope.isActive && generation == token) {
                    pollJob = null
                    activeBinding = null
                    updates.update { it.copy(isPolling = false) }
                }
            }
        }
        pollJob?.start()
    }

    private fun stopPolling() {
        generation++
        pollJob?.cancel()
        pollJob = null
        activeBinding = null
        updates.update { it.copy(isPolling = false) }
    }

    private suspend fun pollWhileShown(token: Long) {
        while (mounts.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            reconcileRadio()
            updates.update { it.copy(chartStartEpochMs = it.chartStartEpochMs ?: nowEpochMillis()) }
            val captured = binding()
            val fetch = captured.fetch
            val poll = if (fetch == null ||
                captured.radio == null
            ) {
                NoiseFloorPoll.Disconnected
            } else {
                pollNoiseFloor(fetch)
            }
            currentCoroutineContext().ensureActive()
            if (generation == token && captured.matches(binding())) {
                lastPoll = poll
                val copy = requireNotNull(messages)
                updates.update {
                    val next = applyNoiseFloorPoll(poll, it.readings, copy.disconnected, copy.unableToRead)
                    it.copy(readings = next.readings, errorMessage = next.errorMessage)
                }
            }
            delay(NOISE_FLOOR_POLL_INTERVAL_MS)
        }
    }
}
