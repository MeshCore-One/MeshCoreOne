package one.meshcore.map.ui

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
import one.meshcore.backup.ContactDto
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.contactZeroHopPing
import one.meshcore.contact.ContactPingResult
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.contact.markHeard
import one.meshcore.di.AppClock
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.ListInvalidationBus
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.MapStyleSelection
import one.meshcore.map.OfflineMapPackRegistry
import one.meshcore.model.Uuid
import one.meshcore.navigation.MapFocusRequest
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.clearDroppedMapPin
import one.meshcore.navigation.clearPendingMapFocus
import one.meshcore.navigation.navigateToChat
import one.meshcore.navigation.setDroppedMapPin
import one.meshcore.prefs.PreferencesStore
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.ui.shellNodeFix

private const val KEY_SHOW_ADVANCED_FILTERS = "mapScreenShowAdvancedFilters"
private const val KEY_STYLE_SELECTION = "mapScreenStyleSelection"
private const val KEY_CAMERA_CENTER_LAT = "mapScreenCameraCenterLat"
private const val KEY_CAMERA_CENTER_LON = "mapScreenCameraCenterLon"
private const val KEY_CAMERA_SPAN_LAT = "mapScreenCameraSpanLat"
private const val KEY_CAMERA_SPAN_LON = "mapScreenCameraSpanLon"
private const val KEY_SELECTED_CONTACT_ID = "mapScreenSelectedContactId"
private const val KEY_SELECTED_CONTACT_IS_DETAIL = "mapScreenSelectedContactIsDetail"

