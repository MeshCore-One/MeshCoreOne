package one.meshcore.connection

import one.meshcore.backup.ConnectionMethod
import one.meshcore.model.Uuid
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore

interface ConnectionSavedDeviceActions {
    suspend fun listSavedDevices(): List<SavedRadioDevice> = emptyList()

    suspend fun lastConnectedDeviceId(): Uuid? = null

    suspend fun connectSavedDevice(device: SavedRadioDevice) {
        error("Saved-device connect is not available")
    }

    suspend fun deleteSavedDevice(deviceId: Uuid) = Unit

    suspend fun removePairingForRetry(deviceId: String) = Unit

    fun dismissAlert()

    fun requestConnectPicker() = Unit

    // Android CompanionDeviceManager.removeBond requires API 36+; older hosts return false.
    fun canDropOsBond(): Boolean = false
}

interface ConnectionSessionActions {
    suspend fun connect(deviceId: String)

    suspend fun connectViaWiFi(host: String, port: Int)

    suspend fun connectSimulator()

    suspend fun reconnectLastDevice(): Boolean = false

    suspend fun lastDeviceName(): String? = null

    fun setPairingInProgress(inProgress: Boolean) = Unit

    suspend fun noteWantsConnection() = Unit

    suspend fun disconnect()

    suspend fun disconnectForPairing() = disconnect()

    suspend fun sendAdvert(flood: Boolean): one.meshcore.navigation.SendAdvertShortcutOutcome

    fun launchConnection(work: suspend () -> Unit) = Unit
}

enum class LinkPeripheralState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
}

sealed interface RadioConnectionState {
    val handle: String? get() = null
    val isReady: Boolean get() = this is Ready
    val isConnected: Boolean get() = this is Syncing || this is Ready
    val isLinkUp: Boolean get() = isConnected
    val isRadioLinked: Boolean get() = this !is Disconnected && this !is BondLost
    val isOperational: Boolean get() = isConnected
    val canDrainSendQueue: Boolean get() = isReady
    val canCollectThreadEvents: Boolean get() = isConnected

    data class Disconnected(val waitingToReconnect: Boolean = false) : RadioConnectionState {
        companion object {
            val Idle = Disconnected(waitingToReconnect = false)
            val Waiting = Disconnected(waitingToReconnect = true)
        }
    }

    data class Connecting(override val handle: String, val isReconnecting: Boolean = false, val attempt: Int = 0) :
        RadioConnectionState

    data class Syncing(override val handle: String) : RadioConnectionState

    data class Ready(override val handle: String) : RadioConnectionState

    data class BondLost(override val handle: String) : RadioConnectionState
}

sealed interface RadioEndpoint {
    val handle: String
    val transportType: TransportType

    fun deriveDeviceId(): Uuid

    @ConsistentCopyVisibility
    data class Ble private constructor(val macAddress: String) : RadioEndpoint {
        override val handle: String get() = macAddress
        override val transportType: TransportType get() = TransportType.BLUETOOTH
        override fun deriveDeviceId(): Uuid = deriveEndpointDeviceId("ble:$macAddress")

        companion object {
            operator fun invoke(rawAddress: String): Ble = Ble(normalizeBleHandle(rawAddress))
        }
    }

    @ConsistentCopyVisibility
    data class Wifi private constructor(val host: String, val port: Int) : RadioEndpoint {
        override val handle: String get() = "$host:$port"
        override val transportType: TransportType get() = TransportType.WIFI
        override fun deriveDeviceId(): Uuid = deriveEndpointDeviceId("wifi:$handle")

        companion object {
            operator fun invoke(rawHost: String, port: Int): Wifi = Wifi(rawHost.trim(), port)
        }
    }
}

fun deriveBleDeviceId(rawMacAddress: String): Uuid = RadioEndpoint.Ble(rawMacAddress).deriveDeviceId()

internal fun deriveEndpointDeviceId(seed: String): Uuid =
    Uuid.normalized(java.util.UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8)).toString())

