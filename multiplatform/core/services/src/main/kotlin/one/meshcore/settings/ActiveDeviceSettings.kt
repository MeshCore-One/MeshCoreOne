package one.meshcore.settings

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.PairingState
import one.meshcore.backup.RegionSelection
import one.meshcore.battery.BatteryOcv
import one.meshcore.battery.OcvEditorState
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.ConnectionSettingsSnapshot
import one.meshcore.connection.DeviceSelectionFilter
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.RadioEndpoint
import one.meshcore.connection.TransportType
import one.meshcore.di.AppCoroutineScope
import one.meshcore.model.Uuid
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.trace.RoutingHashWidth
import one.meshcore.trace.TraceHashWidth
import one.meshcore.trace.effectiveTraceHashWidth
import one.meshcore.trace.routingHashSize

@Inject
@SingleIn(AppScope::class)
class ActiveDeviceSettings(
    @AppCoroutineScope scope: CoroutineScope,
    deviceStore: RustDeviceStore,
    activeSession: ActiveSessionProvider,
    preferences: PreferencesStore,
) {
    private data class Projection(
        val device: DeviceDto? = null,
        val snapshots: DeviceSettingsSnapshots = DeviceSettingsSnapshots(),
    )

    private data class SessionInputs(
        val connected: Boolean,
        val servicesRadioId: Uuid?,
        val transportType: TransportType?,
    )

    private data class PrefInputs(val region: RegionSelection?, val lastRadioId: Uuid?)

    private val sessionInputs = combine(
        activeSession.connectionState,
        activeSession.activeRadioId,
        activeSession.transportType,
    ) { state: RadioConnectionState, radioId: Uuid?, transport: TransportType? ->
        SessionInputs(
            connected = state.isConnected,
            servicesRadioId = radioId,
            transportType = transport,
        )
    }

    private val prefInputs = combine(
        preferences.observeString(PersistenceKeys.REGION_SELECTION),
        preferences.observeString(PersistenceKeys.LAST_CONNECTED_RADIO_ID),
    ) { rawRegion, rawRadioId ->
        PrefInputs(
            region = rawRegion?.let(RegionSelectionStore::decodeStored),
            lastRadioId = rawRadioId?.let(Uuid::parseOrNull),
        )
    }

    private val projection: StateFlow<Projection> = combine(
        deviceStore.observeDevices().onStart { emit(emptyList()) }.catch { emit(emptyList()) },
        sessionInputs,
        prefInputs,
    ) { devices, session, prefs ->
        val device = if (!session.connected) {
            null
        } else {
            session.servicesRadioId?.let { rid -> devices.firstOrNull { it.radioID == rid } }
                ?: prefs.lastRadioId?.let { rid -> devices.firstOrNull { it.radioID == rid } }
                ?: devices.firstOrNull { it.pairingState == PairingState.PAIRED }
        }
        val snapshots = if (device == null) {
            DeviceSettingsSnapshots(region = prefs.region)
        } else {
            DeviceSettingsSnapshots(
                radio = device.toRadioDeviceSnapshot(),
                location = device.toLocationSettingsSnapshot(),
                connection = device.toConnectionSettingsSnapshot(session.transportType),
                nodesAutoAdd = device.toNodesAutoAddSnapshot(),
                otherParams = device.toDeviceOtherParamsSnapshot(),
                ocv = BatteryOcv.loadEditorState(device.ocvPreset, device.customOCVArrayString),
                region = prefs.region,
            )
        }
        Projection(device = device, snapshots = snapshots)
    }.stateIn(scope, SharingStarted.Eagerly, Projection())

    val connectedDevice: StateFlow<DeviceDto?> = projection
        .map { it.device }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, null)

    val state: StateFlow<DeviceSettingsSnapshots> = projection
        .map { it.snapshots }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, DeviceSettingsSnapshots())

    val radio: RadioDeviceSnapshot? get() = projection.value.snapshots.radio
    val location: LocationSettingsSnapshot? get() = projection.value.snapshots.location
    val connection: ConnectionSettingsSnapshot? get() = projection.value.snapshots.connection
    val nodesAutoAdd: NodesAutoAddSnapshot? get() = projection.value.snapshots.nodesAutoAdd
    val otherParams: DeviceOtherParamsSnapshot? get() = projection.value.snapshots.otherParams
    val ocv: OcvEditorState? get() = projection.value.snapshots.ocv
    val region: RegionSelection? get() = projection.value.snapshots.region

    fun routingHopBytes(): Int? = otherParams?.pathHashMode?.let { routingHashSize(it) }

    fun traceHashWidth(): TraceHashWidth = effectiveTraceHashWidth(
        override = null,
        deviceRoutingWidth = otherParams?.pathHashMode?.let(RoutingHashWidth::fromWireMode),
    )
}

internal fun DeviceDto.toConnectionSettingsSnapshot(transportType: TransportType?): ConnectionSettingsSnapshot {
    val wifi = DeviceSelectionFilter.primaryWifi(endpoints)
    val bluetoothHandle = DeviceSelectionFilter.bleHandle(endpoints)
    val hasBluetooth = endpoints.any { it is RadioEndpoint.Ble || it is RadioEndpoint.CoreBluetooth }
    return ConnectionSettingsSnapshot(
        transportType = transportType,
        blePin = blePin,
        wifiHost = wifi?.host,
        wifiPort = wifi?.port,
        hasBluetoothMethod = hasBluetooth,
        hasWifiMethod = wifi != null,
        bluetoothHandle = bluetoothHandle,
    )
}
