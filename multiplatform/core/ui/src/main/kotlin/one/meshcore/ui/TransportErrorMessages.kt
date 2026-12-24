package one.meshcore.ui

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.channel.RegionDiscoverUiResult
import one.meshcore.core.resources.R
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.UNKNOWN_FIRMWARE_CODE
import one.meshcore.navigation.AppTab
import one.meshcore.runExceptionFallback
import one.meshcore.transport.TcpTransportException
import one.meshcore.ui.icons.AppIcons

@Immutable
object MeshBridgeErrorMessage {
    @StringRes fun resource(error: MeshBridgeException): Int? = when (error.code) {
        BridgeErrorCode.TIMEOUT -> R.string.localizable_error_mesh_core_timeout
        BridgeErrorCode.DEVICE_ERROR -> deviceResource(error.firmwareErrorCode ?: UNKNOWN_FIRMWARE_CODE)
        BridgeErrorCode.PARSE_ERROR -> R.string.localizable_error_mesh_core_parse_error
        BridgeErrorCode.NOT_CONNECTED -> R.string.localizable_error_mesh_core_not_connected
        BridgeErrorCode.COMMAND_FAILED -> R.string.localizable_error_mesh_core_command_failed
        BridgeErrorCode.CONTACT_NOT_FOUND -> R.string.localizable_error_mesh_core_contact_not_found
        BridgeErrorCode.SIGNING_FAILED -> R.string.localizable_error_mesh_core_signing_failed
        BridgeErrorCode.INVALID_INPUT -> R.string.localizable_error_mesh_core_invalid_input
        BridgeErrorCode.BLUETOOTH_UNAVAILABLE -> R.string.localizable_error_mesh_core_bluetooth_unavailable
        BridgeErrorCode.BLUETOOTH_UNAUTHORIZED -> R.string.localizable_error_mesh_core_bluetooth_unauthorized
        BridgeErrorCode.BLUETOOTH_POWERED_OFF -> R.string.localizable_error_mesh_core_bluetooth_powered_off
        else -> transportResource(error)
    }

    @StringRes private fun transportResource(error: MeshBridgeException): Int? = when (error.code) {
        BridgeErrorCode.CONNECTION_LOST -> connectionLostResource(error.detail)
        BridgeErrorCode.SESSION_NOT_STARTED -> R.string.localizable_error_mesh_core_session_not_started
        BridgeErrorCode.FEATURE_DISABLED -> R.string.localizable_error_mesh_core_feature_disabled
        BridgeErrorCode.UNKNOWN -> R.string.localizable_error_mesh_core_unknown
        BridgeErrorCode.PREEMPTED -> R.string.localizable_error_mesh_core_preempted
        BridgeErrorCode.TRANSPORT_CONNECTION_FAILED -> R.string.localizable_error_ble_connection_failed
        BridgeErrorCode.TRANSPORT_SEND_FAILED -> R.string.localizable_error_ble_write_error
        BridgeErrorCode.TRANSPORT_DEVICE_NOT_FOUND -> R.string.localizable_error_ble_device_not_found
        BridgeErrorCode.TRANSPORT_SERVICE_NOT_FOUND,
        BridgeErrorCode.TRANSPORT_CHARACTERISTIC_NOT_FOUND,
        -> R.string.localizable_error_ble_characteristic_not_found
        BridgeErrorCode.INVALID_RESPONSE -> R.string.localizable_error_ble_invalid_response
        BridgeErrorCode.DATA_TOO_LARGE ->
            if (error.dataTooLargeActual != null && error.dataTooLargeMax != null) {
                R.string.localizable_error_mesh_core_data_too_large
            } else {
                null
            }
        BridgeErrorCode.IDENTITY_IMPORT_REJECTED,
        BridgeErrorCode.IDENTITY_IMPORT_UNCERTAIN_HISTORY,
        BridgeErrorCode.IDENTITY_IMPORT_ACKNOWLEDGED_FAILURE,
        -> identityImportResource(error)
        BridgeErrorCode.INVALID_DESTINATION,
        BridgeErrorCode.CANCELLED,
        BridgeErrorCode.DEVICE_LOCKED,
        BridgeErrorCode.TIMEOUT,
        BridgeErrorCode.DEVICE_ERROR,
        BridgeErrorCode.PARSE_ERROR,
        BridgeErrorCode.NOT_CONNECTED,
        BridgeErrorCode.COMMAND_FAILED,
        BridgeErrorCode.CONTACT_NOT_FOUND,
        BridgeErrorCode.SIGNING_FAILED,
        BridgeErrorCode.INVALID_INPUT,
        BridgeErrorCode.BLUETOOTH_UNAVAILABLE,
        BridgeErrorCode.BLUETOOTH_UNAUTHORIZED,
        BridgeErrorCode.BLUETOOTH_POWERED_OFF,
        -> null
    }

