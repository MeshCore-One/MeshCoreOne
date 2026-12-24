package one.meshcore.room.ui

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.battery.OCVPreset
import one.meshcore.contact.ContactService
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.StatusResponse
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.model.Uuid
import one.meshcore.remotenode.LPPDataPoint
import one.meshcore.remotenode.MeshError
import one.meshcore.remotenode.NodeSnapshotService
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.displayablePoints
import one.meshcore.remotenode.previousStatusSnapshotOrNull
import one.meshcore.remotenode.publicKeyPrefix
import one.meshcore.remotenode.ui.NodeSectionError
import one.meshcore.remotenode.ui.OcvCurveAccess
import one.meshcore.remotenode.ui.OcvCurveController
import one.meshcore.remotenode.ui.OcvCurveKeys
import one.meshcore.remotenode.ui.OcvCurveState
import one.meshcore.remotenode.ui.RemoteSectionRequest
import one.meshcore.remotenode.ui.StatusReadingState
import one.meshcore.remotenode.ui.currentRemoteRequest
import one.meshcore.room.RoomAdminService
import one.meshcore.room.RoomServerError
import one.meshcore.runExceptionFallback
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

class RoomStatusViewModel(
    scope: CoroutineScope,
    private var session: RemoteNodeSessionDto,
    private val dependencies: Dependencies,
) : AutoCloseable {
    private val ownerJob = SupervisorJob(scope.coroutineContext[Job])
    private val scope = CoroutineScope(scope.coroutineContext + ownerJob)

    class Dependencies(
        val roomAdminService: () -> RoomAdminService?,
        val nodeSnapshotService: () -> NodeSnapshotService? = { null },
        val contactService: () -> ContactService? = { null },
        val radioId: () -> Uuid? = { null },
        val isRadioConnected: () -> Boolean = { true },
        val nowEpochSeconds: () -> Double = {
            @OptIn(ExperimentalTime::class)
            Clock.System.now().epochSeconds.toDouble()
        },
    )

    private val _state = MutableStateFlow(RoomStatusState())
    val state: StateFlow<RoomStatusState> = _state.asStateFlow()

    var isClosed = false
    private var historyJob: Job? = null
    val refresh = RoomStatusRefresh(
        scope = this.scope,
        sessionProvider = { this.session },
        dependencies = dependencies,
        state = _state,
        reloadHistory = ::loadHistory,
        isClosed = { isClosed },
    )
    private val ocv = OcvCurveController(
        scope = this.scope,
        access = OcvCurveAccess(
            publicKey = session.publicKey,
            contactService = dependencies.contactService,
            radioId = dependencies.radioId,
            isRadioConnected = dependencies.isRadioConnected,
        ),
        state = _state,
        copyOcv = { fields ->
            copy(
                ocvLoaded = fields.loaded,
                ocvPreset = fields.preset,
                ocvValues = fields.values,
                ocvError = fields.error,
                isSavingOcv = fields.saving,
            )
        },
    )

    fun loadHistory() {
        val snapshots = dependencies.nodeSnapshotService() ?: return
        historyJob?.cancel()
        historyJob = scope.launch {
            val rows = currentRemoteRequest({ !isClosed && dependencies.nodeSnapshotService() === snapshots }) {
                runExceptionFallback(onFailure = { emptyList() }) {
                    snapshots.fetchSnapshots(session.publicKey)
                }
            }
            _state.update { it.copy(historySnapshots = rows) }
        }
    }

    fun setStatusExpanded(expanded: Boolean) {
        _state.update { it.copy(statusExpanded = expanded) }
        val current = _state.value
        if (expanded) ocv.load()
        if (expanded && !current.statusLoaded && !current.isLoadingStatus) requestStatus()
    }

    fun setTelemetryExpanded(expanded: Boolean) {
        _state.update { it.copy(telemetryExpanded = expanded) }
        val current = _state.value
        if (expanded) ocv.load()
        if (expanded && !current.telemetryLoaded && !current.isLoadingTelemetry) requestTelemetry()
    }

    fun setBatteryCurveExpanded(expanded: Boolean) {
        _state.update { it.copy(batteryCurveExpanded = expanded) }
        val current = _state.value
        if (expanded && !current.ocvLoaded) ocv.load()
    }

    fun selectOcvPreset(preset: OCVPreset) = ocv.select(preset)

    fun commitOcvValues(values: List<Int>) = ocv.commit(values)

    fun requestStatus() {
        if (!isClosed) refresh.requestStatus()
    }

    fun requestTelemetry() {
        if (!isClosed) refresh.requestTelemetry()
    }

    internal fun updateSession(value: RemoteNodeSessionDto) {
        session = value.copy(publicKey = value.publicKey.copyOf())
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        ownerJob.cancel()
    }

    companion object {
        const val OCV_LOAD_FAILED_KEY = OcvCurveKeys.LOAD_FAILED
        const val OCV_SAVE_NO_CONTACT_KEY = OcvCurveKeys.SAVE_NO_CONTACT
        const val OCV_SAVE_FAILED_KEY = OcvCurveKeys.SAVE_FAILED
    }
}

