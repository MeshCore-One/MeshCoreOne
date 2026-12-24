package one.meshcore.settings.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactoryKey
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.model.Uuid
import one.meshcore.remotenode.MeshError
import one.meshcore.remotenode.NodeLocationFix
import one.meshcore.remotenode.NodeSnapshotService
import one.meshcore.remotenode.PUBLIC_KEY_PREFIX_LENGTH
import one.meshcore.remotenode.displayablePoints
import one.meshcore.remotenode.telemetryReadingOrNull
import one.meshcore.remotenode.toMeshError
import one.meshcore.remotenode.ui.NodeSectionError
import one.meshcore.remotenode.ui.NodeTelemetryState
import one.meshcore.runExceptionFallback
import one.meshcore.rust.RustHostServices
import one.meshcore.session.RadioSettingsCommandController
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.DeviceSettingsSnapshots

@ContributesIntoMap(AppScope::class)
@ViewModelKey
@Suppress("LongParameterList")
class DeviceInfoSettingsViewModel(
    val connectionState: StateFlow<RadioConnectionState> = MutableStateFlow(RadioConnectionState.Ready("")),
    val deviceSnapshots: StateFlow<DeviceSettingsSnapshots> = MutableStateFlow(DeviceSettingsSnapshots()),
    val battery: StateFlow<BatteryInfo?> = MutableStateFlow(null),
    val batteryOcvArray: StateFlow<List<Int>> = MutableStateFlow(emptyList()),
    val refreshBattery: suspend () -> Unit = {},
    val localNodeName: StateFlow<String?> = MutableStateFlow(null),
    val selfPublicKey: () -> ByteArray? = { null },
    val setNodeName: (suspend (String) -> Unit)? = null,
    val mapDisplayPreferences: MapDisplayPreferencesStore? = null,
    val locationService: LocationService? = null,
) : ViewModel() {
    @Inject
    constructor(
        appState: AppSessionCoordinator,
        runtimeChannels: AppRuntimeChannels,
        activeDeviceSettings: ActiveDeviceSettings,
        radioSettingsController: RadioSettingsCommandController,
        mapDisplayPreferences: MapDisplayPreferencesStore,
        platformPorts: HostTransportCapabilities,
    ) : this(
        connectionState = appState.connectionState,
        deviceSnapshots = activeDeviceSettings.state,
        battery = appState.battery,
        batteryOcvArray = appState.batteryOcvArray,
        refreshBattery = appState::refreshBattery,
        localNodeName = runtimeChannels.localNodeName,
        selfPublicKey = { runtimeChannels.selfPublicKeyBytes.value },
        setNodeName = radioSettingsController::setNodeName,
        mapDisplayPreferences = mapDisplayPreferences,
        locationService = platformPorts.locationService,
    )
}

private const val KEY_TELEMETRY_EXPANDED = "deviceInfoTelemetryExpanded"

data class DeviceInfoTelemetryScope(
    val deviceID: Uuid,
    val radioID: Uuid,
    val publicKey: List<Byte>,
    val services: RustHostServices,
)

class DeviceInfoTelemetryDependencies(
    val scopeProvider: () -> DeviceInfoTelemetryScope?,
    val nodeSnapshotServiceProvider: () -> NodeSnapshotService?,
)

