package one.meshcore.settings.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import one.meshcore.backup.AppBackupError
import one.meshcore.core.resources.R
import one.meshcore.settings.ConfigSections
import one.meshcore.settings.CoordinateField
import one.meshcore.settings.KeyGenerationService
import one.meshcore.settings.MeshCoreNodeConfig
import one.meshcore.settings.NodeConfigDeviceDiff
import one.meshcore.settings.NodeConfigError
import one.meshcore.settings.RadioField
import one.meshcore.ui.formatTemplate
import kotlin.text.CharacterCodingException

class NodeConfigImportWorkspace(
    internal val scope: CoroutineScope,
    private val isDestinationCurrent: () -> Boolean = { true },
) {
    private val mutableConfirmedState = MutableStateFlow<NodeConfigImportState?>(null)
    internal val confirmedStateFlow: StateFlow<NodeConfigImportState?> = mutableConfirmedState.asStateFlow()

    private val mutablePendingState = MutableStateFlow<NodeConfigImportState?>(null)
    internal val pendingStateFlow: StateFlow<NodeConfigImportState?> = mutablePendingState.asStateFlow()

    internal var confirmedState: NodeConfigImportState?
        get() = mutableConfirmedState.value
        set(value) {
            mutableConfirmedState.value = value
        }

    internal var pendingState: NodeConfigImportState?
        get() = mutablePendingState.value
        private set(value) {
            mutablePendingState.value = value
        }
    private var pickJob: Job? = null
    private var recoveredReader: (suspend () -> String)? = null
    private var isRoutingRecovery = false
    private val presentations = mutableSetOf<Presentation>()

    fun recoverPickedConfig(readSelected: suspend () -> String, showReview: () -> Unit): Boolean {
        retireIfDestinationChanged()
        if (pendingState != null || confirmedState != null) return false
        val state = NodeConfigImportState().also { it.isParsing = true }
        var routed = false
        isRoutingRecovery = true
        try {
            pendingState = state
            recoveredReader = readSelected
            showReview()
            routed = isDestinationCurrent()
        } finally {
            isRoutingRecovery = false
            if (!routed && pendingState === state) discardPending()
        }
        return routed && pendingState === state
    }

    internal fun takeRecoveredReader(state: NodeConfigImportState): (suspend () -> String)? {
        if (!isPickCurrent(state)) return null
        return recoveredReader.also { recoveredReader = null }
    }

    internal fun claimPick(state: NodeConfigImportState): Boolean {
        retireIfDestinationChanged()
        if (!isDestinationCurrent() || confirmedState?.isApplying == true || pendingState?.isParsing == true) {
            return false
        }
        recoveredReader = null
        pendingState = state
        return true
    }

    internal fun installPickJob(state: NodeConfigImportState, job: Job) {
        if (pendingState === state) pickJob = job else job.cancel()
    }

    internal fun isPickCurrent(state: NodeConfigImportState): Boolean {
        retireIfDestinationChanged()
        return pendingState === state
    }

    fun retireIfDestinationChanged() {
        if (!isRoutingRecovery && !isDestinationCurrent()) {
            discardPending()
            if (confirmedState?.isApplying == false) confirmedState = null
        }
    }

    internal fun discardPending() {
        recoveredReader = null
        pendingState = null
        val retired = pickJob
        pickJob = null
        retired?.cancel()
    }

    internal fun claim(state: NodeConfigImportState): Boolean {
        if (confirmedState?.isApplying == true || state.isApplying || state.importComplete) return false
        discardPending()
        confirmedState = state
        state.isApplying = true
        return true
    }

    internal fun clearConfirmed(state: NodeConfigImportState) {
        if (confirmedState === state) confirmedState = null
    }

    internal fun acquirePresentation(state: NodeConfigImportState): Presentation =
        Presentation(state).also { presentations.add(it) }

    internal fun release(presentation: Presentation) {
        if (!presentations.remove(presentation)) return
        val state = presentation.state
        if (presentations.any { it.state === state }) return
        if (state.importComplete && isDestinationCurrent()) return
        if (pendingState === state && (state.importedConfig != null || !state.isParsing)) discardPending()
        if (confirmedState === state && !state.isApplying) confirmedState = null
    }

    internal class Presentation(val state: NodeConfigImportState)
}