@Suppress("LongParameterList", "TooManyFunctions")
class MapScreenViewModel(
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    val contactService: () -> ContactService? = { null },
    val radioId: () -> Uuid? = { null },
    val preferences: PreferencesStore,
    val connectionState: StateFlow<RadioConnectionState> = MutableStateFlow(RadioConnectionState.Ready("")),
    val isOffline: StateFlow<Boolean> = MutableStateFlow(false),
    val listInvalidations: Flow<Unit> = emptyFlow(),
    val pendingMapFocus: StateFlow<MapFocusRequest?> = MutableStateFlow(null),
    private val clearMapFocusHandler: () -> Unit = {},
    val droppedMapPin: StateFlow<MapFocusRequest?> = MutableStateFlow(null),
    private val setDroppedMapPinHandler: (Double, Double) -> Unit = { _, _ -> },
    private val clearDroppedMapPinHandler: () -> Unit = {},
    val discoveredNodeStore: () -> DiscoveredNodeStore? = { null },
    val mapDisplayPreferences: MapDisplayPreferencesStore? = null,
    val locationService: LocationService? = null,
    val nodeLocation: () -> LatLng? = { null },
    val hashSize: () -> Int? = { null },
    val selfPublicKey: () -> ByteArray? = { null },
    val nowEpochSeconds: () -> Long = { 0L },
    val maxContacts: () -> Int? = { null },
    private val zeroHopPingHandler: (suspend (ContactDto) -> ContactPingResult)? = null,
    val offlineMapPackRegistry: OfflineMapPackRegistry? = null,
    private val messageContactHandler: (ContactDto) -> Unit = {},
    val contactStore: () -> ContactStore? = { contactService()?.store },
) : ViewModel() {
    @Suppress("LongParameterList")
    @AssistedInject
    constructor(
        @Assisted savedStateHandle: SavedStateHandle,
        clock: AppClock,
        activePartition: ActivePartitionTracker,
        contactStore: ContactStore,
        activeSession: ActiveSessionProvider,
        appState: AppSessionCoordinator,
        runtimeChannels: AppRuntimeChannels,
        activeDeviceSettings: ActiveDeviceSettings,
        platformPorts: HostTransportCapabilities,
        navigationCoordinator: NavigationCoordinator,
        listInvalidationBus: ListInvalidationBus,
        discoveredNodeStore: DiscoveredNodeStore,
        preferences: PreferencesStore,
        mapDisplayPreferences: MapDisplayPreferencesStore,
        offlineMapPackRegistry: OfflineMapPackRegistry,
    ) : this(
        savedStateHandle = savedStateHandle,
        contactService = { activeSession.services?.contactService },
        radioId = { activePartition.currentRadioId() },
        preferences = preferences,
        connectionState = appState.connectionState,
        isOffline = platformPorts.isOfflineFlow,
        listInvalidations = listInvalidationBus.contactInvalidations,
        pendingMapFocus = navigationCoordinator.pendingMapFocus,
        clearMapFocusHandler = navigationCoordinator::clearPendingMapFocus,
        droppedMapPin = navigationCoordinator.droppedMapPin,
        setDroppedMapPinHandler = navigationCoordinator::setDroppedMapPin,
        clearDroppedMapPinHandler = navigationCoordinator::clearDroppedMapPin,
        discoveredNodeStore = { discoveredNodeStore },
        mapDisplayPreferences = mapDisplayPreferences,
        locationService = platformPorts.locationService,
        nodeLocation = { shellNodeFix(activeDeviceSettings.location) },
        hashSize = { activeDeviceSettings.routingHopBytes() },
        selfPublicKey = { runtimeChannels.selfPublicKeyBytes.value },
        nowEpochSeconds = { clock.nowEpochSeconds().toLong() },
        maxContacts = { runtimeChannels.maxContactsCap.value },
        zeroHopPingHandler = ping@{ contact ->
            val services = activeSession.services ?: return@ping ContactPingResult.NoResponse
            contactZeroHopPing(
                contact = contact,
                services = services,
                traceHashWidth = activeDeviceSettings.traceHashWidth(),
                nowMs = clock::nowEpochMillis,
                onHeard = {
                    services.activeRadioId?.let { radioId ->
                        services.contactService.markHeard(radioId, contact.publicKey)
                    }
                },
            )
        },
        offlineMapPackRegistry = offlineMapPackRegistry,
        messageContactHandler = { contact -> navigationCoordinator.navigateToChat(contact.id) },
        contactStore = { contactStore },
    )

    internal val state = MapScreenState().also { mapState ->
        mapState.showAdvancedFilters = savedStateHandle.get<Boolean>(KEY_SHOW_ADVANCED_FILTERS) ?: false
        savedStateHandle.get<String>(KEY_STYLE_SELECTION)
            ?.let(MapStyleSelection::fromRaw)
            ?.let {
                mapState.mapStyle = it
                mapState.hasRestoredStyle = true
            }
        savedCameraRegion()?.let { savedRegion ->
            mapState.initialCamera = savedRegion
            mapState.viewportRegion = savedRegion
        }
        val selectedContactId = savedStateHandle.get<String>(KEY_SELECTED_CONTACT_ID)
        if (selectedContactId != null) {
            val isDetail = savedStateHandle.get<Boolean>(KEY_SELECTED_CONTACT_IS_DETAIL) ?: false
            mapState.pendingRestoredContactSelection = selectedContactId to isDetail
        }
    }

    internal val uiState: StateFlow<MapUiState> get() = state.uiState

    val supportsZeroHopPing: Boolean get() = zeroHopPingHandler != null
    val isRadioConnected: Boolean get() = connectionState.value.isConnected

    fun clearMapFocus() = clearMapFocusHandler()

    fun setDroppedMapPin(latitude: Double, longitude: Double) = setDroppedMapPinHandler(latitude, longitude)

    fun clearDroppedMapPin() = clearDroppedMapPinHandler()

    fun messageContact(contact: ContactDto) = messageContactHandler(contact)

    suspend fun zeroHopPing(contact: ContactDto): ContactPingResult =
        zeroHopPingHandler?.invoke(contact) ?: ContactPingResult.NoResponse

    fun persistScalarState() {
        savedStateHandle[KEY_SHOW_ADVANCED_FILTERS] = state.showAdvancedFilters
        savedStateHandle[KEY_STYLE_SELECTION] = state.mapStyle.rawValue
        val region = state.viewportRegion
        if (region != null) {
            savedStateHandle[KEY_CAMERA_CENTER_LAT] = region.center.latitude
            savedStateHandle[KEY_CAMERA_CENTER_LON] = region.center.longitude
            savedStateHandle[KEY_CAMERA_SPAN_LAT] = region.spanLatDeg
            savedStateHandle[KEY_CAMERA_SPAN_LON] = region.spanLonDeg
        }
        when (val selected = state.selection) {
            is MapSelection.ContactCallout -> {
                savedStateHandle[KEY_SELECTED_CONTACT_ID] = selected.contact.id.value
                savedStateHandle[KEY_SELECTED_CONTACT_IS_DETAIL] = false
            }
            is MapSelection.ContactDetail -> {
                savedStateHandle[KEY_SELECTED_CONTACT_ID] = selected.contact.id.value
                savedStateHandle[KEY_SELECTED_CONTACT_IS_DETAIL] = true
            }
            else -> if (state.pendingRestoredContactSelection == null) {
                savedStateHandle.remove<String>(KEY_SELECTED_CONTACT_ID)
                savedStateHandle.remove<Boolean>(KEY_SELECTED_CONTACT_IS_DETAIL)
            }
        }
    }

    private fun savedCameraRegion(): MapCameraRegion? {
        val lat = savedStateHandle.get<Double>(KEY_CAMERA_CENTER_LAT) ?: return null
        val lon = savedStateHandle.get<Double>(KEY_CAMERA_CENTER_LON) ?: return null
        val latSpan = savedStateHandle.get<Double>(KEY_CAMERA_SPAN_LAT) ?: return null
        val lonSpan = savedStateHandle.get<Double>(KEY_CAMERA_SPAN_LON) ?: return null
        return MapCameraRegion(
            center = LatLng(latitude = lat, longitude = lon),
            spanLatDeg = latSpan,
            spanLonDeg = lonSpan,
        )
    }

    @AssistedFactory
    @ViewModelAssistedFactoryKey(MapScreenViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): MapScreenViewModel = create(extras.createSavedStateHandle())

        fun create(@Assisted savedStateHandle: SavedStateHandle): MapScreenViewModel
    }
}
