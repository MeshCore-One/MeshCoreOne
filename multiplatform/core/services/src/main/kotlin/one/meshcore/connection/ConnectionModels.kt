package one.meshcore.connection

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import one.meshcore.backup.ConnectionMethod
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactDeviceException
import one.meshcore.contact.ContactPingResult
import one.meshcore.di.SimulatorSessionSpec
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.UNKNOWN_FIRMWARE_CODE
import one.meshcore.model.Uuid
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.MeshError
import one.meshcore.remotenode.toMeshError
import one.meshcore.rust.RustHostServices
import one.meshcore.settings.PersistentLogger
import one.meshcore.settings.RadioWifiLinkFacts
import one.meshcore.suspendRunCatchingException
import one.meshcore.trace.MAX_TRACE_HASH_MODE
import one.meshcore.trace.MIN_TRACE_HASH_MODE
import one.meshcore.trace.traceHashSize
import one.meshcore.transport.BluetoothUnauthorizedException
import one.meshcore.transport.BondLostException
import one.meshcore.transport.MeshLink
import one.meshcore.transport.TcpProbeResult
import uniffi.mc1_app.TraceExecutionMode
import uniffi.mc1_app.TraceExecutionOutput

interface MeshLinkFactory {
    fun createBleLink(deviceId: String, reconnect: Boolean = false): MeshLink

    fun createWifiLink(host: String, port: Int, heartbeat: suspend () -> TcpProbeResult): MeshLink =
        error("no wifiLinkFactory configured")

    fun bluetoothAdapterEnabled(): Boolean = true

    fun bluetoothConnectAuthorized(): Boolean = true

    fun isSimulatorHandle(handle: String): Boolean = false

    fun isSimulatorDeviceId(id: Uuid): Boolean = false

    fun createSimulatorSession(nowEpochSeconds: Double): SimulatorSessionSpec? = null
}

fun meshLinkFactory(
    ble: (deviceId: String) -> MeshLink = { error("no ble linkFactory configured") },
    reconnectBle: ((deviceId: String) -> MeshLink)? = null,
    wifi: (host: String, port: Int, heartbeat: suspend () -> TcpProbeResult) -> MeshLink = { _, _, _ ->
        error("no wifiLinkFactory configured")
    },
    bluetoothAdapterEnabled: () -> Boolean = { true },
    bluetoothConnectAuthorized: () -> Boolean = { true },
    isSimulatorHandle: (String) -> Boolean = { false },
    isSimulatorDeviceId: (Uuid) -> Boolean = { false },
    createSimulatorSession: (Double) -> SimulatorSessionSpec? = { null },
): MeshLinkFactory = object : MeshLinkFactory {
    override fun createBleLink(deviceId: String, reconnect: Boolean): MeshLink =
        if (reconnect && reconnectBle != null) reconnectBle(deviceId) else ble(deviceId)

    override fun createWifiLink(host: String, port: Int, heartbeat: suspend () -> TcpProbeResult): MeshLink =
        wifi(host, port, heartbeat)

    override fun bluetoothAdapterEnabled(): Boolean = bluetoothAdapterEnabled()

    override fun bluetoothConnectAuthorized(): Boolean = bluetoothConnectAuthorized()

    override fun isSimulatorHandle(handle: String): Boolean = isSimulatorHandle(handle)

    override fun isSimulatorDeviceId(id: Uuid): Boolean = isSimulatorDeviceId(id)

    override fun createSimulatorSession(nowEpochSeconds: Double): SimulatorSessionSpec? =
        createSimulatorSession(nowEpochSeconds)
}

enum class RadioCleanupState { RUNNING, FAILED, COMPLETED }
data class RadioCleanupItem(val radioId: Uuid, val radioName: String, val state: RadioCleanupState)

sealed class CompanionAssociateResult {
    data class Associated(val association: CompanionAssociation) : CompanionAssociateResult()
    data object Cancelled : CompanionAssociateResult()
    data object Unavailable : CompanionAssociateResult()
    data class Failed(val message: String? = null) : CompanionAssociateResult()
}