internal data class NodeConfigExportWrite(
    val inFlight: Boolean,
    val hasSelection: Boolean,
    val onExport: suspend () -> Unit,
    val onExporting: (Boolean) -> Unit,
    val onError: (String?) -> Unit,
    val bridgeErrorText: (Throwable) -> String?,
    val exportFailedMessage: String,
)

@Suppress("TooGenericExceptionCaught")
internal fun launchNodeConfigExport(scope: CoroutineScope, request: NodeConfigExportWrite) {
    if (request.inFlight || !request.hasSelection) return
    request.onExporting(true)
    request.onError(null)
    scope.launch {
        try {
            request.onExport()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            request.onError(
                nodeConfigUserFacingMessage(
                    error,
                    request.bridgeErrorText,
                    request.exportFailedMessage,
                ),
            )
        } finally {
            request.onExporting(false)
        }
    }
}

internal class NodeConfigImportState {
    var importedConfig by mutableStateOf<MeshCoreNodeConfig?>(null)
    var sections by mutableStateOf(ConfigSections())
    var deviceDiff by mutableStateOf<NodeConfigDeviceDiff?>(null)
    var errorMessage by mutableStateOf<String?>(null)
    var isParsing by mutableStateOf(false)
    var isApplying by mutableStateOf(false)
    var isPreparingConfirmation by mutableStateOf(false)
    var showConfirmation by mutableStateOf(false)
    var channelsWouldOverwrite by mutableStateOf(false)
    var applyProgress by mutableStateOf(0f)
    var applyStepDescription by mutableStateOf("")
    var importComplete by mutableStateOf(false)
    var didSignalCompletionHaptics by mutableStateOf(false)
    var importJob: Job? = null
    var confirmationIsCurrent: () -> Boolean = { false }

    val currentDeviceDiff: NodeConfigDeviceDiff? get() = deviceDiff?.takeIf { it.isCurrent() }

    val hasFileContent: Boolean get() = importedConfig != null || isParsing || errorMessage != null || importComplete

    fun showsFilePicker(serviceAvailable: Boolean): Boolean = serviceAvailable || isParsing

    fun claimApply(workspace: NodeConfigImportWorkspace?): Boolean =
        if (isApplying || importComplete) false else workspace?.claim(this) ?: true

    fun resetToFileSelection(workspace: NodeConfigImportWorkspace? = null) {
        workspace?.clearConfirmed(this)
        importedConfig = null
        errorMessage = null
        isParsing = false
        sections = ConfigSections()
        deviceDiff = null
        applyProgress = 0f
        applyStepDescription = ""
        importComplete = false
        didSignalCompletionHaptics = false
        isApplying = false
        isPreparingConfirmation = false
        showConfirmation = false
        channelsWouldOverwrite = false
        confirmationIsCurrent = { false }
        importJob = null
    }
}

@StringRes fun NodeConfigError.messageResource(): Int = when (this) {
    is NodeConfigError.InvalidPrivateKey -> R.string.settings_config_import_error_invalid_private_key
    is NodeConfigError.InvalidRadioSettings -> R.string.settings_config_import_error_radio_out_of_range
    is NodeConfigError.InvalidChannelSecret -> R.string.settings_config_import_error_invalid_channel_secret
    is NodeConfigError.NoAvailableChannelSlot -> R.string.settings_config_import_error_no_available_channel_slot
    is NodeConfigError.InvalidContactPublicKey ->
        R.string.settings_config_import_error_invalid_contact_public_key
    is NodeConfigError.ContactCapacityExceeded ->
        R.string.settings_config_import_error_contact_capacity_exceeded
    is NodeConfigError.InvalidOutPath -> R.string.settings_config_import_error_invalid_out_path
    is NodeConfigError.InvalidPathHashMode -> R.string.settings_config_import_error_invalid_path_hash_mode
    is NodeConfigError.InvalidCoordinate -> when (field) {
        is CoordinateField.PositionLatitude, is CoordinateField.PositionLongitude ->
            R.string.settings_config_import_error_position_invalid
        is CoordinateField.ContactLatitude, is CoordinateField.ContactLongitude ->
            R.string.settings_config_import_error_contact_coordinate_invalid
    }
}

