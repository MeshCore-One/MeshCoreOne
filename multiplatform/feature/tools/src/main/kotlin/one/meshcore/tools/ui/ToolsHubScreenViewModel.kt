package one.meshcore.tools.ui

import androidx.lifecycle.ViewModel
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.pathdetail.loadContacts
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.di.AppClock
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.ListInvalidationBus
import one.meshcore.di.RadioActionsPort
import one.meshcore.map.ElevationService
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.bestAvailableLocation
import one.meshcore.meshcore.DiscoverResponse
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.ToolSelection
import one.meshcore.navigation.claimCliInitialKeyboardFocus
import one.meshcore.navigation.selectTool
import one.meshcore.pathedit.RecentHopsStore
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.runExceptionFallback
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.RadioDeviceSnapshot
import one.meshcore.tools.NodeDiscoveryWorkspace
import one.meshcore.tools.NoiseFloorReading
import one.meshcore.tools.RxLogStore
import one.meshcore.tools.ServiceToolsCliRemoteBridge
import one.meshcore.tools.ToolsCliLocalBridge
import one.meshcore.tools.ToolsCliRemoteBridge
import one.meshcore.tools.ToolsCliTerminalHost
import one.meshcore.tools.TracePathWorkspace
import one.meshcore.trace.SavedTracePathStore