const val FRESH_COMPANION_PAIRING_RETRY_DELAY_MS = 400L

fun shouldFallBackToInAppBleScan(result: CompanionAssociateResult): Boolean =
    result is CompanionAssociateResult.Unavailable || result is CompanionAssociateResult.Failed

fun shouldRetryCompanionAssociateAfterLeftoverForget(result: CompanionAssociateResult): Boolean =
    shouldFallBackToInAppBleScan(result)

class DeviceForgetCancelledException : Exception("cancelled")

suspend fun associateAfterLeftoverForget(
    associate: suspend () -> CompanionAssociateResult,
    delayMs: suspend (Long) -> Unit = { delay(it) },
): CompanionAssociateResult {
    val first = associate()
    if (!shouldRetryCompanionAssociateAfterLeftoverForget(first)) return first
    delayMs(FRESH_COMPANION_PAIRING_RETRY_DELAY_MS)
    return associate()
}

suspend fun disconnectLiveRadioBeforeCompanionPairing(isRadioLinked: Boolean, disconnect: suspend () -> Unit) {
    if (isRadioLinked) disconnect()
}

suspend fun prepareCompanionChooser(
    isRadioLinked: Boolean,
    hasLeftovers: Boolean,
    disconnect: suspend () -> Unit,
    noteWantsConnection: suspend () -> Unit,
): Boolean {
    if (hasLeftovers) return false
    disconnectLiveRadioBeforeCompanionPairing(isRadioLinked, disconnect)
    noteWantsConnection()
    return true
}

data class FreshCompanionAssociate(
    val isRadioLinked: Boolean,
    val disconnect: suspend () -> Unit,
    val isAvailable: Boolean,
    val associate: suspend () -> CompanionAssociateResult,
    val delayMs: suspend (Long) -> Unit = { delay(it) },
    val noteWantsConnection: suspend () -> Unit = {},
)

suspend fun completeFreshCompanionAssociate(pairing: FreshCompanionAssociate): CompanionAssociateResult {
    if (pairing.isRadioLinked) pairing.disconnect()
    pairing.noteWantsConnection()
    return if (pairing.isAvailable) {
        associateAfterLeftoverForget(pairing.associate, pairing.delayMs)
    } else {
        CompanionAssociateResult.Unavailable
    }
}

interface CompanionDeviceRegistry {
    val isAvailable: Boolean
    fun associations(): List<CompanionAssociation>
    suspend fun associate(): CompanionAssociateResult
    fun cancelAssociate() = Unit
    fun disassociate(handle: String)
    val canDropOsBond: Boolean get() = false
    val associationRemovals: Flow<List<CompanionAssociation>> get() = emptyFlow()
    fun refreshAssociationSnapshot(): List<CompanionAssociation> = emptyList()
    fun syncObservedPresence(handles: Collection<String>) = Unit
}

fun companionPresenceHandlesToObserve(
    associations: List<CompanionAssociation>,
    lastWantedBleHandle: String?,
    userDisconnected: Boolean,
): List<String> {
    val wanted = lastWantedBleHandle?.trim().orEmpty()
    if (userDisconnected || wanted.isEmpty()) return emptyList()
    return associations.mapNotNull { a -> a.handle.takeIf { companionHandleMatches(it, wanted) } }
}

fun shouldStartConnectionOnRadioPresence(
    appearedHandle: String?,
    lastWantedBleHandle: String?,
    userDisconnected: Boolean,
): Boolean = !userDisconnected &&
    appearedHandle != null &&
    lastWantedBleHandle != null &&
    companionHandleMatches(appearedHandle, lastWantedBleHandle)

sealed interface ConnectionIntent {
    data object None : ConnectionIntent
    data object UserDisconnected : ConnectionIntent
    data class WantsConnection(val forceFullSync: Boolean = false) : ConnectionIntent