suspend fun PreferencesStore.lastConnectedDeviceId(): Uuid? =
    getString(PersistenceKeys.LAST_CONNECTED_DEVICE_ID)?.let(Uuid::normalized)

suspend fun PreferencesStore.lastConnectedRadioId(): Uuid? =
    getString(PersistenceKeys.LAST_CONNECTED_RADIO_ID)?.let(Uuid::normalized)

suspend fun PreferencesStore.lastConnectedDeviceName(): String? = getString(PersistenceKeys.LAST_CONNECTED_DEVICE_NAME)

suspend fun PreferencesStore.lastConnectedDeviceHandle(): String? =
    getString(PersistenceKeys.LAST_CONNECTED_DEVICE_HANDLE)

suspend fun PreferencesStore.persistLastConnection(deviceId: Uuid, radioId: Uuid, deviceName: String, handle: String) {
    putString(PersistenceKeys.LAST_CONNECTED_DEVICE_ID, deviceId.value)
    putString(PersistenceKeys.LAST_CONNECTED_RADIO_ID, radioId.value)
    putString(PersistenceKeys.LAST_CONNECTED_DEVICE_NAME, deviceName)
    putString(PersistenceKeys.LAST_CONNECTED_DEVICE_HANDLE, handle)
}

suspend fun PreferencesStore.persistOfflineScopeIfAbsent(radioId: Uuid, deviceName: String) {
    if (lastConnectedRadioId() != null) return
    putString(PersistenceKeys.LAST_CONNECTED_RADIO_ID, radioId.value)
    if (deviceName.isNotBlank()) {
        putString(PersistenceKeys.LAST_CONNECTED_DEVICE_NAME, deviceName)
    }
}

suspend fun PreferencesStore.adoptOfflineScope(radioId: Uuid, deviceName: String) {
    if (lastConnectedRadioId() == radioId) return
    remove(PersistenceKeys.LAST_CONNECTED_DEVICE_ID)
    remove(PersistenceKeys.LAST_CONNECTED_DEVICE_HANDLE)
    putString(PersistenceKeys.LAST_CONNECTED_RADIO_ID, radioId.value)
    if (deviceName.isNotBlank()) {
        putString(PersistenceKeys.LAST_CONNECTED_DEVICE_NAME, deviceName)
    } else {
        remove(PersistenceKeys.LAST_CONNECTED_DEVICE_NAME)
    }
}

suspend fun PreferencesStore.clearLastConnection() {
    remove(PersistenceKeys.LAST_CONNECTED_DEVICE_ID)
    remove(PersistenceKeys.LAST_CONNECTED_RADIO_ID)
    remove(PersistenceKeys.LAST_CONNECTED_DEVICE_NAME)
    remove(PersistenceKeys.LAST_CONNECTED_DEVICE_HANDLE)
}

suspend fun PreferencesStore.lastDisconnectDiagnostic(): String? = getString(PersistenceKeys.LAST_DISCONNECT_DIAGNOSTIC)

suspend fun PreferencesStore.persistDisconnectDiagnostic(summary: String, timestamp: String) {
    putString(PersistenceKeys.LAST_DISCONNECT_DIAGNOSTIC, "$timestamp $summary")
}

// Explicit discriminant; inferring from alert text risks destructive bond removal on
// transient failures.
enum class PairingFailureKind {
    AUTHENTICATION,

    PIN_REJECTED,

    TRANSIENT,
    ;

    val requiresBondRemoval: Boolean
        get() = this == AUTHENTICATION || this == PIN_REJECTED
}

data class SavedRadioDevice(
    val id: Uuid,
    val name: String,
    val wifi: ConnectionMethod.WiFi?,
    val bleHandle: String?,
    val lastConnected: Double,
) {
    val connectsViaWiFi: Boolean get() = wifi != null

    val isConnectable: Boolean get() = wifi != null || !bleHandle.isNullOrBlank()
}

// Case-insensitive lookup because Kable advertisement IDs and stored handles can differ in case.
fun bleScanRssiForHandle(handle: String?, signalByHandle: Map<String, Int>): Int? {
    val key = handle?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    signalByHandle[key]?.let { return it }
    return signalByHandle.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
}