@Suppress("LongParameterList", "TooManyFunctions")
@ContributesIntoMap(AppScope::class)
@ViewModelKey
class ToolsHubScreenViewModel(
    val connectionState: StateFlow<RadioConnectionState> =
        MutableStateFlow(RadioConnectionState.Disconnected.Idle),
    val isOffline: StateFlow<Boolean> = MutableStateFlow(false),
    val selectedTool: StateFlow<ToolSelection?> = MutableStateFlow(null),
    private val onSelectTool: (ToolSelection?) -> Unit = {},
    val toolsCliDeviceName: () -> String = { "" },
    val deviceLocation: () -> LatLng? = { null },
    val runTracePath: TracePathRunner? = null,
    val rxLogStore: RxLogStore? = null,
    val radioId: () -> Uuid? = { null },
    val toolsCliFetchContacts: (suspend () -> List<ContactDto>?)? = null,
    val toolsCliFetchChannels: (suspend () -> List<ChannelDto>?)? = null,
    val toolsCliRemote: (() -> ToolsCliRemoteBridge?)? = null,
    val toolsCliLocal: (() -> ToolsCliLocalBridge?)? = null,
    val toolsCliTerminalHost: ToolsCliTerminalHost = ToolsCliTerminalHost(),
    val claimCliInitialKeyboardFocus: () -> Boolean = { true },
    val discoveredNodeStore: () -> DiscoveredNodeStore? = { null },
    val contactService: () -> ContactService? = { null },
    val fetchNoiseFloorReading: (suspend () -> NoiseFloorReading?)? = null,
    val savedTracePathStore: SavedTracePathStore? = null,
    private val elevationServiceProvider: () -> ElevationService? = { null },
    val sendNodeDiscover: NodeDiscoverRunner? = null,
    val nodeDiscoveryWorkspace: NodeDiscoveryWorkspace? = null,
    val tracePathWorkspace: TracePathWorkspace? = null,
    val meshEvents: () -> Flow<DiscoverResponse>? = { null },
    val selfPublicKey: () -> ByteArray? = { null },
    val radioSnapshot: () -> RadioDeviceSnapshot? = { null },
    val recentHopsStore: RecentHopsStore? = null,
    val preferences: PreferencesStore? = null,
    val mapDisplayPreferences: MapDisplayPreferencesStore? = null,
    val locationService: LocationService? = null,
    val contactListInvalidations: Flow<Unit> = emptyFlow(),
    val contactStore: () -> ContactStore? = { contactService()?.store },
) : ViewModel() {
    @Suppress("LongParameterList")
    @Inject
    constructor(
        activeSession: ActiveSessionProvider,
        appState: AppSessionCoordinator,
        activePartition: ActivePartitionTracker,
        contactStore: ContactStore,
        conversationListStore: ConversationListStore,
        runtimeChannels: AppRuntimeChannels,
        radioActionsPort: RadioActionsPort,
        activeDeviceSettings: ActiveDeviceSettings,
        platformPorts: HostTransportCapabilities,
        clock: AppClock,
        navigationCoordinator: NavigationCoordinator,
        listInvalidationBus: ListInvalidationBus,
        discoveredNodeStore: DiscoveredNodeStore,
        preferences: PreferencesStore,
        recentHopsStore: RecentHopsStore,
        mapDisplayPreferences: MapDisplayPreferencesStore,
        nodePasswordStore: NodePasswordStore,
        rxLogStore: RxLogStore,
        savedTracePathStore: SavedTracePathStore,
        toolsCliTerminalHost: ToolsCliTerminalHost,
        tracePathWorkspace: TracePathWorkspace,
        nodeDiscoveryWorkspace: NodeDiscoveryWorkspace,
        elevationService: Lazy<ElevationService>,
        runTracePath: TracePathRunner,
    ) : this(
        connectionState = appState.connectionState,
        isOffline = platformPorts.isOfflineFlow,
        selectedTool = navigationCoordinator.selectedTool,
        onSelectTool = { tool -> navigationCoordinator.selectTool(tool) },
        toolsCliDeviceName = { runtimeChannels.localNodeName.value.orEmpty() },
        deviceLocation = {
            bestAvailableLocation(
                phoneLocation = platformPorts.locationService?.currentLocation?.value,
                nodeLocation = activeDeviceSettings.location
                    ?.takeIf { it.hasLocation }
                    ?.let { LatLng(it.latitude, it.longitude) },
            )
        },
        runTracePath = runTracePath,
        rxLogStore = rxLogStore,
        radioId = { activePartition.currentRadioId() },
        toolsCliFetchContacts = {
            val radio = activePartition.currentRadioId()
            loadContacts(contactStore, radio).takeIf { radio != null }
        },
        toolsCliFetchChannels = {
            val radio = activePartition.currentRadioId()
            if (radio == null) {
                null
            } else {
                loadToolsCliChannels {
                    activeSession.services?.channelService?.getChannels(radio)
                        ?: conversationListStore.fetchChannels(radio)
                }
            }
        },
        toolsCliRemote = toolsCliRemote@{
            val services = activeSession.services ?: return@toolsCliRemote null
            ServiceToolsCliRemoteBridge(
                radioIdProvider = { activeSession.radioId },
                remoteNodeService = services.remoteNodeService,
                nodeCliCoordinator = services.nodeCliCoordinator,
                passwordStore = nodePasswordStore,
            )
        },
        toolsCliLocal = radioActionsPort::buildToolsCliLocal,
        toolsCliTerminalHost = toolsCliTerminalHost,
        claimCliInitialKeyboardFocus = { navigationCoordinator.claimCliInitialKeyboardFocus() },
        discoveredNodeStore = { discoveredNodeStore },
        contactService = { activeSession.services?.contactService },
        fetchNoiseFloorReading = {
            activeSession.services?.fetchNoiseFloorReading(clock.nowEpochMillis())
        },
        savedTracePathStore = savedTracePathStore,
        elevationServiceProvider = { elevationService.value },
        sendNodeDiscover = { filter, prefixOnly ->
            val services = activeSession.services ?: throw CancellationException()
            services.sendNodeDiscoverRequest(filter = filter, prefixOnly = prefixOnly)
        },
        nodeDiscoveryWorkspace = nodeDiscoveryWorkspace,
        tracePathWorkspace = tracePathWorkspace,
        meshEvents = { activeSession.services?.discoverEvents },
        selfPublicKey = { runtimeChannels.selfPublicKeyBytes.value },
        radioSnapshot = { activeDeviceSettings.radio },
        recentHopsStore = recentHopsStore,
        preferences = preferences,
        mapDisplayPreferences = mapDisplayPreferences,
        locationService = platformPorts.locationService,
        contactListInvalidations = listInvalidationBus.invalidations,
        contactStore = { contactStore },
    )

    fun selectTool(tool: ToolSelection?) {
        onSelectTool(tool)
    }

    fun isRadioReady(): Boolean = connectionState.value.isReady

    fun isRadioConnected(): Boolean = connectionState.value.isConnected

    fun elevationService(): ElevationService? = elevationServiceProvider()
}

internal suspend fun <T> loadToolsCliChannels(load: suspend () -> List<T>?): List<T>? =
    runExceptionFallback({ emptyList() }, load)