@Immutable
data class RoomStatusState(
    val statusExpanded: Boolean = false,
    val isLoadingStatus: Boolean = false,
    val statusLoaded: Boolean = false,
    val statusSectionError: NodeSectionError? = null,
    override val status: StatusResponse? = null,
    override val previousStatusSnapshot: NodeStatusSnapshotDto? = null,
    val telemetryExpanded: Boolean = false,
    val isLoadingTelemetry: Boolean = false,
    val telemetryLoaded: Boolean = false,
    val telemetrySectionError: NodeSectionError? = null,
    override val telemetryDataPoints: List<LPPDataPoint> = emptyList(),
    val batteryCurveExpanded: Boolean = false,
    override val ocvLoaded: Boolean = false,
    override val ocvPreset: OCVPreset = OCVPreset.LI_ION,
    override val ocvValues: List<Int> = OCVPreset.LI_ION.ocvArray,
    override val ocvError: NodeSectionError? = null,
    override val isSavingOcv: Boolean = false,
    val historySnapshots: List<NodeStatusSnapshotDto> = emptyList(),
) : StatusReadingState,
    OcvCurveState

class RoomStatusRefresh(
    private val scope: CoroutineScope,
    private val sessionProvider: () -> RemoteNodeSessionDto,
    private val dependencies: RoomStatusViewModel.Dependencies,
    private val state: MutableStateFlow<RoomStatusState>,
    private val reloadHistory: () -> Unit,
    private val isClosed: () -> Boolean = { false },
) {
    private val session get() = sessionProvider()
    private val statusRequest = RemoteSectionRequest(scope)
    private val telemetryRequest = RemoteSectionRequest(scope)

    fun requestStatus() {
        if (isClosed()) return
        val service = dependencies.roomAdminService() ?: return
        statusRequest.launch(
            begin = { state.update { it.copy(isLoadingStatus = true, statusSectionError = null) } },
            onCancel = { state.update { it.copy(isLoadingStatus = false) } },
            onFailure = { error -> failStatus(error.toRoomSectionError()) },
        ) {
            val isCurrent = { !isClosed() && dependencies.roomAdminService() === service }
            val response = currentRemoteRequest(isCurrent) {
                service.requestStatus(session.id, MeshRequestPriority.INTERACTIVE)
            }
            applyStatus(response, isCurrent)
        }
    }

    fun requestTelemetry() {
        if (isClosed()) return
        val service = dependencies.roomAdminService() ?: return
        telemetryRequest.launch(
            begin = { state.update { it.copy(isLoadingTelemetry = true, telemetrySectionError = null) } },
            onCancel = { state.update { it.copy(isLoadingTelemetry = false) } },
            onFailure = { error ->
                state.update {
                    it.copy(isLoadingTelemetry = false, telemetrySectionError = error.toRoomSectionError())
                }
            },
        ) {
            val isCurrent = { !isClosed() && dependencies.roomAdminService() === service }
            val response = currentRemoteRequest(isCurrent) {
                service.requestTelemetry(session.id, MeshRequestPriority.INTERACTIVE)
            }
            applyTelemetry(response, isCurrent)
        }
    }

    private suspend fun applyTelemetry(response: TelemetryResponse, isCurrent: () -> Boolean) {
        currentRemoteRequest(isCurrent) { Unit }
        val prefix = response.publicKeyPrefix
        val mismatch = prefix.isNotEmpty() && !prefix.contentEquals(session.publicKeyPrefix)
        if (mismatch) {
            state.update { it.copy(isLoadingTelemetry = false) }
            return
        }
        val points = response.points.displayablePoints()
        state.update {
            it.copy(
                isLoadingTelemetry = false,
                telemetryLoaded = true,
                telemetrySectionError = null,
                telemetryDataPoints = points,
            )
        }
        reloadHistory()
    }

    private suspend fun applyStatus(response: StatusResponse, isCurrent: () -> Boolean) {
        currentRemoteRequest(isCurrent) { Unit }
        if (!response.publicKeyPrefix.contentEquals(session.publicKeyPrefix)) {
            state.update { it.copy(isLoadingStatus = false) }
            return
        }
        val previous = currentRemoteRequest(isCurrent) {
            previousStatusSnapshotOrNull(
                snapshots = dependencies.nodeSnapshotService(),
                nodePublicKey = session.publicKey,
                before = dependencies.nowEpochSeconds(),
            )
        }
        state.update {
            it.copy(
                status = response,
                statusLoaded = true,
                isLoadingStatus = false,
                statusSectionError = null,
                previousStatusSnapshot = previous,
            )
        }
        reloadHistory()
    }

    private fun failStatus(error: NodeSectionError) {
        state.update { it.copy(isLoadingStatus = false, statusSectionError = error) }
    }
}

private fun Exception.toRoomSectionError(): NodeSectionError = when (this) {
    is RoomServerError.SessionNotFound -> NodeSectionError.Failed
    else -> toSectionError()
}

private fun Exception.toSectionError(): NodeSectionError = when {
    isTimeout -> NodeSectionError.Timeout
    else -> message?.takeIf { it.isNotBlank() }?.let { NodeSectionError.Message(it) } ?: NodeSectionError.Failed
}

private val Exception.isTimeout: Boolean
    get() = this is MeshError.Timeout ||
        this is RemoteNodeError.Timeout ||
        (this is RoomServerError.SessionError && error is MeshError.Timeout)