    val wantsConnection: Boolean get() = this is WantsConnection
    val isUserDisconnected: Boolean get() = this is UserDisconnected
    val persistedDisconnectFlag: Boolean get() = this is UserDisconnected

    companion object {
        fun restored(userExplicitlyDisconnected: Boolean): ConnectionIntent =
            if (userExplicitlyDisconnected) UserDisconnected else None
    }
}

@Inject
@SingleIn(AppScope::class)
class ConnectionIntentStore(private val prefs: PreferencesStore) {
    suspend fun restore(): ConnectionIntent =
        ConnectionIntent.restored(prefs.getBoolean(PersistenceKeys.USER_EXPLICITLY_DISCONNECTED) ?: false)

    suspend fun persist(intent: ConnectionIntent) =
        prefs.putBoolean(PersistenceKeys.USER_EXPLICITLY_DISCONNECTED, intent.persistedDisconnectFlag)
}

data class ConnectionSettingsSnapshot(
    val transportType: TransportType?,
    val blePin: Long,
    val wifiHost: String?,
    val wifiPort: Int?,
    val hasBluetoothMethod: Boolean,
    val hasWifiMethod: Boolean,
    val bluetoothHandle: String? = null,
) {
    val isCustomBlePin: Boolean get() = blePin != BLE_PIN_UNSET && blePin != BLE_PIN_FIRMWARE_DEFAULT

    override fun toString(): String = "ConnectionSettingsSnapshot(transportType=$transportType, blePin=[REDACTED], " +
        "wifiHost=$wifiHost, wifiPort=$wifiPort, hasBluetoothMethod=$hasBluetoothMethod, " +
        "hasWifiMethod=$hasWifiMethod, bluetoothHandle=$bluetoothHandle)"

    companion object {
        const val BLE_PIN_FIRMWARE_DEFAULT = 123_456L
        const val BLE_PIN_UNSET = 0L
    }
}

enum class DevicePlatform { ESP32, NRF52, UNKNOWN }

val DevicePlatform.staleCleanupBatchLimit: Int
    get() = if (this == DevicePlatform.NRF52) 50 else 20

fun interface DeviceSyncListener {
    suspend fun onDeviceSynced()
}

enum class DisconnectReason {
    USER_INITIATED,
    PAIRING_NEW_DEVICE,
    RESYNC_FAILED,
    WIFI_ADDRESS_CHANGE,
    POWER_OFF,
    FOREGROUND_SERVICE_TIMEOUT,
    ;

    val clearsUserIntent: Boolean get() = this == USER_INITIATED || this == POWER_OFF
}

sealed interface PairingFailure {
    data class ConnectionFailed(val deviceId: String, val isAuthenticationFailure: Boolean) : PairingFailure
}

sealed interface SavedDeviceConnectError {
    data object BluetoothUnauthorized : SavedDeviceConnectError
    data object AuthenticationFailed : SavedDeviceConnectError
    data class Other(val message: String?) : SavedDeviceConnectError
}

fun isBluetoothUnauthorized(error: Throwable): Boolean = error is BluetoothUnauthorizedException ||
    (error is MeshBridgeException && error.code == BridgeErrorCode.BLUETOOTH_UNAUTHORIZED)

fun classifySavedDeviceConnectError(error: Throwable): SavedDeviceConnectError = when {
    isBluetoothUnauthorized(error) -> SavedDeviceConnectError.BluetoothUnauthorized
    error is BondLostException -> SavedDeviceConnectError.AuthenticationFailed
    else -> SavedDeviceConnectError.Other(null)
}

fun isBluetoothPowerOnEdge(wasEnabled: Boolean, isEnabled: Boolean): Boolean = !wasEnabled && isEnabled
fun canArmBleReconnect(state: RadioConnectionState): Boolean = state is RadioConnectionState.Disconnected
fun shouldRunForegroundWifiOrBleArm(canArmBle: Boolean, bleReconnectInProgress: Boolean): Boolean =
    canArmBle && !bleReconnectInProgress