class DeviceInfoTelemetryScreenViewModel internal constructor(
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    val telemetryDependencies: DeviceInfoTelemetryDependencies = DeviceInfoTelemetryDependencies(
        scopeProvider = { null },
        nodeSnapshotServiceProvider = { null },
    ),
) : ViewModel() {
    @AssistedInject
    constructor(
        @Assisted savedStateHandle: SavedStateHandle,
        activeSession: ActiveSessionProvider,
        activeDeviceSettings: ActiveDeviceSettings,
    ) : this(
        savedStateHandle = savedStateHandle,
        telemetryDependencies = DeviceInfoTelemetryDependencies(
            scopeProvider = {
                val services = activeSession.services
                val deviceId = activeDeviceSettings.deviceRowId?.let(Uuid::normalized)
                if (activeSession.connectionState.value.isReady &&
                    services != null &&
                    deviceId != null
                ) {
                    DeviceInfoTelemetryScope(
                        deviceID = deviceId,
                        radioID = services.radioId,
                        publicKey = services.selfPublicKey.toList(),
                        services = services,
                    )
                } else {
                    null
                }
            },
            nodeSnapshotServiceProvider = { activeSession.services?.nodeSnapshotService },
        ),
    )

    private var telemetryJob: Job? = null
    private var boundTarget: DeviceInfoTelemetryScope? = null
    private val mutableState = MutableStateFlow(NodeTelemetryState(expanded = isExpanded))
    val state: StateFlow<NodeTelemetryState> = mutableState.asStateFlow()

    val isExpanded: Boolean get() = savedStateHandle.get<Boolean>(KEY_TELEMETRY_EXPANDED) ?: false

    internal fun bindTarget(target: DeviceInfoTelemetryScope) {
        if (boundTarget == target) return
        telemetryJob?.cancel()
        telemetryJob = null
        boundTarget = target
        mutableState.value = NodeTelemetryState(expanded = isExpanded)
        if (isExpanded) requestTelemetry()
    }

    fun setExpanded(expanded: Boolean) {
        savedStateHandle[KEY_TELEMETRY_EXPANDED] = expanded
        mutableState.update { it.copy(expanded = expanded) }
        if (expanded && !state.value.loaded) requestTelemetry()
    }

    @Suppress("TooGenericExceptionCaught")
    fun requestTelemetry() {
        val target = boundTarget ?: return
        if (!isCurrent(target) || state.value.isLoading) return
        mutableState.update { it.copy(isLoading = true, sectionError = null) }
        telemetryJob?.cancel()
        telemetryJob = viewModelScope.launch {
            try {
                val response = target.services.getSelfTelemetry()
                if (!isCurrent(target)) return@launch
                val key = target.publicKey.toByteArray()
                if (!response.publicKeyPrefix.contentEquals(key.take(PUBLIC_KEY_PREFIX_LENGTH).toByteArray())) {
                    mutableState.update { it.copy(isLoading = false) }
                    return@launch
                }
                val points = response.points.displayablePoints()
                mutableState.update {
                    it.copy(
                        isLoading = false,
                        loaded = true,
                        dataPoints = points,
                        currentLocationFix = NodeLocationFix.primaryFix(points),
                    )
                }
                val reading = points.telemetryReadingOrNull() ?: return@launch
                val snapshots = telemetryDependencies.nodeSnapshotServiceProvider() ?: return@launch
                runExceptionFallback(onFailure = { Unit }) {
                    snapshots.recordSelfTelemetry(
                        deviceID = target.deviceID,
                        radioID = target.radioID,
                        nodePublicKey = key,
                        telemetry = reading.entries.ifEmpty { null },
                        location = reading.location,
                    )
                    Unit
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isCurrent(target)) {
                    val mapped = (error as? MeshBridgeException)?.toMeshError() ?: error
                    mutableState.update {
                        it.copy(
                            isLoading = false,
                            sectionError = if (mapped is MeshError.Timeout) {
                                NodeSectionError.Timeout
                            } else {
                                NodeSectionError.Failed
                            },
                        )
                    }
                }
            }
        }
    }

    suspend fun fetchHistory(): List<NodeStatusSnapshotDto> {
        val target = boundTarget ?: return emptyList()
        if (!isCurrent(target)) return emptyList()
        return telemetryDependencies.nodeSnapshotServiceProvider()?.fetchSelfTelemetry(
            target.radioID,
            target.publicKey.toByteArray(),
        )
            .orEmpty()
    }

    private fun isCurrent(target: DeviceInfoTelemetryScope): Boolean =
        viewModelScope.isActive && boundTarget == target && telemetryDependencies.scopeProvider() == target

    internal fun close() {
        telemetryJob?.cancel()
        telemetryJob = null
        boundTarget = null
    }

    override fun onCleared() {
        close()
        super.onCleared()
    }

    @AssistedFactory
    @ViewModelAssistedFactoryKey(DeviceInfoTelemetryScreenViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): DeviceInfoTelemetryScreenViewModel =
            create(extras.createSavedStateHandle())

        fun create(@Assisted savedStateHandle: SavedStateHandle): DeviceInfoTelemetryScreenViewModel
    }
}
