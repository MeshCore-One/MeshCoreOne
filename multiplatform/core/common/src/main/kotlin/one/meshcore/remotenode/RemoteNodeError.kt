package one.meshcore.remotenode

import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.UNKNOWN_FIRMWARE_CODE

sealed class MeshError(message: String) : Exception(message) {
    object Timeout : MeshError("timeout")

    data class DeviceError(val code: Int) : MeshError("device error $code")

    object NotConnected : MeshError("not connected")

    data class ConnectionLost(val detail: String) : MeshError("connection lost: $detail")

    data class Preempted(val afterHandOff: Boolean) : MeshError("preempted")
}

fun MeshBridgeException.toMeshError(): MeshError = when (code) {
    BridgeErrorCode.DEVICE_ERROR -> MeshError.DeviceError(firmwareErrorCode ?: UNKNOWN_FIRMWARE_CODE)
    BridgeErrorCode.TIMEOUT -> MeshError.Timeout
    BridgeErrorCode.PREEMPTED -> MeshError.Preempted(afterHandOff)
    BridgeErrorCode.NOT_CONNECTED,
    BridgeErrorCode.SESSION_NOT_STARTED,
    -> MeshError.NotConnected
    else -> MeshError.ConnectionLost(detail)
}

sealed class RemoteNodeError(message: String) : Exception(message) {
    object NotConnected : RemoteNodeError("Not connected to mesh device")
    object DeviceLocked : RemoteNodeError("Device is locked")
    object RemoveFromWatchlistBeforeUnfavorite :
        RemoteNodeError("Remove from your Watchlist before turning off Favorite.")
    data class LoginFailed(val reason: String) : RemoteNodeError("Login failed: $reason")
    data class SendFailed(val reason: String) : RemoteNodeError("Failed to send: $reason")
    data class RadioCliRejected(val reply: String) : RemoteNodeError("Radio CLI rejected command")
    object InvalidResponse : RemoteNodeError("Invalid response from remote node")
    object PermissionDenied : RemoteNodeError("Permission denied")
    object Timeout : RemoteNodeError("Request timed out")
    object SessionNotFound : RemoteNodeError("Remote node session not found")
    object PasswordNotFound : RemoteNodeError("Password not found in keychain")
    object InvalidPasswordLength : RemoteNodeError("Password exceeds the remote password byte limit")
    object InvalidSensorSetting :
        RemoteNodeError("The setting must contain a key and value without whitespace and fit in one command")
    object SensorSettingRejected : RemoteNodeError("The sensor rejected this setting")
    object SensorOutcomeUnknown : RemoteNodeError("The change could not be verified. Reload before saving again")

    object FloodRouted : RemoteNodeError("Keep-alive requires direct routing path")
    object PathDiscoveryFailed : RemoteNodeError("Failed to establish direct path")
    object ContactNotFound : RemoteNodeError("Contact not found in database")

    object RadioContactsFull : RemoteNodeError("Radio contact list is full")

    object Cancelled : RemoteNodeError("Login cancelled")
    data class SessionError(val error: MeshError) : RemoteNodeError(error.message ?: "session error")

    val isRetryable: Boolean
        get() = when (this) {
            Timeout, NotConnected, FloodRouted -> true
            else -> false
        }
}

fun remoteNodeFailure(error: MeshError): Nothing = when (error) {
    is MeshError.Timeout -> throw RemoteNodeError.Timeout
    else -> throw RemoteNodeError.SessionError(error)
}

fun mapSendError(error: Throwable): Throwable = when (error) {
    is RemoteNodeError -> error
    is MeshError -> RemoteNodeError.SessionError(error)
    else -> RemoteNodeError.SessionError(MeshError.ConnectionLost(error.message ?: error.toString()))
}
