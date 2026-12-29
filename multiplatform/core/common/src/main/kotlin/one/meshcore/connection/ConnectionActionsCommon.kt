package one.meshcore.connection

import androidx.compose.runtime.Immutable
import one.meshcore.model.Uuid
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore

@Immutable
class BleMac private constructor(private val raw: ByteArray) : Comparable<BleMac> {
    val formatted: String = formatBleMac(raw)

    fun toBytes(): ByteArray = raw.copyOf()

    override fun compareTo(other: BleMac): Int {
        for (i in raw.indices) {
            val cmp = (raw[i].toInt() and MAC_BYTE_MASK) - (other.raw[i].toInt() and MAC_BYTE_MASK)
            if (cmp != 0) return cmp
        }
        return 0
    }

    override fun equals(other: Any?): Boolean = this === other || (other is BleMac && raw.contentEquals(other.raw))

    override fun hashCode(): Int = raw.contentHashCode()

    override fun toString(): String = formatted

    companion object {
        const val BYTE_LENGTH: Int = 6
        private const val FORMATTED_LENGTH: Int = 17
        private const val MAC_BYTE_MASK: Int = 0xFF
        private const val HIGH_NIBBLE_SHIFT: Int = 4
        private const val NIBBLE_MASK: Int = 0x0F
        private const val HEX_UPPER: String = "0123456789ABCDEF"
        private const val HEX_RADIX: Int = 16

        fun fromBytes(bytes: ByteArray): BleMac {
            require(bytes.size == BYTE_LENGTH) { "BleMac must be $BYTE_LENGTH bytes, got ${bytes.size}" }
            return BleMac(bytes.copyOf())
        }

        fun parseOrNull(raw: String): BleMac? {
            val trimmed = raw.trim()
            if (trimmed.length != FORMATTED_LENGTH) return null
            val bytes = ByteArray(BYTE_LENGTH)
            for (i in 0 until BYTE_LENGTH) {
                val base = i * 3
                if (i > 0 && trimmed[base - 1] != ':') return null
                val hi = trimmed[base].digitToIntOrNull(HEX_RADIX) ?: return null
                val lo = trimmed[base + 1].digitToIntOrNull(HEX_RADIX) ?: return null
                bytes[i] = ((hi shl HIGH_NIBBLE_SHIFT) or lo).toByte()
            }
            return BleMac(bytes)
        }

        fun parse(raw: String): BleMac =
            parseOrNull(raw) ?: throw IllegalArgumentException("Invalid BLE MAC address: $raw")

        private fun formatBleMac(bytes: ByteArray): String {
            val chars = CharArray(FORMATTED_LENGTH)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and MAC_BYTE_MASK
                val base = i * 3
                chars[base] = HEX_UPPER[v ushr HIGH_NIBBLE_SHIFT]
                chars[base + 1] = HEX_UPPER[v and NIBBLE_MASK]
                if (i + 1 < bytes.size) chars[base + 2] = ':'
            }
            return String(chars)
        }
    }
}

@Immutable
sealed interface PairingTarget {
    data class Ble(val mac: BleMac) : PairingTarget

    data class SavedRadio(val radioId: Uuid) : PairingTarget
}

interface ConnectionSavedDeviceActions {
    suspend fun listSavedDevices(): List<SavedRadioDevice> = emptyList()

    suspend fun lastConnectedRadioId(): Uuid? = null

    suspend fun connectSavedDevice(device: SavedRadioDevice) {
        error("Saved-device connect is not available")
    }

    suspend fun deleteSavedDevice(radioId: Uuid) = Unit

    suspend fun removePairingForRetry(target: PairingTarget) = Unit

    fun dismissAlert()

    fun requestConnectPicker() = Unit

    // Android CompanionDeviceManager.removeBond requires API 36+; older hosts return false.
    fun canDropOsBond(): Boolean = false
}

interface ConnectionSessionActions {
    suspend fun connect(target: PairingTarget)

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

    data class BondLost(val mac: BleMac) : RadioConnectionState {
        override val handle: String get() = mac.formatted
    }
}

@Immutable
sealed interface RadioEndpoint {
    val handle: String
    val transportType: TransportType

    data class Ble(val mac: BleMac, val displayName: String? = null) : RadioEndpoint {
        val macAddress: String get() = mac.formatted
        override val handle: String get() = mac.formatted
        override val transportType: TransportType get() = TransportType.BLUETOOTH

        companion object {
            operator fun invoke(rawAddress: String, displayName: String? = null): Ble =
                Ble(BleMac.parse(rawAddress), displayName)
        }
    }

    data class CoreBluetooth(val peripheralUuid: Uuid, val displayName: String? = null) : RadioEndpoint {
        override val handle: String get() = peripheralUuid.value
        override val transportType: TransportType get() = TransportType.BLUETOOTH
    }

    @ConsistentCopyVisibility
    data class Wifi private constructor(val host: String, val port: Int, val displayName: String? = null) :
        RadioEndpoint {
        override val handle: String get() = "$host:$port"
        override val transportType: TransportType get() = TransportType.WIFI

        companion object {
            operator fun invoke(rawHost: String, port: Int, displayName: String? = null): Wifi =
                Wifi(rawHost.trim(), port, displayName)
        }
    }
}

suspend fun PreferencesStore.lastConnectedRadioId(): Uuid? =
    getString(PersistenceKeys.LAST_CONNECTED_RADIO_ID)?.let(Uuid::parseOrNull)

suspend fun PreferencesStore.lastConnectedReconnectRadioId(): Uuid? =
    if (lastConnectedDeviceHandle() != null) lastConnectedRadioId() else null

suspend fun PreferencesStore.lastConnectedDeviceName(): String? = getString(PersistenceKeys.LAST_CONNECTED_DEVICE_NAME)

suspend fun PreferencesStore.lastConnectedDeviceHandle(): String? =
    getString(PersistenceKeys.LAST_CONNECTED_DEVICE_HANDLE)

suspend fun PreferencesStore.persistLastConnection(radioId: Uuid, deviceName: String, handle: String) {
    remove(PersistenceKeys.LAST_CONNECTED_DEVICE_ID)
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
    val radioId: Uuid,
    val name: String,
    val wifi: RadioEndpoint.Wifi?,
    val bleMac: BleMac?,
    val lastConnected: Double,
) {
    val bleHandle: String? get() = bleMac?.formatted

    val connectsViaWiFi: Boolean get() = wifi != null

    val isConnectable: Boolean get() = wifi != null || bleMac != null
}

// Case-insensitive lookup because Kable advertisement IDs and stored handles can differ in case.
fun bleScanRssiForHandle(handle: String?, signalByHandle: Map<String, Int>): Int? {
    val key = handle?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    signalByHandle[key]?.let { return it }
    return signalByHandle.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
}

const val DEFAULT_WIFI_TCP_PORT = 5000

fun wifiPortDraftText(savedPort: Int?): String = savedPort?.toString() ?: DEFAULT_WIFI_TCP_PORT.toString()

fun wifiShortDescription(wifi: RadioEndpoint.Wifi): String =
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