const val DEFAULT_WIFI_TCP_PORT = 5000

fun wifiPortDraftText(savedPort: Int?): String = savedPort?.toString() ?: DEFAULT_WIFI_TCP_PORT.toString()

fun wifiShortDescription(wifi: ConnectionMethod.WiFi): String =
    if (wifi.port == DEFAULT_WIFI_TCP_PORT) wifi.host else "${wifi.host}:${wifi.port}"

sealed interface StatusPillState {
    data object Hidden : StatusPillState
    data object Connecting : StatusPillState

    data object Reconnecting : StatusPillState

    data object WaitingToReconnect : StatusPillState
    data object Syncing : StatusPillState

    data object Ready : StatusPillState
    data object Disconnected : StatusPillState
    data object Failed : StatusPillState
}

data class StatusPillInputs(
    val syncFailedPillVisible: Boolean,
    val syncActivityCount: Int,
    val connectionState: RadioConnectionState,
    val showReadyToast: Boolean,
    val disconnectedPillVisible: Boolean,
)

fun statusPillState(inputs: StatusPillInputs): StatusPillState = when {
    inputs.syncFailedPillVisible -> StatusPillState.Failed
    inputs.connectionState is RadioConnectionState.Connecting && inputs.connectionState.isReconnecting ->
        StatusPillState.Reconnecting
    inputs.connectionState is RadioConnectionState.Disconnected && inputs.connectionState.waitingToReconnect ->
        StatusPillState.WaitingToReconnect
    inputs.showReadyToast && inputs.connectionState.isReady -> StatusPillState.Ready
    inputs.syncActivityCount > 0 || inputs.connectionState is RadioConnectionState.Syncing -> StatusPillState.Syncing
    inputs.connectionState is RadioConnectionState.Connecting -> StatusPillState.Connecting
    inputs.disconnectedPillVisible -> StatusPillState.Disconnected
    else -> StatusPillState.Hidden
}

enum class TransportType {
    BLUETOOTH,
    WIFI,
}

private const val PORT_MIN = 1
private const val PORT_MAX = 65_535
private const val IPV4_OCTET_COUNT = 4
private const val IPV4_OCTET_MIN = 0
private const val IPV4_OCTET_MAX = 255
private const val HOSTNAME_MAX_LENGTH = 253
private const val HOSTNAME_LABEL_MAX_LENGTH = 63

object WifiAddressValidator {
    fun sanitizeHostInput(raw: String): String = raw.replace(",", ".")

    fun isValidHost(raw: String): Boolean {
        val host = raw.trim()
        if (host.isEmpty()) return false
        return if (looksLikeIPv4(host)) isValidIPv4(host) else isValidHostname(host)
    }

    fun isValidIPv4(address: String): Boolean {
        val parts = address.split(".")
        if (parts.size != IPV4_OCTET_COUNT) return false
        return parts.all { part ->
            val num = part.toIntOrNull()
            num != null && num in IPV4_OCTET_MIN..IPV4_OCTET_MAX
        }
    }

    fun isValidPort(port: String): Boolean {
        val num = port.toIntOrNull() ?: return false
        return num in PORT_MIN..PORT_MAX
    }

    private fun looksLikeIPv4(host: String): Boolean {
        val parts = host.split(".")
        if (parts.isEmpty()) return false
        return parts.all { part -> part.isNotEmpty() && part.all { it in '0'..'9' } }
    }

    private fun isValidHostname(host: String): Boolean {
        val candidate = if (host.endsWith(".")) host.dropLast(1) else host
        if (candidate.length !in 1..HOSTNAME_MAX_LENGTH) return false
        val labels = candidate.split(".")
        return labels.isNotEmpty() && labels.all { isValidHostnameLabel(it) }
    }

    private fun isValidHostnameLabel(label: String): Boolean {
        if (label.length !in 1..HOSTNAME_LABEL_MAX_LENGTH) return false
        val first = label.first()
        val last = label.last()
        if (first == '-' || last == '-') return false
        return label.all { ch ->
            ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-'
        }
    }
}