object DeviceSelectionFilter {
    fun bleHandle(methods: List<ConnectionMethod>, lastHandleIfThisDevice: String?): String? {
        methods.filterIsInstance<ConnectionMethod.Bluetooth>()
            .firstNotNullOfOrNull { it.displayName?.let(::normalizeBleHandle)?.takeIf(String::isNotEmpty) }
            ?.let { return it }
        val last = lastHandleIfThisDevice?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val isWifi = methods.filterIsInstance<ConnectionMethod.WiFi>()
            .any { wifiTransportHandle(it.host, it.port) == last }
        return if (isWifi) null else normalizeBleHandle(last)
    }

    fun wifiTransportHandle(host: String, port: Int): String = "$host:$port"
    fun isConnectable(methods: List<ConnectionMethod>, bleHandle: String?): Boolean =
        methods.any { it is ConnectionMethod.WiFi } || !bleHandle.isNullOrBlank()
    fun primaryWifi(methods: List<ConnectionMethod>): ConnectionMethod.WiFi? =
        methods.filterIsInstance<ConnectionMethod.WiFi>().firstOrNull()
}

enum class WifiSettingsSupport { UNKNOWN, SUPPORTED, UNAVAILABLE }
const val CONNECTION_LINK_DEFAULT_WIFI_PORT = 5000

data class ConnectionLinkWifiDial(val host: String, val port: Int) {
    val displayHost: String? get() = host.trim().ifEmpty { null }
    val canDial: Boolean get() = displayHost != null
}

data class ActiveLinkSwitch(
    val previousTransport: TransportType,
    val target: TransportType? = null,
    val hasBluetoothPeripheral: Boolean,
    val wifi: ConnectionLinkWifiDial? = null,
    val radioId: Uuid? = null,
    val deviceId: Uuid? = null,
    val bluetoothHandle: String? = null,
) {
    val displayHost: String? get() = if (previousTransport == TransportType.WIFI) wifi?.displayHost else null
}

data class ConnectionLinkRow(val link: TransportType, val address: String?, val canSwitch: Boolean)

sealed interface ConnectionLinkSettingsDetail {
    data object Bluetooth : ConnectionLinkSettingsDetail
    data class Host(val host: String) : ConnectionLinkSettingsDetail
    data object Wifi : ConnectionLinkSettingsDetail
}

data class ConnectionLinkSnapshot(
    val rows: List<ConnectionLinkRow>,
    val checked: TransportType?,
    val target: TransportType?,
    val settingsDetail: ConnectionLinkSettingsDetail,
)

data class ConnectionLinkInputs(
    val liveTransport: TransportType?,
    val hasSavedPeripheral: Boolean,
    val wifiSupport: WifiSettingsSupport,
    val wifiAssociated: Boolean,
    val wifiDial: ConnectionLinkWifiDial?,
    val activeSwitch: ActiveLinkSwitch?,
    val bluetoothDialReady: Boolean? = null,
)

data class ConnectionLinkDialFacts(
    val radioId: Uuid?,
    val deviceId: Uuid?,
    val bluetoothHandle: String?,
    val wifi: ConnectionLinkWifiDial?,
)

val AbsentLinkSwitch: StateFlow<ActiveLinkSwitch?> = MutableStateFlow(null)

