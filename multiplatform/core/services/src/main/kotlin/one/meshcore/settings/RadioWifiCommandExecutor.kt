package one.meshcore.settings

import one.meshcore.model.Uuid

sealed interface RadioWifiStatus {
    data object Unavailable : RadioWifiStatus
    data class Supported(
        val enabled: Boolean,
        val networkName: String?,
        val associated: Boolean,
        val ipAddress: String?,
    ) : RadioWifiStatus
}

class RadioWifiCredentials(val ssid: String, passwordUtf8: ByteArray) {
    internal val passwordBytes: ByteArray = passwordUtf8.copyOf()

    fun passwordString(): String = passwordBytes.decodeToString()

    fun zeroize() = passwordBytes.fill(0)

    override fun toString(): String = "RadioWifiCredentials(ssid=$ssid, password=[REDACTED])"
}

data class RadioWifiEngineChange(val radioId: Uuid, val rebootPending: Boolean)

interface RadioWifiCommandExecutor {
    val rebootPending: Boolean
    suspend fun readStatus(): RadioWifiStatus
    suspend fun readCredentials(): RadioWifiCredentials
    suspend fun saveCredentials(ssid: String?, password: String?)
    suspend fun setEnabled(enabled: Boolean)
    suspend fun clear()
    suspend fun reboot()
}
