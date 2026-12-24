package one.meshcore.remotenode.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactoryKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.contact.UserLocation
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.ListInvalidationBus
import one.meshcore.di.RadioActionsPort
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.bestAvailableLocation
import one.meshcore.model.Uuid
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.remotenode.NodeSnapshotService
import one.meshcore.remotenode.RepeaterAdminService
import one.meshcore.remotenode.SensorAdminService
import one.meshcore.room.RoomServerService
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.DemoModeStore
import one.meshcore.theme.AppColorSchemePreference
import kotlin.time.Duration

private const val KEY_TAB_PREFIX = "repeaterSurfaceTab:"

@Suppress("LongParameterList", "TooManyFunctions")
class RepeaterSurfaceViewModel(
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    val contactService: () -> ContactService? = { null },
    val radioId: () -> Uuid? = { null },
    val discoveredNodeStore: () -> DiscoveredNodeStore? = { null },
    val userLocation: () -> UserLocation? = { null },
    val locationService: LocationService? = null,
    val isOffline: StateFlow<Boolean> = MutableStateFlow(false),
    val mapColorSchemePreference: StateFlow<AppColorSchemePreference> =
        MutableStateFlow(AppColorSchemePreference.SYSTEM),
    val connectionState: StateFlow<RadioConnectionState> = MutableStateFlow(RadioConnectionState.Ready("")),
    val preferences: PreferencesStore? = null,
    val mapDisplayPreferences: MapDisplayPreferencesStore? = null,
    val deviceHashSize: () -> Int? = { null },
    val repeaterAdminService: () -> RepeaterAdminService? = { null },
    val sensorAdminService: () -> SensorAdminService? = { null },
    val roomServerService: () -> RoomServerService? = { null },
    val nodeSnapshotService: () -> NodeSnapshotService? = { null },
    val nodePasswordStore: () -> NodePasswordStore? = { null },
    val contactListInvalidations: Flow<Unit> = emptyFlow(),
    val workspaces: RemoteAdminWorkspaces? = null,
    private val demoModeEnabled: () -> Boolean = { false },
    val sendRadioCliCommand: (suspend (ByteArray, String, Duration) -> String)? = null,
    val contactStore: () -> ContactStore? = { contactService()?.store },
) : ViewModel() {
    @Suppress("LongParameterList")
    @AssistedInject
    constructor(
        @Assisted savedStateHandle: SavedStateHandle,
        activePartition: ActivePartitionTracker,
        contactStore: ContactStore,
        activeSession: ActiveSessionProvider,
        appState: AppSessionCoordinator,
        platformPorts: HostTransportCapabilities,
        radioActionsPort: RadioActionsPort,
        activeDeviceSettings: ActiveDeviceSettings,
        discoveredNodeStore: DiscoveredNodeStore,
        preferences: PreferencesStore,
        mapDisplayPreferences: MapDisplayPreferencesStore,
        nodePasswordStore: NodePasswordStore,
        listInvalidationBus: ListInvalidationBus,
        remoteAdminWorkspaces: RemoteAdminWorkspaces,
        demoModeStore: DemoModeStore,
    ) : this(
        savedStateHandle = savedStateHandle,
        contactService = { activeSession.services?.contactService },
        radioId = { activePartition.currentRadioId() },
        discoveredNodeStore = { discoveredNodeStore },
        userLocation = {
            bestAvailableLocation(
                phoneLocation = platformPorts.locationService?.currentLocation?.value,
                nodeLocation = activeDeviceSettings.location
                    ?.takeIf { it.hasLocation }
                    ?.let { LatLng(it.latitude, it.longitude) },
            )?.let { UserLocation(it.latitude, it.longitude) }
        },
        locationService = platformPorts.locationService,
        isOffline = platformPorts.isOfflineFlow,
        mapColorSchemePreference = mapDisplayPreferences.mapColorScheme,
        connectionState = appState.connectionState,
        preferences = preferences,
        mapDisplayPreferences = mapDisplayPreferences,
        deviceHashSize = { activeDeviceSettings.routingHopBytes() },
        repeaterAdminService = { activeSession.services?.repeaterAdminService },
        sensorAdminService = { activeSession.services?.sensorAdminService },
        roomServerService = { activeSession.services?.roomServerService },
        nodeSnapshotService = { activeSession.services?.nodeSnapshotService },
        nodePasswordStore = { nodePasswordStore },
        contactListInvalidations = listInvalidationBus.invalidations,
        workspaces = remoteAdminWorkspaces,
        demoModeEnabled = { demoModeStore.isEnabled.value },
        sendRadioCliCommand = radioActionsPort::sendRadioCliCommand,
        contactStore = { contactStore },
    )

    fun isRadioReady(): Boolean = connectionState.value.isReady

    fun isRadioConnected(): Boolean = connectionState.value.isConnected

    fun isDemoHistoryEnabled(): Boolean = demoModeEnabled()

    internal fun selectedTab(session: RemoteNodeSessionDto): AdminManagementTab {
        val raw = savedStateHandle.get<String>(tabKey(session))
        return AdminManagementTab.entries.firstOrNull { it.name == raw } ?: AdminManagementTab.SETTINGS
    }

    internal fun selectTab(session: RemoteNodeSessionDto, tab: AdminManagementTab) {
        savedStateHandle[tabKey(session)] = tab.name
    }

    private fun tabKey(session: RemoteNodeSessionDto): String =
        "$KEY_TAB_PREFIX${session.radioID.value}:${session.id.value}"

    @AssistedFactory
    @ViewModelAssistedFactoryKey(RepeaterSurfaceViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): RepeaterSurfaceViewModel = create(extras.createSavedStateHandle())

        fun create(@Assisted savedStateHandle: SavedStateHandle): RepeaterSurfaceViewModel
    }
}
