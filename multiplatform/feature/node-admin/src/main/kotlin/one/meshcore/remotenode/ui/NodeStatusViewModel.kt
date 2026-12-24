package one.meshcore.remotenode.ui

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import one.meshcore.backup.NeighborSnapshotEntry
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.battery.OCVPreset
import one.meshcore.contact.ContactService
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.Neighbour
import one.meshcore.meshcore.StatusResponse
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.model.Uuid
import one.meshcore.remotenode.LPPDataPoint
import one.meshcore.remotenode.NeighborBaseline
import one.meshcore.remotenode.NodeLocationFix
import one.meshcore.remotenode.NodeSnapshotService
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.RepeaterAdminService
import one.meshcore.remotenode.displayablePoints
import one.meshcore.remotenode.isAdmin
import one.meshcore.remotenode.previousStatusSnapshotOrNull
import one.meshcore.remotenode.publicKeyPrefix
import one.meshcore.runExceptionFallback
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@Immutable
sealed interface NodeSectionError {
    data object Timeout : NodeSectionError

    data object Failed : NodeSectionError

    data class Message(val text: String) : NodeSectionError
}

// Load baseline snapshots and seenNeighborPrefixes before recording the current capture
// so a render never pairs a fresh baseline with a stale seen set.
@Immutable
data class NodeStatusState(
    val routePathExpanded: Boolean = false,
    val snapshotVersion: Long = 0,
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
    val ownerInfoExpanded: Boolean = false,
    val isLoadingOwnerInfo: Boolean = false,
    val ownerInfoLoaded: Boolean = false,
    val ownerInfoSectionError: NodeSectionError? = null,
    val ownerInfo: String? = null,
    val firmwareVersion: String? = null,
    val neighborsExpanded: Boolean = false,
    val isLoadingNeighbors: Boolean = false,
    val neighborsLoaded: Boolean = false,
    val neighborsSectionError: NodeSectionError? = null,
    val neighbors: List<Neighbour> = emptyList(),
    val neighborKeyDisplayByteCount: Int = NeighborPrefixResolver.MIN_KEY_DISPLAY_BYTE_COUNT,
    val previousNeighborSnapshot: NodeStatusSnapshotDto? = null,
    val seenNeighborPrefixes: Set<List<Byte>> = emptySet(),
    val isDiscovering: Boolean = false,
    val discoverySecondsRemaining: Int = 0,
    val batteryCurveExpanded: Boolean = false,
    override val ocvLoaded: Boolean = false,
    override val ocvPreset: OCVPreset = OCVPreset.LI_ION,
    override val ocvValues: List<Int> = OCVPreset.LI_ION.ocvArray,
    override val ocvError: NodeSectionError? = null,
    override val isSavingOcv: Boolean = false,
) : StatusReadingState,
    OcvCurveState

