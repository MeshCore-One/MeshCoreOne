package one.meshcore.settings

import one.meshcore.meshcore.MeshBridgeException

sealed class SettingsServiceError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class SessionError(val sessionError: MeshBridgeException) : SettingsServiceError("Session error", sessionError)
    class InvalidResponse(cause: Throwable? = null) : SettingsServiceError("Invalid settings response", cause)
    class RadioCliRejected(val reply: String) : SettingsServiceError("Radio CLI rejected command")

    class PowerOffUnsupported : SettingsServiceError("This radio can't turn itself off")
    class DeviceLocked : SettingsServiceError("Device is locked")
}
