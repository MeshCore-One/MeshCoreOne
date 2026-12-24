package one.meshcore.remotenode.ui

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import one.meshcore.battery.BatteryOcv
import one.meshcore.battery.OCVPreset
import one.meshcore.battery.OcvEditorState
import one.meshcore.contact.ContactService
import one.meshcore.contact.getContact
import one.meshcore.contact.runOcvCurveSave
import one.meshcore.contact.updateContactOCVSettings
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.model.Uuid
import one.meshcore.remotenode.LPPDataPoint
import one.meshcore.remotenode.MeshError
import one.meshcore.remotenode.NodeLocationFix
import one.meshcore.remotenode.RemoteCliNoReplyKind
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.SensorAdminService
import one.meshcore.remotenode.SensorSetting
import one.meshcore.remotenode.classifyRemoteCliNoReply
import one.meshcore.remotenode.displayablePoints
import one.meshcore.remotenode.toMeshError
import one.meshcore.runExceptionFallback
import kotlin.time.Duration

class NodeTelemetryViewModel(
    private val scope: CoroutineScope,
    private val publicKey: ByteArray,
    private val dependencies: Dependencies,
) : AutoCloseable {
    class Dependencies(
        val requestTelemetry: () -> (suspend (ByteArray) -> TelemetryResponse)?,
        val expectedPrefix: ByteArray? = null,
        val ocvValues: List<Int> = OCVPreset.LI_ION.ocvArray,
    )

    private val _state = MutableStateFlow(NodeTelemetryState(ocvValues = dependencies.ocvValues))
    private var closed = false
    val state: StateFlow<NodeTelemetryState> = _state.asStateFlow()

    private var job: Job? = null
    private var requestGeneration = 0L

    fun setExpanded(expanded: Boolean) {
        if (closed || !scope.isActive) return
        _state.update { it.copy(expanded = expanded) }
        val current = _state.value
        if (expanded && !current.loaded && !current.isLoading) {
            requestTelemetry()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun requestTelemetry() {
        if (closed || !scope.isActive) return
        job?.cancel()
        val generation = ++requestGeneration
        _state.update { it.copy(isLoading = true, sectionError = null) }
        job = scope.launch {
            try {
                val request = dependencies.requestTelemetry() ?: throw MeshError.NotConnected
                val response = request(publicKey)
                applyResponse(response)
            } catch (cancelled: CancellationException) {
                // A re-entry already set its own spinner; only the latest request clears it.
                if (requestGeneration == generation) _state.update { it.copy(isLoading = false) }
                throw cancelled
            } catch (error: Exception) {
                _state.update {
                    it.copy(isLoading = false, sectionError = error.toTelemetrySectionError())
                }
            }
        }
    }

    override fun close() {
        closed = true
        job?.cancel()
        job = null
    }

    private fun applyResponse(response: TelemetryResponse) {
        val expected = dependencies.expectedPrefix
        val prefixMismatch = expected != null &&
            response.publicKeyPrefix.isNotEmpty() &&
            !response.publicKeyPrefix.contentEquals(expected)
        if (prefixMismatch) {
            _state.update { it.copy(isLoading = false) }
        } else {
            val points = response.points.displayablePoints()
            _state.update {
                it.copy(
                    isLoading = false,
                    loaded = true,
                    sectionError = null,
                    dataPoints = points,
                    currentLocationFix = NodeLocationFix.primaryFix(points),
                )
            }
        }
    }
}

@Immutable
data class NodeTelemetryState(
    val expanded: Boolean = false,
    val isLoading: Boolean = false,
    val loaded: Boolean = false,
    val sectionError: NodeSectionError? = null,
    val dataPoints: List<LPPDataPoint> = emptyList(),
    val ocvValues: List<Int> = OCVPreset.LI_ION.ocvArray,
    val currentLocationFix: NodeLocationFix? = null,
)

private fun Exception.toTelemetrySectionError(): NodeSectionError {
    val mapped = (this as? MeshBridgeException)?.toMeshError() ?: this
    return when (mapped) {
        is MeshError.Timeout, is RemoteNodeError.Timeout -> NodeSectionError.Timeout
        is MeshError.NotConnected -> NodeSectionError.Failed
        else -> {
            val text = mapped.message?.takeIf { it.isNotBlank() }
            if (text != null) NodeSectionError.Message(text) else NodeSectionError.Failed
        }
    }
}

class OcvCurveAccess(
    val publicKey: ByteArray,
    val contactService: () -> ContactService?,
    val radioId: () -> Uuid?,
    val isRadioConnected: () -> Boolean,
)

interface OcvCurveState {
    val ocvLoaded: Boolean
    val ocvPreset: OCVPreset
    val ocvValues: List<Int>
    val ocvError: NodeSectionError?
    val isSavingOcv: Boolean
}

@Immutable
data class OcvCurveFields(
    val loaded: Boolean,
    val preset: OCVPreset,
    val values: List<Int>,
    val error: NodeSectionError?,
    val saving: Boolean,
)

object OcvCurveKeys {
    const val LOAD_FAILED = "ocv_load_failed"
    const val SAVE_NO_CONTACT = "ocv_save_no_contact"
    const val SAVE_FAILED = "ocv_save_failed"
}

class OcvCurveController<S : OcvCurveState>(
    private val scope: CoroutineScope,
    private val access: OcvCurveAccess,
    private val state: MutableStateFlow<S>,
    private val copyOcv: S.(OcvCurveFields) -> S,
) {
    internal var job: Job? = null
        private set
    private var contactId: Uuid? = null
    private var generation = 0L

    fun select(preset: OCVPreset) {
        if (!scope.isActive) return
        if (preset == OCVPreset.CUSTOM) return
        val values = preset.ocvArray
        write { curve(preset = preset, values = values, error = null) }
        persist(preset, values)
    }

    fun commit(values: List<Int>) {
        if (!scope.isActive) return
        val current = state.value
        if (current.ocvPreset != OCVPreset.CUSTOM && values == current.ocvPreset.ocvArray) return
        val errorKey = BatteryOcv.validationErrorKey(values)
        if (errorKey != null) {
            write { curve(error = NodeSectionError.Message(errorKey)) }
            return
        }
        write { curve(preset = OCVPreset.CUSTOM, values = values, error = null) }
        persist(OCVPreset.CUSTOM, values)
    }

    fun load() {
        if (!scope.isActive || job?.isActive == true) return
        val service = access.contactService() ?: return
        val radio = access.radioId() ?: return
        if (contactId != null && state.value.ocvLoaded) return
        val token = ++generation
        job?.cancel()
        job = scope.launch {
            runExceptionFallback<Unit>(
                onFailure = {
                    if (scope.isActive && generation == token) {
                        write { curve(loaded = true, error = NodeSectionError.Message(OcvCurveKeys.LOAD_FAILED)) }
                    }
                },
            ) {
                val contact = currentRemoteRequest({
                    scope.isActive &&
                        generation == token &&
                        access.contactService() === service &&
                        access.radioId() == radio
                }) { service.getContact(radio, access.publicKey) }
                if (contact == null) {
                    apply(BatteryOcv.loadEditorState(null, null), contactId = null)
                } else {
                    contactId = contact.id
                    apply(
                        BatteryOcv.loadEditorState(contact.ocvPreset, contact.customOCVArrayString),
                        contactId = contact.id,
                    )
                }
            }
        }
    }

    private fun apply(editor: OcvEditorState, contactId: Uuid?) {
        this.contactId = contactId
        write { curve(loaded = true, preset = editor.preset, values = editor.values, error = null) }
    }

    private fun persist(preset: OCVPreset, values: List<Int>) {
        val service = access.contactService()
        val id = contactId
        if (service == null || id == null || !access.isRadioConnected()) {
            write { curve(error = NodeSectionError.Message(OcvCurveKeys.SAVE_NO_CONTACT)) }
            return
        }
        val radio = access.radioId()
        val token = ++generation
        job?.cancel()
        write { curve(saving = true, error = null) }
        job = scope.launch {
            runOcvCurveSave(
                onCancel = { if (scope.isActive && generation == token) write { curve(saving = false) } },
                onFailure = {
                    write {
                        curve(saving = false, error = NodeSectionError.Message(OcvCurveKeys.SAVE_FAILED))
                    }
                },
            ) {
                val isCurrent = {
                    scope.isActive &&
                        generation == token &&
                        access.contactService() === service &&
                        access.radioId() == radio
                }
                currentRemoteRequest(isCurrent) {
                    if (preset == OCVPreset.CUSTOM) {
                        service.updateContactOCVSettings(
                            contactID = id,
                            preset = OCVPreset.CUSTOM.rawValue,
                            customArray = BatteryOcv.encodeCustomArray(values),
                            isCurrent = isCurrent,
                        )
                    } else {
                        service.updateContactOCVSettings(
                            contactID = id,
                            preset = preset.rawValue,
                            customArray = null,
                            isCurrent = isCurrent,
                        )
                    }
                }
                write { curve(saving = false) }
            }
        }
    }

    private fun write(change: S.() -> OcvCurveFields) {
        state.update { current -> current.copyOcv(current.change()) }
    }

    private fun OcvCurveState.curve(
        loaded: Boolean = ocvLoaded,
        preset: OCVPreset = ocvPreset,
        values: List<Int> = ocvValues,
        error: NodeSectionError? = ocvError,
        saving: Boolean = isSavingOcv,
    ) = OcvCurveFields(loaded, preset, values, error, saving)
}

enum class SensorSettingsStatus { SAVED, REBOOT_SENT, POWER_OFF_SENT }

@Immutable
data class SensorSettingsState(
    val settings: List<SensorSetting> = emptyList(),
    val drafts: Map<String, String> = emptyMap(),
    val isLoading: Boolean = false,
    val isMutating: Boolean = false,
    val hasLoaded: Boolean = false,
    val requiresReload: Boolean = false,
    val sessionEnded: Boolean = false,
    val status: SensorSettingsStatus? = null,
    val errorMessage: String? = null,
)

class SensorSettingsViewModel(
    private val scope: CoroutineScope,
    private val sessionId: Uuid,
    private val dependencies: Dependencies,
) : AutoCloseable {
    class Dependencies(
        val sensorAdminService: () -> SensorAdminService?,
        val isSessionAuthorized: () -> Boolean,
        val errorText: (Throwable) -> String,
    )

    private val _state = MutableStateFlow(SensorSettingsState())
    val state: StateFlow<SensorSettingsState> = _state.asStateFlow()

    private var draftRevisions = mapOf<String, Int>()
    private var loadJob: Job? = null
    private var mutationJob: Job? = null

    val isAuthorized: Boolean
        get() = !_state.value.sessionEnded && dependencies.isSessionAuthorized()

    fun canSend(state: SensorSettingsState = _state.value): Boolean =
        isAuthorized && !state.isLoading && !state.isMutating

    fun canSave(key: String, state: SensorSettingsState = _state.value): Boolean = canSend(state) &&
        state.hasLoaded &&
        !state.requiresReload &&
        state.settings.any { it.key == key && it.value != state.drafts[key].orEmpty() }

    fun setDraft(key: String, value: String) {
        draftRevisions = draftRevisions + (key to (draftRevisions[key] ?: 0) + 1)
        _state.update { it.copy(drafts = it.drafts + (key to value)) }
    }

    fun loadIfNeeded() {
        if (!_state.value.hasLoaded) reload()
    }

    @Suppress("TooGenericExceptionCaught")
    fun reload() {
        val service = dependencies.sensorAdminService()
        if (!canSend() || service == null) return
        val revisions = draftRevisions
        val baselines = _state.value.settings.associate { it.key to it.value }
        _state.update { it.copy(isLoading = true, errorMessage = null) }
        loadJob = scope.launch {
            try {
                val loaded = service.fetchSensorSettings(sessionId)
                _state.update { current ->
                    val drafts = current.drafts.toMutableMap()
                    for (setting in loaded) {
                        val draft = drafts[setting.key]
                        val untouched =
                            draft == baselines[setting.key] && draftRevisions[setting.key] == revisions[setting.key]
                        if (draft == null || untouched) drafts[setting.key] = setting.value
                    }
                    current.copy(
                        settings = loaded,
                        drafts = drafts,
                        hasLoaded = true,
                        requiresReload = false,
                        isLoading = false,
                    )
                }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(isLoading = false) }
                throw cancelled
            } catch (error: Exception) {
                _state.update { it.copy(isLoading = false, errorMessage = dependencies.errorText(error)) }
            }
        }
    }

    fun save(key: String) {
        val current = _state.value
        if (!canSave(key, current)) return
        val setting = current.settings.firstOrNull { it.key == key } ?: return
        val value = current.drafts[key].orEmpty()
        try {
            setting.command(value)
        } catch (invalid: RemoteNodeError) {
            _state.update { it.copy(errorMessage = dependencies.errorText(invalid)) }
            return
        }
        mutate { service ->
            val verified = service.setSensorSetting(sessionId, setting, value)
            _state.update { state ->
                state.copy(
                    settings = state.settings.map { if (it.key == verified.key) verified else it },
                    status = SensorSettingsStatus.SAVED,
                )
            }
        }
    }

    fun reboot() = mutate { service ->
        service.rebootSensor(sessionId)
        _state.update { it.copy(sessionEnded = true, status = SensorSettingsStatus.REBOOT_SENT) }
    }

    suspend fun sendRawCommand(command: String, timeout: Duration): String {
        val service = dependencies.sensorAdminService()?.takeIf { canSend() } ?: throw RemoteNodeError.NotConnected
        _state.update { it.copy(isMutating = true) }
        try {
            val response = reloadAfterLostReply { service.sendRawCommand(sessionId, command, timeout) }
            if (response.isEmpty()) {
                classifyRemoteCliNoReply(command)?.let { noReply ->
                    val status = if (noReply == RemoteCliNoReplyKind.REBOOT) {
                        SensorSettingsStatus.REBOOT_SENT
                    } else {
                        SensorSettingsStatus.POWER_OFF_SENT
                    }
                    _state.update { it.copy(sessionEnded = true, status = status) }
                }
            }
            return response
        } finally {
            _state.update { it.copy(isMutating = false) }
        }
    }

    private suspend fun <T> reloadAfterLostReply(send: suspend () -> T): T = try {
        send()
    } catch (timeout: RemoteNodeError.Timeout) {
        _state.update { it.copy(requiresReload = true) }
        throw timeout
    } catch (lost: RemoteNodeError.SessionError) {
        _state.update { it.copy(requiresReload = true) }
        throw lost
    }

    fun dismissError() = _state.update { it.copy(errorMessage = null) }

    override fun close() {
        loadJob?.cancel()
        mutationJob?.cancel()
    }

    @Suppress("TooGenericExceptionCaught")
    private fun mutate(block: suspend (SensorAdminService) -> Unit) {
        val service = dependencies.sensorAdminService()
        if (!canSend() || service == null) return
        _state.update { it.copy(isMutating = true, errorMessage = null, status = null) }
        mutationJob = scope.launch {
            try {
                block(service)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (unknown: RemoteNodeError.SensorOutcomeUnknown) {
                _state.update { it.copy(requiresReload = true, errorMessage = dependencies.errorText(unknown)) }
            } catch (error: Exception) {
                _state.update { it.copy(errorMessage = dependencies.errorText(error)) }
            } finally {
                _state.update { it.copy(isMutating = false) }
            }
        }
    }
}