fun connectionLinkRows(inputs: ConnectionLinkInputs): ConnectionLinkSnapshot {
    val active = inputs.activeSwitch
    val checked = active?.previousTransport ?: inputs.liveTransport
    val target = active?.target
    val host = if (active != null) active.wifi?.displayHost else inputs.wifiDial?.displayHost
    val showBt = if (active != null) {
        active.previousTransport == TransportType.BLUETOOTH ||
            active.hasBluetoothPeripheral ||
            target == TransportType.BLUETOOTH
    } else {
        inputs.liveTransport == TransportType.BLUETOOTH || inputs.hasSavedPeripheral
    }
    val btReady = if (active != null) {
        active.hasBluetoothPeripheral
    } else {
        inputs.bluetoothDialReady ?: inputs.hasSavedPeripheral
    }
    val btCanSwitch = btReady && inputs.liveTransport != TransportType.BLUETOOTH
    val showWifi = if (active != null) {
        active.previousTransport == TransportType.WIFI || active.wifi != null || target == TransportType.WIFI
    } else {
        inputs.liveTransport == TransportType.WIFI || inputs.wifiSupport == WifiSettingsSupport.SUPPORTED
    }
    val wifiReady = if (active != null) {
        active.wifi?.canDial == true
    } else {
        inputs.wifiAssociated && inputs.wifiDial?.canDial == true
    }
    val wifiCanSwitch = inputs.liveTransport != TransportType.WIFI && wifiReady
    val rows = buildList {
        if (showBt) add(ConnectionLinkRow(TransportType.BLUETOOTH, null, btCanSwitch))
        if (showWifi) add(ConnectionLinkRow(TransportType.WIFI, host, wifiCanSwitch))
    }
    val checkedHost = if (checked == TransportType.WIFI) host else null
    val detail = when (checked) {
        TransportType.BLUETOOTH, null -> ConnectionLinkSettingsDetail.Bluetooth
        TransportType.WIFI ->
            checkedHost?.let(ConnectionLinkSettingsDetail::Host) ?: ConnectionLinkSettingsDetail.Wifi
    }
    return ConnectionLinkSnapshot(rows, checked, target, detail)
}

fun connectionLinkPresentation(
    snapshot: ConnectionSettingsSnapshot?,
    activeSwitch: ActiveLinkSwitch? = null,
    wifiFacts: RadioWifiLinkFacts? = null,
): ConnectionLinkSnapshot {
    val saved = snapshot?.wifiHost?.let {
        ConnectionLinkWifiDial(it, snapshot.wifiPort ?: CONNECTION_LINK_DEFAULT_WIFI_PORT)
    }
    val dial = captureConnectionWifiDial(
        snapshot?.transportType,
        saved,
        wifiFacts?.ipAddress.takeIf { wifiFacts?.associated == true },
    )
    return connectionLinkRows(
        ConnectionLinkInputs(
            liveTransport = snapshot?.transportType,
            hasSavedPeripheral = snapshot?.hasBluetoothMethod == true,
            wifiSupport = wifiFacts?.support ?: WifiSettingsSupport.UNKNOWN,
            wifiAssociated = wifiFacts?.associated == true,
            wifiDial = dial,
            activeSwitch = activeSwitch,
            bluetoothDialReady = !snapshot?.bluetoothHandle.isNullOrBlank(),
        ),
    )
}

fun captureConnectionWifiDial(
    liveTransport: TransportType?,
    saved: ConnectionLinkWifiDial?,
    reportedHost: String?,
): ConnectionLinkWifiDial? {
    val endpoint = saved?.let {
        val host = it.host.trim()
        val valid = WifiAddressValidator.isValidHost(host) && WifiAddressValidator.isValidPort(it.port.toString())
        it.copy(host = host).takeIf { valid }
    }
    return if (endpoint != null || liveTransport == TransportType.WIFI) {
        endpoint
    } else {
        reportedHost?.trim()?.takeIf(WifiAddressValidator::isValidHost)?.let {
            ConnectionLinkWifiDial(it, CONNECTION_LINK_DEFAULT_WIFI_PORT)
        }
    }
}