    @StringRes private fun identityImportResource(error: MeshBridgeException): Int = when (error.code) {
        BridgeErrorCode.IDENTITY_IMPORT_REJECTED ->
            error.firmwareErrorCode?.let(::deviceResource)
                ?: R.string.localizable_error_mesh_core_feature_disabled
        BridgeErrorCode.IDENTITY_IMPORT_UNCERTAIN_HISTORY -> R.string.localizable_error_mesh_core_not_connected
        else -> R.string.localizable_error_mesh_core_connection_lost_no_detail
    }

    fun formatArgs(error: MeshBridgeException): List<Any> = when (resource(error)) {
        R.string.localizable_error_device_unknown -> listOf(error.firmwareErrorCode ?: UNKNOWN_FIRMWARE_CODE)
        R.string.localizable_error_mesh_core_parse_error,
        R.string.localizable_error_mesh_core_command_failed,
        R.string.localizable_error_mesh_core_signing_failed,
        R.string.localizable_error_mesh_core_invalid_input,
        R.string.localizable_error_mesh_core_unknown,
        R.string.localizable_error_mesh_core_connection_lost,
        R.string.localizable_error_ble_connection_failed,
        R.string.localizable_error_ble_write_error,
        -> listOf(error.detail)
        R.string.localizable_error_mesh_core_data_too_large -> {
            val actual = error.dataTooLargeActual
            val max = error.dataTooLargeMax
            if (actual != null && max != null) listOf(actual, max) else emptyList()
        }
        else -> emptyList()
    }

    val allResources: Set<Int> = (
        BridgeErrorCode.entries.mapNotNull { resource(probeException(it, DETAIL_PROBE)) } +
            BridgeErrorCode.entries.mapNotNull { resource(probeException(it, "")) } +
            (0..DEVICE_ERROR_ILLEGAL_ARGUMENT).map(::deviceResource)
        ).toSet()

    @StringRes fun deviceResource(code: Int): Int = when (code) {
        DEVICE_ERROR_UNSUPPORTED_COMMAND -> R.string.localizable_error_device_unsupported_command
        DEVICE_ERROR_NOT_FOUND -> R.string.localizable_error_device_not_found
        DEVICE_ERROR_TABLE_FULL -> R.string.localizable_error_device_storage_full
        DEVICE_ERROR_BAD_STATE -> R.string.localizable_error_device_invalid_state
        DEVICE_ERROR_FILE_IO -> R.string.localizable_error_device_file_system
        DEVICE_ERROR_ILLEGAL_ARGUMENT -> R.string.localizable_error_device_invalid_parameter
        else -> R.string.localizable_error_device_unknown
    }

    @StringRes private fun connectionLostResource(detail: String): Int = if (detail.isBlank()) {
        R.string.localizable_error_mesh_core_connection_lost_no_detail
    } else {
        R.string.localizable_error_mesh_core_connection_lost
    }

    private const val DETAIL_PROBE = "detail"

    private const val DATA_TOO_LARGE_PROBE = "data too large: 1 > 2"

    private fun probeException(code: BridgeErrorCode, defaultDetail: String): MeshBridgeException = when (code) {
        BridgeErrorCode.DATA_TOO_LARGE -> MeshBridgeException(
            code = code,
            detail = DATA_TOO_LARGE_PROBE,
            dataTooLargeActual = 1,
            dataTooLargeMax = 2,
        )
        else -> MeshBridgeException(code, defaultDetail)
    }
    private const val DEVICE_ERROR_UNSUPPORTED_COMMAND = 1
    private const val DEVICE_ERROR_NOT_FOUND = 2
    private const val DEVICE_ERROR_TABLE_FULL = 3
    private const val DEVICE_ERROR_BAD_STATE = 4
    private const val DEVICE_ERROR_FILE_IO = 5
    private const val DEVICE_ERROR_ILLEGAL_ARGUMENT = 6
}

@Composable
fun rememberMeshBridgeErrorText(): (Throwable) -> String? = rememberMappedErrorText(
    MeshBridgeErrorMessage.allResources,
    { it as? MeshBridgeException },
    MeshBridgeErrorMessage::resource,
    MeshBridgeErrorMessage::formatArgs,
)

fun resolveMeshBridgeErrorText(context: Context, error: Throwable): String? = resolveMappedErrorText(
    context = context,
    error = error,
    select = { it as? MeshBridgeException },
    resource = MeshBridgeErrorMessage::resource,
    args = MeshBridgeErrorMessage::formatArgs,
)