class NodeStatusViewModel(
    scope: CoroutineScope,
    internal var session: RemoteNodeSessionDto,
    val dependencies: Dependencies,
) : AutoCloseable {
    private val ownerJob = SupervisorJob(scope.coroutineContext[Job])
    val scope = CoroutineScope(scope.coroutineContext + ownerJob)

    class Dependencies(
        val repeaterAdminService: () -> RepeaterAdminService?,
        val nodeSnapshotService: () -> NodeSnapshotService? = { null },
        val contactService: () -> ContactService? = { null },
        val radioId: () -> Uuid? = { null },
        val isRadioConnected: () -> Boolean = { true },
        val nowEpochSeconds: () -> Double = {
            @OptIn(ExperimentalTime::class)
            Clock.System.now().epochSeconds.toDouble()
        },
    ) {
        var deviceHashSize: () -> Int? = { null }
    }

    val statusState = MutableStateFlow(NodeStatusState())
    val state: StateFlow<NodeStatusState> = statusState.asStateFlow()
    private val ocv = OcvCurveController(
        scope = this.scope,
        access = OcvCurveAccess(
            publicKey = session.publicKey,
            contactService = dependencies.contactService,
            radioId = dependencies.radioId,
            isRadioConnected = dependencies.isRadioConnected,
        ),
        state = statusState,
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
    val ocvJob: Job? get() = ocv.job

    internal val statusRequest = RemoteSectionRequest(this.scope)
    val statusJob: Job? get() = statusRequest.job
    internal val telemetryRequest = RemoteSectionRequest(this.scope)
    val telemetryJob: Job? get() = telemetryRequest.job
    internal val ownerInfoRequest = RemoteSectionRequest(this.scope)
    val ownerInfoJob: Job? get() = ownerInfoRequest.job
    internal val neighborsRequest = RemoteSectionRequest(this.scope)
    val neighborsJob: Job? get() = neighborsRequest.job
    var discoverJob: Job? = null
    internal var discoveryPollJob: Job? = null
    internal val discoveryNowMillis: Long get() = (dependencies.nowEpochSeconds() * DISCOVERY_TICK_MS).toLong()
    internal var discoveryGeneration = 0L
    internal var discoveryDeadlineMillis: Long? = null
    internal var discoveryPollsEnabled = false
    var isClosed = false
        private set

    fun setRoutePathExpanded(expanded: Boolean) {
        statusState.update { it.copy(routePathExpanded = expanded) }
    }

    internal fun updateSession(value: RemoteNodeSessionDto) {
        session = value.copy(publicKey = value.publicKey.copyOf())
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        ownerJob.cancel()
    }

    fun selectOcvPreset(preset: OCVPreset) = ocv.select(preset)

    fun commitOcvValues(values: List<Int>) = ocv.commit(values)

    fun loadOcvSettings() = ocv.load()

    companion object {
        internal const val DISCOVER_NEIGHBORS_COMMAND = "discover.neighbors"
        const val DISCOVERY_DURATION_SECONDS = 60
        const val DISCOVERY_POLL_INTERVAL_SECONDS = 5
        const val DISCOVERY_TICK_MS = 1_000L
        const val OCV_LOAD_FAILED_KEY = OcvCurveKeys.LOAD_FAILED
        const val OCV_SAVE_NO_CONTACT_KEY = OcvCurveKeys.SAVE_NO_CONTACT
        const val OCV_SAVE_FAILED_KEY = OcvCurveKeys.SAVE_FAILED
    }
}

fun NodeStatusViewModel.Dependencies.withDeviceHashSize(deviceHashSize: () -> Int?): NodeStatusViewModel.Dependencies =
    also { this.deviceHashSize = deviceHashSize }

data class StatusMetricDeltas(
    val batteryVolts: Double? = null,
    val snr: Double? = null,
    val rssi: Double? = null,
    val noiseFloor: Double? = null,
)

object NodeStatusDeltas {
    private const val MILLIVOLTS_PER_VOLT = 1000.0
    private const val NEAR_ZERO = 0.01
    private const val SNR_DELTA_MIN = 0.1

    fun fromStatus(current: StatusResponse, previous: NodeStatusSnapshotDto?): StatusMetricDeltas {
        if (previous == null) return StatusMetricDeltas()
        return StatusMetricDeltas(
            batteryVolts = previous.batteryMillivolts?.let {
                (current.battery - it).toDouble() / MILLIVOLTS_PER_VOLT
            },
            snr = previous.lastSNR?.let { current.lastSNR - it },
            rssi = previous.lastRSSI?.let { (current.lastRSSI - it).toDouble() },
            noiseFloor = previous.noiseFloor?.let { (current.noiseFloor - it).toDouble() },
        )
    }

    fun isVisible(delta: Double): Boolean = abs(delta) >= NEAR_ZERO

    fun neighborSnrDelta(current: Neighbour, previousEntries: List<NeighborSnapshotEntry>?): Double? {
        val previous = previousEntries?.firstOrNull { it.publicKeyPrefix.contentEquals(current.publicKeyPrefix) }
            ?: return null
        val delta = current.snr - previous.snr
        return if (abs(delta) >= SNR_DELTA_MIN) delta else null
    }

    fun isNewNeighbor(
        prefix: ByteArray,
        previousNeighborSnapshot: NodeStatusSnapshotDto?,
        seenPrefixes: Set<List<Byte>>,
    ): Boolean {
        if (previousNeighborSnapshot?.neighborSnapshots == null) return false
        return prefix.toList() !in seenPrefixes
    }

    fun disappearedNeighbors(
        current: List<Neighbour>,
        previousEntries: List<NeighborSnapshotEntry>?,
    ): List<NeighborSnapshotEntry> {
        if (previousEntries.isNullOrEmpty()) return emptyList()
        return previousEntries.filter { old ->
            current.none { it.publicKeyPrefix.contentEquals(old.publicKeyPrefix) }
        }
    }
}

interface StatusReadingState {
    val telemetryDataPoints: List<LPPDataPoint>
    val status: StatusResponse?
    val previousStatusSnapshot: NodeStatusSnapshotDto?

    val currentLocationFix: NodeLocationFix?
        get() = NodeLocationFix.primaryFix(telemetryDataPoints)

    val statusDeltas: StatusMetricDeltas
        get() {
            val current = status ?: return StatusMetricDeltas()
            return NodeStatusDeltas.fromStatus(current, previousStatusSnapshot)
        }
}

@Suppress("TooGenericExceptionCaught")
fun NodeStatusViewModel.startDiscovery() {
    if (isClosed || !session.isAdmin || statusState.value.isDiscovering) return
    val service = dependencies.repeaterAdminService() ?: return
    val generation = ++discoveryGeneration
    discoverJob?.cancel()
    discoveryPollsEnabled = true
    discoveryDeadlineMillis = null
    statusState.update {
        it.copy(
            isDiscovering = true,
            discoverySecondsRemaining = NodeStatusViewModel.DISCOVERY_DURATION_SECONDS,
            neighborsSectionError = null,
        )
    }
    val job = scope.launch(start = CoroutineStart.LAZY) {
        try {
            currentRemoteRequest({
                !isClosed && generation == discoveryGeneration && dependencies.repeaterAdminService() === service
            }) { service.sendCommand(session.id, NodeStatusViewModel.DISCOVER_NEIGHBORS_COMMAND) }
        } catch (cancelled: CancellationException) {
            if (scope.isActive && generation == discoveryGeneration) clearDiscovery()
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (generation != discoveryGeneration) return@launch
            clearDiscovery()
            statusState.update { it.copy(neighborsSectionError = error.toSectionError()) }
            return@launch
        }
        runDiscoveryCountdown(generation)
    }
    discoverJob = job
    job.start()
}

private suspend fun NodeStatusViewModel.runDiscoveryCountdown(generation: Long) {
    discoveryDeadlineMillis = discoveryNowMillis +
        NodeStatusViewModel.DISCOVERY_DURATION_SECONDS * NodeStatusViewModel.DISCOVERY_TICK_MS
    val countdownJob = currentCoroutineContext()[Job]
    var pollJob: Job? = null
    var tickCount = 0
    try {
        while (generation == discoveryGeneration) {
            delay(NodeStatusViewModel.DISCOVERY_TICK_MS)
            currentCoroutineContext().ensureActive()
            if (generation != discoveryGeneration) return
            val deadline = discoveryDeadlineMillis ?: return
            val remainingMillis = (deadline - discoveryNowMillis).coerceAtLeast(0L)
            val remaining = (
                (remainingMillis + NodeStatusViewModel.DISCOVERY_TICK_MS - 1L) /
                    NodeStatusViewModel.DISCOVERY_TICK_MS
                ).toInt()
            statusState.update { it.copy(discoverySecondsRemaining = remaining) }
            if (remaining == 0) break
            tickCount++
            if (
                discoveryPollsEnabled &&
                tickCount % NodeStatusViewModel.DISCOVERY_POLL_INTERVAL_SECONDS == 0 &&
                discoveryPollJob?.isActive != true
            ) {
                val launchedPoll = scope.launch(start = CoroutineStart.LAZY) {
                    val thisJob = currentCoroutineContext()[Job]
                    try {
                        pollNeighborsDuringDiscovery(generation)
                    } catch (cancelled: CancellationException) {
                        if (generation == discoveryGeneration && discoveryPollJob === thisJob) {
                            countdownJob?.cancel(cancelled)
                        }
                        throw cancelled
                    }
                }
                pollJob = launchedPoll
                discoveryPollJob = launchedPoll
                launchedPoll.start()
            }
        }
        if (generation == discoveryGeneration) clearDiscovery()
    } finally {
        pollJob?.cancel()
        if (pollJob != null && discoveryPollJob === pollJob) discoveryPollJob = null
        if (generation == discoveryGeneration) {
            discoverJob = null
            discoveryDeadlineMillis = null
            discoveryPollsEnabled = false
            statusState.update { it.copy(isDiscovering = false) }
        }
    }
}

fun NodeStatusViewModel.pauseDiscoveryPolls() {
    discoveryPollsEnabled = false
}

fun NodeStatusViewModel.stopDiscovery() {
    discoveryGeneration++
    discoverJob?.cancel()
    clearDiscovery()
}

fun NodeStatusViewModel.expireDiscoveryDeadline() {
    val deadline = discoveryDeadlineMillis ?: return
    if (!isClosed && discoveryNowMillis >= deadline) stopDiscovery()
}

@Suppress("TooGenericExceptionCaught")
private suspend fun NodeStatusViewModel.pollNeighborsDuringDiscovery(generation: Long) {
    val service = dependencies.repeaterAdminService() ?: return
    val isCurrent = {
        !isClosed && generation == discoveryGeneration && dependencies.repeaterAdminService() === service
    }
    try {
        val response = currentRemoteRequest(isCurrent) { service.fetchAllNeighbors(session.id) }
        applyNeighbors(response.neighbours, isCurrent)
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (generation == discoveryGeneration && dependencies.repeaterAdminService() !== service) return
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        if (isCurrent()) statusState.update { it.copy(neighborsSectionError = error.toSectionError()) }
    }
}

internal suspend fun NodeStatusViewModel.applyNeighbors(
    neighbors: List<Neighbour>,
    isCurrent: () -> Boolean = {
        true
    },
) {
    val currentOwner = { !isClosed && isCurrent() }
    val baseline = currentRemoteRequest(currentOwner) { loadNeighborBaseline() }
    statusState.update {
        it.copy(
            neighbors = neighbors,
            neighborsLoaded = true,
            isLoadingNeighbors = false,
            neighborsSectionError = null,
            previousNeighborSnapshot = baseline?.previous,
            seenNeighborPrefixes = baseline?.seenPrefixes ?: emptySet(),
            neighborKeyDisplayByteCount = NeighborPrefixResolver.keyDisplayByteCount(dependencies.deviceHashSize()),
        )
    }
    snapshotsRecorded()
}

private fun NodeStatusViewModel.clearDiscovery() {
    val activePoll = discoveryPollJob
    discoveryPollJob = null
    activePoll?.cancel()
    discoverJob = null
    discoveryDeadlineMillis = null
    discoveryPollsEnabled = false
    statusState.update { it.copy(isDiscovering = false, discoverySecondsRemaining = 0) }
}

suspend fun NodeStatusViewModel.applyStatus(response: StatusResponse, isCurrent: () -> Boolean = { true }): Boolean {
    val currentOwner = { !isClosed && isCurrent() }
    currentRemoteRequest(currentOwner) { Unit }
    if (!response.publicKeyPrefix.contentEquals(session.publicKeyPrefix)) return false
    val previous = currentRemoteRequest(currentOwner) {
        previousStatusSnapshotOrNull(
            snapshots = dependencies.nodeSnapshotService(),
            nodePublicKey = session.publicKey,
            before = dependencies.nowEpochSeconds(),
        )
    }
    statusState.update {
        it.copy(
            status = response,
            statusLoaded = true,
            isLoadingStatus = false,
            statusSectionError = null,
            previousStatusSnapshot = previous,
        )
    }
    snapshotsRecorded()
    return true
}

internal suspend fun NodeStatusViewModel.applyTelemetry(
    response: TelemetryResponse,
    isCurrent: () -> Boolean = {
        true
    },
): Boolean {
    val currentOwner = { !isClosed && isCurrent() }
    currentRemoteRequest(currentOwner) { Unit }
    val prefix = response.publicKeyPrefix
    val mismatch = prefix.isNotEmpty() && !prefix.contentEquals(session.publicKeyPrefix)
    if (mismatch) return false
    val points = response.points.displayablePoints()
    statusState.update {
        it.copy(
            isLoadingTelemetry = false,
            telemetryLoaded = true,
            telemetrySectionError = null,
            telemetryDataPoints = points,
        )
    }
    snapshotsRecorded()
    return true
}

internal suspend fun NodeStatusViewModel.loadNeighborBaseline(): NeighborBaseline? {
    val snapshots = dependencies.nodeSnapshotService() ?: return null
    return runExceptionFallback(onFailure = { null }) { snapshots.neighborBaseline(session.publicKey) }
}

internal fun NodeStatusViewModel.failStatus(error: NodeSectionError) {
    statusState.update { it.copy(isLoadingStatus = false, statusSectionError = error) }
}

internal fun Exception.toSectionError(): NodeSectionError {
    val text = message?.takeIf { it.isNotBlank() } ?: return NodeSectionError.Failed
    return NodeSectionError.Message(text)
}

internal fun NodeStatusViewModel.snapshotsRecorded() {
    statusState.update { it.copy(snapshotVersion = it.snapshotVersion + 1) }
}

fun NodeStatusViewModel.setStatusExpanded(expanded: Boolean) {
    statusState.update { it.copy(statusExpanded = expanded) }
    val current = statusState.value
    if (expanded) loadOcvSettings()
    if (expanded && !current.statusLoaded && !current.isLoadingStatus) requestStatus()
}

fun NodeStatusViewModel.setTelemetryExpanded(expanded: Boolean) {
    statusState.update { it.copy(telemetryExpanded = expanded) }
    val current = statusState.value
    if (expanded) loadOcvSettings()
    if (expanded && !current.telemetryLoaded && !current.isLoadingTelemetry) requestTelemetry()
}

fun NodeStatusViewModel.setOwnerInfoExpanded(expanded: Boolean) {
    statusState.update { it.copy(ownerInfoExpanded = expanded) }
    val current = statusState.value
    if (expanded && !current.ownerInfoLoaded && !current.isLoadingOwnerInfo) requestOwnerInfo()
}

fun NodeStatusViewModel.setNeighborsExpanded(expanded: Boolean) {
    statusState.update { it.copy(neighborsExpanded = expanded) }
    if (expanded && statusState.value.isDiscovering) {
        discoveryPollsEnabled = true
    } else if (!expanded) {
        pauseDiscoveryPolls()
    }
    val current = statusState.value
    if (expanded && !current.neighborsLoaded && !current.isLoadingNeighbors) requestNeighbors()
}

fun NodeStatusViewModel.setBatteryCurveExpanded(expanded: Boolean) {
    statusState.update { it.copy(batteryCurveExpanded = expanded) }
    val current = statusState.value
    if (expanded && !current.ocvLoaded) loadOcvSettings()
}

fun NodeStatusViewModel.requestStatus() {
    if (isClosed) return
    val service = dependencies.repeaterAdminService() ?: return
    statusRequest.launch(
        begin = { statusState.update { it.copy(isLoadingStatus = true, statusSectionError = null) } },
        onCancel = { statusState.update { it.copy(isLoadingStatus = false) } },
        onFailure = { failStatus(it.toStatusSectionError()) },
    ) {
        val isCurrent = { !isClosed && dependencies.repeaterAdminService() === service }
        val response = currentRemoteRequest(isCurrent) {
            service.requestStatus(session.id, MeshRequestPriority.INTERACTIVE)
        }
        if (!applyStatus(response, isCurrent)) statusState.update { it.copy(isLoadingStatus = false) }
    }
}

fun NodeStatusViewModel.requestTelemetry() {
    if (isClosed) return
    val service = dependencies.repeaterAdminService() ?: return
    telemetryRequest.launch(
        begin = { statusState.update { it.copy(isLoadingTelemetry = true, telemetrySectionError = null) } },
        onCancel = { statusState.update { it.copy(isLoadingTelemetry = false) } },
        onFailure = { error ->
            statusState.update {
                it.copy(isLoadingTelemetry = false, telemetrySectionError = error.toStatusSectionError())
            }
        },
    ) {
        val isCurrent = { !isClosed && dependencies.repeaterAdminService() === service }
        val response = currentRemoteRequest(isCurrent) {
            service.requestTelemetry(session.id, MeshRequestPriority.INTERACTIVE)
        }
        if (!applyTelemetry(response, isCurrent)) statusState.update { it.copy(isLoadingTelemetry = false) }
    }
}

fun NodeStatusViewModel.requestOwnerInfo() {
    if (isClosed) return
    val service = dependencies.repeaterAdminService() ?: return
    ownerInfoRequest.launch(
        begin = { statusState.update { it.copy(isLoadingOwnerInfo = true, ownerInfoSectionError = null) } },
        onCancel = { statusState.update { it.copy(isLoadingOwnerInfo = false) } },
        onFailure = { error ->
            statusState.update {
                it.copy(isLoadingOwnerInfo = false, ownerInfoSectionError = error.toStatusSectionError())
            }
        },
    ) {
        val isCurrent = { !isClosed && dependencies.repeaterAdminService() === service }
        val response = currentRemoteRequest(isCurrent) {
            service.requestOwnerInfo(session.id, MeshRequestPriority.INTERACTIVE)
        }
        statusState.update {
            it.copy(
                ownerInfo = response.ownerInfo,
                firmwareVersion = response.firmwareVersion.ifEmpty { null },
                ownerInfoLoaded = true,
                isLoadingOwnerInfo = false,
            )
        }
    }
}

fun NodeStatusViewModel.requestNeighbors() {
    if (isClosed) return
    if (statusState.value.isDiscovering) return
    val service = dependencies.repeaterAdminService() ?: return
    neighborsRequest.launch(
        begin = { statusState.update { it.copy(isLoadingNeighbors = true, neighborsSectionError = null) } },
        onCancel = { statusState.update { it.copy(isLoadingNeighbors = false) } },
        onFailure = { error ->
            statusState.update {
                it.copy(isLoadingNeighbors = false, neighborsSectionError = error.toStatusSectionError())
            }
        },
    ) {
        val isCurrent = { !isClosed && dependencies.repeaterAdminService() === service }
        val response = currentRemoteRequest(isCurrent) {
            service.fetchAllNeighbors(session.id, priority = MeshRequestPriority.INTERACTIVE)
        }
        applyNeighbors(response.neighbours, isCurrent)
    }
}

private fun Throwable.toStatusSectionError(): NodeSectionError = when (this) {
    is RemoteNodeError.Timeout -> NodeSectionError.Timeout
    is Exception -> toSectionError()
    else -> throw this
}