@StringRes fun RadioField.labelResource(): Int = when (this) {
    RadioField.FREQUENCY -> R.string.settings_config_import_field_frequency
    RadioField.BANDWIDTH -> R.string.settings_config_import_field_bandwidth
    RadioField.SPREADING_FACTOR -> R.string.settings_config_import_field_spreading_factor
    RadioField.CODING_RATE -> R.string.settings_config_import_field_coding_rate
    RadioField.TX_POWER -> R.string.settings_config_import_field_tx_power
}

@StringRes fun CoordinateField.axisResource(): Int = when (this) {
    is CoordinateField.PositionLatitude, is CoordinateField.ContactLatitude ->
        R.string.settings_config_import_field_latitude
    is CoordinateField.PositionLongitude, is CoordinateField.ContactLongitude ->
        R.string.settings_config_import_field_longitude
}

private val NODE_CONFIG_ERROR_RESOURCES: Set<Int> = setOf(
    R.string.android_settings_config_import_error_invalid_file,
    R.string.settings_config_import_error_invalid_private_key,
    R.string.settings_config_import_error_radio_out_of_range,
    R.string.settings_config_import_error_invalid_channel_secret,
    R.string.settings_config_import_error_no_available_channel_slot,
    R.string.settings_config_import_error_invalid_contact_public_key,
    R.string.settings_config_import_error_contact_capacity_exceeded,
    R.string.settings_config_import_error_invalid_out_path,
    R.string.settings_config_import_error_invalid_path_hash_mode,
    R.string.settings_config_import_error_position_invalid,
    R.string.settings_config_import_error_contact_coordinate_invalid,
    R.string.settings_config_import_field_frequency,
    R.string.settings_config_import_field_bandwidth,
    R.string.settings_config_import_field_spreading_factor,
    R.string.settings_config_import_field_coding_rate,
    R.string.settings_config_import_field_tx_power,
    R.string.settings_config_import_field_latitude,
    R.string.settings_config_import_field_longitude,
)

fun nodeConfigUserFacingMessage(error: Throwable, mapped: (Throwable) -> String?, fallback: String): String =
    mapped(error) ?: fallback

@StringRes fun nodeConfigFailureResource(error: Throwable): Int? = when (error) {
    is NodeConfigError -> error.messageResource()
    is SerializationException, is CharacterCodingException, is AppBackupError.FileTooLarge ->
        R.string.android_settings_config_import_error_invalid_file
    else -> null
}

@Composable
fun rememberNodeConfigErrorText(): (Throwable) -> String? {
    val templates = NODE_CONFIG_ERROR_RESOURCES.associateWith { stringResource(it) }
    return remember(templates) {
        { error ->
            nodeConfigFailureResource(error)?.let { resource ->
                templates[resource]?.let { template ->
                    formatTemplate(template, (error as? NodeConfigError)?.formatArgs(templates).orEmpty())
                }
            }
        }
    }
}

internal fun NodeConfigError.formatArgs(templates: Map<Int, String>): List<Any> = when (this) {
    is NodeConfigError.InvalidPrivateKey -> listOf(hexLength, PRIVATE_KEY_HEX_LENGTH)
    is NodeConfigError.InvalidRadioSettings -> listOfNotNull(templates[field.labelResource()])
    is NodeConfigError.InvalidChannelSecret -> listOf(index, hexLength)
    is NodeConfigError.NoAvailableChannelSlot -> listOf(name)
    is NodeConfigError.InvalidContactPublicKey -> listOf(name)
    is NodeConfigError.ContactCapacityExceeded -> listOf(needed, available)
    is NodeConfigError.InvalidOutPath -> listOf(name)
    is NodeConfigError.InvalidPathHashMode -> listOf(name, mode)
    is NodeConfigError.InvalidCoordinate -> coordinateArgs(field, templates)
}

private fun coordinateArgs(field: CoordinateField, templates: Map<Int, String>): List<Any> {
    val axis = templates[field.axisResource()].orEmpty()
    return when (field) {
        is CoordinateField.PositionLatitude, is CoordinateField.PositionLongitude -> listOf(axis)
        is CoordinateField.ContactLatitude -> listOf(field.name, axis)
        is CoordinateField.ContactLongitude -> listOf(field.name, axis)
    }
}

private const val PRIVATE_KEY_HEX_LENGTH = KeyGenerationService.EXPANDED_PRIVATE_KEY_SIZE * 2