internal enum class TcpTransportErrorText(val resource: Int) {
    CONNECTION_FAILED(R.string.localizable_error_wifi_connection_failed),
    CONNECTION_TIMEOUT(R.string.localizable_error_wifi_connection_timeout),
    INVALID_HOST(R.string.localizable_error_wifi_invalid_host),
    INVALID_PORT(R.string.localizable_error_wifi_invalid_port),
    ;

    companion object {
        val allResources: Set<Int> = entries.map { it.resource }.toSet()
    }
}

internal fun TcpTransportException.errorText(): TcpTransportErrorText = when (this) {
    is TcpTransportException.ConnectionFailed -> TcpTransportErrorText.CONNECTION_FAILED
    is TcpTransportException.ConnectionTimeout -> TcpTransportErrorText.CONNECTION_TIMEOUT
    is TcpTransportException.InvalidHost -> TcpTransportErrorText.INVALID_HOST
    is TcpTransportException.InvalidPort -> TcpTransportErrorText.INVALID_PORT
}

@StringRes fun TcpTransportException.messageResource(): Int = errorText().resource

@Composable
fun rememberTcpTransportErrorText(): (Throwable) -> String? = rememberMappedErrorText(
    TcpTransportErrorText.allResources,
    { it as? TcpTransportException },
    TcpTransportException::messageResource,
    TcpTransportException::formatArgs,
)

internal fun TcpTransportException.formatArgs(): List<Any> = when (this) {
    is TcpTransportException.ConnectionFailed -> listOf(reason)
    else -> emptyList()
}

suspend fun telemetryHistorySnapshots(
    fetch: suspend () -> List<NodeStatusSnapshotDto>?,
    demoEnabled: () -> Boolean,
    demoSnapshots: () -> List<NodeStatusSnapshotDto>,
): List<NodeStatusSnapshotDto> {
    val live = runExceptionFallback({ emptyList() }) { fetch().orEmpty() }
    return when {
        live.isNotEmpty() -> live
        demoEnabled() -> demoSnapshots()
        else -> emptyList()
    }
}

@Composable
fun emptyDetailTitle(tab: AppTab): String = when (tab) {
    AppTab.CHATS -> stringResource(R.string.chats_empty_state_select_conversation)
    AppTab.NODES -> stringResource(R.string.contacts_list_select_node)
    AppTab.TOOLS -> stringResource(R.string.tools_select_tool)
    AppTab.SETTINGS -> stringResource(R.string.settings_select_setting)
    AppTab.MAP -> tabLabel(AppTab.MAP)
}

@Composable
fun emptyDetailSubtitle(tab: AppTab): String? = when (tab) {
    AppTab.CHATS, AppTab.NODES, AppTab.TOOLS, AppTab.SETTINGS -> tabLabel(tab)
    AppTab.MAP -> null
}

@DrawableRes
fun emptyDetailIcon(tab: AppTab): Int? = when (tab) {
    AppTab.CHATS -> AppIcons.Chat
    AppTab.NODES -> AppIcons.Smartphone
    AppTab.TOOLS -> AppIcons.ToolsSelected
    AppTab.SETTINGS -> AppIcons.SettingsSelected
    AppTab.MAP -> null
}

val WIFI_HOST_KEYBOARD = KeyboardOptions(
    capitalization = KeyboardCapitalization.None,
    autoCorrectEnabled = false,
    keyboardType = KeyboardType.Uri,
    imeAction = ImeAction.Next,
)

val WIFI_PORT_KEYBOARD = KeyboardOptions(
    keyboardType = KeyboardType.Number,
    imeAction = ImeAction.Done,
)

fun wifiHostKeyboardActions(portFocus: FocusRequester): KeyboardActions =
    KeyboardActions(onNext = { portFocus.requestFocus() })

fun wifiPortKeyboardActions(onSubmit: () -> Unit): KeyboardActions = KeyboardActions(onDone = { onSubmit() })

fun Context.regionDiscoverStatusMessage(result: RegionDiscoverUiResult): String? = when (result) {
    RegionDiscoverUiResult.SendFailed,
    RegionDiscoverUiResult.NoRepeaters,
    -> getString(R.string.chats_channel_info_region_no_repeaters_responded)
    RegionDiscoverUiResult.ErrorLoading ->
        getString(R.string.chats_channel_info_region_err_loading_repeaters)
    is RegionDiscoverUiResult.Completed -> when {
        result.newRegions.isEmpty() && result.allTableFull ->
            getString(R.string.chats_channel_info_region_err_radio_contacts_full)
        result.newRegions.isEmpty() ->
            getString(R.string.chats_channel_info_region_no_new_regions)
        else -> null
    }
}