@Suppress("TooGenericExceptionCaught")
suspend fun contactZeroHopPing(
    contact: ContactDto,
    services: RustHostServices,
    pathHashMode: Int,
    @Suppress("UNUSED_PARAMETER") nowMs: () -> Long,
    onHeard: suspend () -> Unit = {},
): ContactPingResult {
    val mode = pathHashMode.coerceIn(MIN_TRACE_HASH_MODE, MAX_TRACE_HASH_MODE)
    val pathData = contact.publicKey.copyOf(minOf(traceHashSize(mode), contact.publicKey.size))
    return try {
        val output = services.executeTrace(
            radioId = contact.radioID,
            tag = null,
            flags = mode,
            path = pathData,
            mode = TraceExecutionMode.ZERO_HOP_PING,
        )
        val result = when (output) {
            is TraceExecutionOutput.SnrObserved -> ContactPingResult.Success(
                latencyMs = output.roundTripMs.toInt(),
                snrThere = output.remoteSnr ?: 0.0,
                snrBack = output.localSnr,
            )
            is TraceExecutionOutput.TraceData -> {
                val hops = output.trace.path
                val snrThere = hops.firstOrNull()?.snrQuarterDb?.toDouble()?.div(SNR_QUARTER_DB_SCALE) ?: 0.0
                val snrBack = hops.lastOrNull()?.snrQuarterDb?.toDouble()?.div(SNR_QUARTER_DB_SCALE) ?: snrThere
                ContactPingResult.Success(
                    latencyMs = output.roundTripMs.toInt(),
                    snrThere = snrThere,
                    snrBack = snrBack,
                )
            }
        }
        try {
            onHeard()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
        result
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: MeshBridgeException) {
        if (error.code == BridgeErrorCode.TIMEOUT) ContactPingResult.NoResponse else ContactPingResult.SendFailed
    } catch (_: Exception) {
        ContactPingResult.SendFailed
    }
}

private const val SNR_QUARTER_DB_SCALE = 4.0

const val FAILED_PERSIST_DISCONNECT_DIAGNOSTIC = "Failed to persist disconnect diagnostic"
const val FAILED_PERSIST_LAST_CONNECTION = "Failed to persist last connection"
const val FAILED_READ_LAST_CONNECTION = "Failed to read last connection"

suspend fun applyLastConnectionPersist(persist: suspend () -> Unit, logger: PersistentLogger, failLine: String) {
    suspendRunCatchingException { persist() }.onFailure { logger.warning("$failLine: ${it.message ?: it}") }
}

suspend fun readLastConnectionForgotten(readDeviceId: suspend () -> Uuid?, warning: (String) -> Unit): Boolean =
    suspendRunCatchingException { readDeviceId() == null }.getOrElse {
        warning("$FAILED_READ_LAST_CONNECTION: ${it.message ?: it}")
        false
    }

suspend fun readLastConnectedDeviceId(
    readDeviceId: suspend () -> Uuid?,
    warning: (String) -> Unit,
    fallback: Uuid,
): Uuid? = suspendRunCatchingException { readDeviceId() }.getOrElse {
    warning("$FAILED_READ_LAST_CONNECTION: ${it.message ?: it}")
    fallback
}

suspend fun readLastConnectionRadioId(readRadioId: suspend () -> Uuid?, warning: (String) -> Unit): Uuid? =
    suspendRunCatchingException { readRadioId() }.getOrElse {
        warning("$FAILED_READ_LAST_CONNECTION: ${it.message ?: it}")
        null
    }

internal suspend fun rebootWithExpectedDisconnect(reboot: suspend () -> Unit) {
    try {
        reboot()
    } catch (error: MeshBridgeException) {
        if (error.code !in EXPECTED_REBOOT_DISCONNECTS) throw error
    }
}

private val EXPECTED_REBOOT_DISCONNECTS = setOf(
    BridgeErrorCode.TIMEOUT,
    BridgeErrorCode.CONNECTION_LOST,
    BridgeErrorCode.NOT_CONNECTED,
)

internal fun contactDeviceFailure(error: MeshBridgeException): Throwable =
    if (error.code == BridgeErrorCode.DEVICE_ERROR) {
        ContactDeviceException(error.firmwareErrorCode ?: UNKNOWN_FIRMWARE_CODE)
    } else {
        error
    }

internal suspend inline fun <T> mapNodeError(block: suspend () -> T): T = try {
    block()
} catch (e: MeshBridgeException) {
    throw meshErrorFromBridge(e)
}

internal fun meshErrorFromBridge(error: MeshBridgeException): MeshError = error.toMeshError()
