@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package one.meshcore.map.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalFloatingToolbar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.contact.AddContactError
import one.meshcore.contact.ContactService
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.addOrUpdateContact
import one.meshcore.contact.toContactFrame
import one.meshcore.contact.ui.message
import one.meshcore.contact.ui.rememberContactServiceErrorText
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationAuthorizationStatus
import one.meshcore.map.LocationService
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapCameraStore
import one.meshcore.map.MapCameraTarget
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.MapFilterHost
import one.meshcore.map.MapFilterState
import one.meshcore.map.MapLoadError
import one.meshcore.map.MapPoint
import one.meshcore.map.MapStyleDisabledReason
import one.meshcore.map.MapStyleSelection
import one.meshcore.map.bestAvailableLocation
import one.meshcore.map.centerAllFit
import one.meshcore.map.hasPinsForCenterAll
import one.meshcore.map.isAuthorized
import one.meshcore.map.mapAddDiscoveredWriteService
import one.meshcore.map.runDiscoveredNodeAdd
import one.meshcore.map.validatedBounds
import one.meshcore.model.Uuid
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.runExceptionFallback
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.AnnounceOnAppear
import one.meshcore.ui.AppRootTopBar
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons

internal const val MAP_LOADING_SCRIM_ALPHA = 0.1f

internal fun mapContactsLoadingScrim(scrim: Color) = scrim.copy(alpha = MAP_LOADING_SCRIM_ALPHA)

internal fun mapContactsLoadShowsChrome(userInitiated: Boolean, hasCompletedInitialLoad: Boolean): Boolean =
    userInitiated || !hasCompletedInitialLoad

internal fun MapScreenState.clearContactsWhenSourceMissing() {
    contactsById = emptyMap()
    contactsLoadChrome = false
    loadError = null
    hasCompletedInitialContactLoad = false
}

@Composable
fun MapScreen(
    onShowTelemetry: (ContactDto) -> Unit = {},
    onManagement: (ContactDto) -> Unit = {},
    onJoinRoom: (ContactDto) -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: MapScreenViewModel = assistedMetroViewModel(),
) {
    val state = viewModel.state
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val contactErrorText = rememberContactServiceErrorText()
    MapScreenEffects(
        uiState = uiState,
        state = state,
        viewModel = viewModel,
        contactErrorText = contactErrorText,
    )
    MapScreenDialogs(uiState = uiState, state = state)
    MapScreenScaffold(
        uiState = uiState,
        state = state,
        scope = scope,
        modifier = modifier,
        viewModel = viewModel,
    )
    MapScreenCallouts(
        uiState = uiState,
        state = state,
        scope = scope,
        viewModel = viewModel,
        onShowTelemetry = onShowTelemetry,
        onManagement = onManagement,
        onJoinRoom = onJoinRoom,
        contactErrorText = contactErrorText,
        addInputs = MapDiscoveredAddInputs(
            contactService = viewModel.contactService,
            isRadioConnected = { viewModel.isRadioConnected },
            nowEpochSeconds = viewModel.nowEpochSeconds,
            maxContacts = viewModel.maxContacts,
            contactErrorText = contactErrorText,
        ),
    )
}

@Composable
internal fun MapScreenDialogs(uiState: MapUiState, state: MapScreenState) {
    val visibility = LocalMapTabVisibility.current
    if (!visibility.visible) return
    val addErrorText = uiState.addError?.message()
    if (addErrorText != null) {
        AcknowledgedAlertDialog(
            title = stringResource(R.string.contacts_common_error),
            message = addErrorText,
            confirmLabel = stringResource(R.string.contacts_common_ok),
            onDismiss = { visibility.ifVisible { state.addError = null } },
        )
    }
    uiState.loadError?.let { error ->
        ThreadErrorDialog(
            message = error.mapLoadMessage(),
            onDismiss = { visibility.ifVisible { state.loadError = null } },
        )
    }
}

@Composable
private fun MapLoadError.mapLoadMessage(): String = when (this) {
    MapLoadError.NotConnected -> stringResource(R.string.contacts_add_error_not_connected)
    is MapLoadError.ServiceMessage -> message
}

@Immutable
internal data class MapUiState(
    val contactsById: Map<String, ContactDto> = emptyMap(),
    val contactReloadKey: Int = 0,
    val userInitiatedContactReload: Boolean = false,
    val hasCompletedInitialContactLoad: Boolean = false,
    val contactsLoadChrome: Boolean = false,
    val selection: MapSelection? = null,
    val addingDiscoveredId: Uuid? = null,
    val addError: AddContactError? = null,
    val loadError: MapLoadError? = null,
    val mapFilter: MapFilterState = MapFilterState(),
    val showAdvancedFilters: Boolean = false,
    val isStyleLoading: Boolean = false,
    val isCenteredOnUser: Boolean = false,
    val mapStyle: MapStyleSelection = MapStyleSelection.STANDARD,
    val initialCamera: MapCameraRegion? = null,
    val viewportRegion: MapCameraRegion? = null,
    val cameraTarget: MapCameraTarget = MapCameraTarget(),
    val prefsLoaded: Boolean = false,
    val hasRestoredStyle: Boolean = false,
    val pendingRestoredContactSelection: Pair<String, Boolean>? = null,
    val outlierNotice: MapOutlierNotice? = null,
)

@Suppress("TooManyFunctions")
internal class MapScreenState(initial: MapUiState = MapUiState()) {
    private val mutableUiState = MutableStateFlow(initial)
    val uiState: StateFlow<MapUiState> = mutableUiState.asStateFlow()

    var contactsById: Map<String, ContactDto>
        get() = mutableUiState.value.contactsById
        set(value) = mutableUiState.update { it.copy(contactsById = value) }

    var contactReloadKey: Int
        get() = mutableUiState.value.contactReloadKey
        set(value) = mutableUiState.update { it.copy(contactReloadKey = value) }

    var userInitiatedContactReload: Boolean
        get() = mutableUiState.value.userInitiatedContactReload
        set(value) = mutableUiState.update { it.copy(userInitiatedContactReload = value) }

    var hasCompletedInitialContactLoad: Boolean
        get() = mutableUiState.value.hasCompletedInitialContactLoad
        set(value) = mutableUiState.update { it.copy(hasCompletedInitialContactLoad = value) }

    var contactsLoadChrome: Boolean
        get() = mutableUiState.value.contactsLoadChrome
        set(value) = mutableUiState.update { it.copy(contactsLoadChrome = value) }

    var selection: MapSelection?
        get() = mutableUiState.value.selection
        set(value) = mutableUiState.update { it.copy(selection = value) }

    var addingDiscoveredId: Uuid?
        get() = mutableUiState.value.addingDiscoveredId
        set(value) = mutableUiState.update { it.copy(addingDiscoveredId = value) }

    var addError: AddContactError?
        get() = mutableUiState.value.addError
        set(value) = mutableUiState.update { it.copy(addError = value) }

    var loadError: MapLoadError?
        get() = mutableUiState.value.loadError
        set(value) = mutableUiState.update { it.copy(loadError = value) }

    var mapFilter: MapFilterState
        get() = mutableUiState.value.mapFilter
        set(value) = mutableUiState.update { it.copy(mapFilter = value) }

    var showAdvancedFilters: Boolean
        get() = mutableUiState.value.showAdvancedFilters
        set(value) = mutableUiState.update { it.copy(showAdvancedFilters = value) }

    var isStyleLoading: Boolean
        get() = mutableUiState.value.isStyleLoading
        set(value) = mutableUiState.update { it.copy(isStyleLoading = value) }

    var isCenteredOnUser: Boolean
        get() = mutableUiState.value.isCenteredOnUser
        set(value) = mutableUiState.update { it.copy(isCenteredOnUser = value) }

    var mapStyle: MapStyleSelection
        get() = mutableUiState.value.mapStyle
        set(value) = mutableUiState.update { it.copy(mapStyle = value) }

    var initialCamera: MapCameraRegion?
        get() = mutableUiState.value.initialCamera
        set(value) = mutableUiState.update { it.copy(initialCamera = value) }

    var viewportRegion: MapCameraRegion?
        get() = mutableUiState.value.viewportRegion
        set(value) = mutableUiState.update { it.copy(viewportRegion = value) }

    // Versioned, not cleared: the same region requested twice must reframe twice, so "Center all" after
    // panning back still works.
    var cameraTarget: MapCameraTarget
        get() = mutableUiState.value.cameraTarget
        set(value) = mutableUiState.update { it.copy(cameraTarget = value) }

    var prefsLoaded: Boolean
        get() = mutableUiState.value.prefsLoaded
        set(value) = mutableUiState.update { it.copy(prefsLoaded = value) }

    var hasRestoredStyle: Boolean
        get() = mutableUiState.value.hasRestoredStyle
        set(value) = mutableUiState.update { it.copy(hasRestoredStyle = value) }

    var pendingRestoredContactSelection: Pair<String, Boolean>?
        get() = mutableUiState.value.pendingRestoredContactSelection
        set(value) = mutableUiState.update { it.copy(pendingRestoredContactSelection = value) }

    var outlierNotice: MapOutlierNotice?
        get() = mutableUiState.value.outlierNotice
        set(value) = mutableUiState.update { it.copy(outlierNotice = value) }

    fun dismissSelection(expected: MapSelection) {
        if (selection == expected) selection = null
    }
}

@Immutable
internal sealed interface MapSelection {
    data class ContactCallout(val contact: ContactDto) : MapSelection
    data class ContactDetail(val contact: ContactDto) : MapSelection

    @Immutable
    data class DiscoveredCallout(val node: DiscoveredNodeRecord) : MapSelection

    @Immutable
    data class DiscoveredDetail(val node: DiscoveredNodeRecord) : MapSelection

    data object DroppedPin : MapSelection
}

internal class MapLocateInputs(
    val service: LocationService?,
    val userLocation: () -> LatLng?,
    val nodeLocation: () -> LatLng?,
)

internal class MapDiscoveredAddInputs(
    val contactService: () -> ContactService?,
    val isRadioConnected: () -> Boolean,
    val nowEpochSeconds: () -> Long,
    val maxContacts: () -> Int?,
    val contactErrorText: (Throwable) -> String,
)

internal enum class MapDisplayToggle {
    LABELS,
    GRID,
    CLUSTERING,
    NORTH_LOCK,
}

internal fun CoroutineScope.persistMapCamera(preferences: PreferencesStore, region: MapCameraRegion) {
    launch {
        preferences.putString(PersistenceKeys.MAP_CAMERA_REGION, MapCameraStore.encode(region))
    }
}

internal fun MapScreenState.frameOn(center: LatLng, scope: CoroutineScope, preferences: PreferencesStore) {
    outlierNotice = null
    val region = focusCameraRegion(center)
    cameraTarget = cameraTarget.requesting(region)
    viewportRegion = region
    isCenteredOnUser = true
    scope.persistMapCamera(preferences, region)
}

internal fun MapScreenState.locateOnUser(
    scope: CoroutineScope,
    preferences: PreferencesStore,
    inputs: MapLocateInputs,
): () -> Unit = locate@{
    val known = bestAvailableLocation(inputs.userLocation(), inputs.nodeLocation())
    if (known != null) {
        frameOn(known, scope, preferences)
        return@locate
    }
    val service = inputs.service ?: return@locate
    scope.launch {
        val fix = runExceptionFallback({ null }) {
            service.requestCurrentLocation()
        }
        val center = bestAvailableLocation(fix, inputs.nodeLocation()) ?: return@launch
        frameOn(center, scope, preferences)
    }
}

internal fun MapScreenState.addDiscovered(
    scope: CoroutineScope,
    inputs: MapDiscoveredAddInputs,
): (DiscoveredNodeRecord) -> Unit = add@{ node ->
    val service = mapAddDiscoveredWriteService(inputs.contactService(), inputs.isRadioConnected())
    if (addingDiscoveredId != null) return@add
    if (service == null) {
        addError = AddContactError.NotConnected
        return@add
    }
    addingDiscoveredId = node.id
    scope.launch {
        try {
            runDiscoveredNodeAdd(
                maxContacts = inputs.maxContacts,
                errorText = inputs.contactErrorText,
                onError = { addError = it },
            ) {
                service.addOrUpdateContact(node.radioID, node.toContactFrame(inputs.nowEpochSeconds()))
                when (selection) {
                    is MapSelection.DiscoveredCallout, is MapSelection.DiscoveredDetail -> selection = null
                    else -> Unit
                }
                contactReloadKey++
            }
        } finally {
            addingDiscoveredId = null
        }
    }
}

internal fun MapScreenState.onMapPointClick(
    id: String,
    visibleContactsById: Map<String, ContactDto>,
    discoveredById: Map<String, DiscoveredNodeRecord>,
) {
    selection = when {
        id == FOCUSED_PIN_ID -> MapSelection.DroppedPin
        visibleContactsById[id] != null -> MapSelection.ContactCallout(visibleContactsById.getValue(id))
        discoveredById[id] != null -> MapSelection.DiscoveredCallout(discoveredById.getValue(id))
        else -> selection
    }
}

internal fun MapScreenState.dismissMapCallouts() {
    selection = null
}

internal fun MapScreenState.dropMapPin(coordinate: LatLng, onSetDroppedMapPin: (Double, Double) -> Unit) {
    onSetDroppedMapPin(coordinate.latitude, coordinate.longitude)
    selection = MapSelection.DroppedPin
}

internal fun MapScreenState.onMapStyleSelected(
    style: MapStyleSelection,
    mapDisplayPreferences: MapDisplayPreferencesStore?,
    scope: CoroutineScope,
    preferences: PreferencesStore,
) {
    mapStyle = style
    mapDisplayPreferences?.setMapStyle(style)
    if (mapDisplayPreferences == null) {
        scope.launch {
            preferences.putString(PersistenceKeys.MAP_STYLE_SELECTION, style.rawValue)
        }
    }
}

internal fun toggleMapDisplay(preferences: MapDisplayPreferencesStore?, toggle: MapDisplayToggle, enabled: Boolean) {
    val store = preferences ?: return
    when (toggle) {
        MapDisplayToggle.LABELS -> store.setMapShowLabels(enabled)
        MapDisplayToggle.GRID -> store.setMapShowGrid(enabled)
        MapDisplayToggle.CLUSTERING -> store.setMapClusteringEnabled(enabled)
        MapDisplayToggle.NORTH_LOCK -> store.setMapNorthLocked(enabled)
    }
}

internal fun MapScreenState.centerAll(
    contactPoints: List<MapPoint>,
    discoveredPoints: List<MapPoint>,
    scope: CoroutineScope,
    preferences: PreferencesStore,
    radioLocation: LatLng? = null,
) {
    val fit = centerAllFit(contactPoints, discoveredPoints, radioLocation)
    if (fit != null) {
        cameraTarget = cameraTarget.requesting(fit.region)
        viewportRegion = fit.region
        outlierNotice = MapOutlierNotice.fromFit(fit)
        scope.persistMapCamera(preferences, fit.region)
    }
}

internal fun MapScreenState.showAllFromOutlierNotice(
    fullRegion: MapCameraRegion,
    scope: CoroutineScope,
    preferences: PreferencesStore,
) {
    outlierNotice = null
    cameraTarget = cameraTarget.requesting(fullRegion)
    viewportRegion = fullRegion
    scope.persistMapCamera(preferences, fullRegion)
}

private val MAP_FAB_INSET = 16.dp

@Composable
private fun <Owner, T> collectedFrom(owner: Owner?, default: T, select: (Owner) -> StateFlow<T>): State<T> {
    val flow = if (owner == null) null else select(owner)
    val source = remember(flow, default) { flow ?: MutableStateFlow(default) }
    return source.collectAsStateWithLifecycle()
}

@Composable
private fun mapStyleDisabledHints(
    reasons: Map<MapStyleSelection, MapStyleDisabledReason?>,
): Map<MapStyleSelection, String?> {
    val requiresNetwork = stringResource(R.string.map_style_requires_network)
    val noCoverage = stringResource(R.string.map_style_no_offline_coverage)
    return reasons.mapValues { (_, reason) ->
        mapStyleDisabledHint(reason, requiresNetwork, noCoverage)
    }
}

@Composable
internal fun MapCanvas(
    uiState: MapUiState,
    state: MapScreenState,
    scope: CoroutineScope,
    contentPadding: PaddingValues,
    viewModel: MapScreenViewModel,
) {
    val preferences = viewModel.preferences
    val mapDisplayPreferences = viewModel.mapDisplayPreferences
    val locationService = viewModel.locationService
    val nodeLocation = viewModel.nodeLocation
    val discoveredNodeStore = viewModel.discoveredNodeStore
    val radioId = viewModel.radioId
    val offlineMapPackRegistry = viewModel.offlineMapPackRegistry
    val offline by viewModel.isOffline.collectAsStateWithLifecycle()
    val isOffline: () -> Boolean = { offline }
    val droppedMapPin = viewModel.droppedMapPin
    val onSetDroppedMapPin = viewModel::setDroppedMapPin
    val showLabels = collectedFrom(
        mapDisplayPreferences,
        PersistenceKeys.DEFAULT_MAP_SHOW_LABELS,
    ) { it.mapShowLabels }.value
    val showGrid = collectedFrom(
        mapDisplayPreferences,
        PersistenceKeys.DEFAULT_MAP_SHOW_GRID,
    ) { it.mapShowGrid }.value
    val clusteringEnabled = collectedFrom(
        mapDisplayPreferences,
        PersistenceKeys.DEFAULT_MAP_CLUSTERING_ENABLED,
    ) { it.mapClusteringEnabled }.value
    val northLocked = collectedFrom(
        mapDisplayPreferences,
        PersistenceKeys.DEFAULT_MAP_NORTH_LOCKED,
    ) { it.mapNorthLocked }.value
    val mapColorScheme = collectedFrom(
        mapDisplayPreferences,
        AppColorSchemePreference.SYSTEM,
    ) { it.mapColorScheme }.value
    val mapChrome = MapDisplayChrome(
        style = uiState.mapStyle,
        showLabels = showLabels,
        showGrid = showGrid,
        clusteringEnabled = clusteringEnabled,
        northLocked = northLocked,
        colorScheme = mapColorScheme,
        setStyle = { style ->
            state.onMapStyleSelected(style, mapDisplayPreferences, scope, preferences)
        },
        toggleLabels = { toggleMapDisplay(mapDisplayPreferences, MapDisplayToggle.LABELS, !showLabels) },
        toggleGrid = { toggleMapDisplay(mapDisplayPreferences, MapDisplayToggle.GRID, !showGrid) },
        toggleClustering = {
            toggleMapDisplay(mapDisplayPreferences, MapDisplayToggle.CLUSTERING, !clusteringEnabled)
        },
        toggleNorthLock = {
            toggleMapDisplay(mapDisplayPreferences, MapDisplayToggle.NORTH_LOCK, !northLocked)
        },
    )
    val userLocation = collectedFrom<LocationService, LatLng?>(locationService, null) { it.currentLocation }.value
    val locationAuthorization = collectedFrom(
        locationService,
        LocationAuthorizationStatus.NOT_DETERMINED,
    ) { it.authorizationStatus }.value
    val activeRadio = radioId()
    val discoveredStore = discoveredNodeStore()
    val discoveredFlow = remember(discoveredStore, activeRadio) {
        if (discoveredStore == null || activeRadio == null) {
            flowOf(emptyList())
        } else {
            discoveredStore.observeByRadio(activeRadio)
        }
    }
    val discoveredSnapshot by discoveredFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val offlinePacks = collectedFrom(
        offlineMapPackRegistry,
        emptyList<one.meshcore.map.OfflineMapPack>(),
    ) { it.sortedPacks }.value
    val contactsById = uiState.contactsById
    val mapFilter = uiState.mapFilter
    val now by rememberMapFilterTime(mapFilter.lastHeard, viewModel.nowEpochSeconds)
    val droppedPinRequest by droppedMapPin.collectAsStateWithLifecycle()
    val droppedPin = focusedMapPin(droppedPinRequest)
    val loaded = remember(discoveredSnapshot, activeRadio, contactsById, mapFilter, now, droppedPin) {
        mapLoadPins(
            contacts = contactsById.values,
            discoveredSnapshot = discoveredSnapshot,
            activeRadio = activeRadio,
            mapFilter = mapFilter,
            now = now,
            droppedPin = droppedPin,
        )
    }
    val discoveredForRadio = loaded.discovered
    val discoveredById = remember(discoveredForRadio) { discoveredForRadio.associateBy { it.id.value } }
    val visibleContacts = loaded.visibleContacts
    val contactPoints = loaded.contactPoints
    val visibleContactsById = remember(contactPoints, visibleContacts) {
        visibleContactsByPointId(visibleContacts, contactPoints)
    }
    LaunchedEffect(visibleContactsById, discoveredById, uiState.hasCompletedInitialContactLoad) {
        if (!uiState.hasCompletedInitialContactLoad) return@LaunchedEffect
        val pendingSelection = uiState.pendingRestoredContactSelection
        if (uiState.selection == null && pendingSelection != null) {
            state.pendingRestoredContactSelection = null
            val (contactId, isDetail) = pendingSelection
            val restoredContact = visibleContactsById[contactId]
            if (restoredContact != null) {
                state.selection = if (isDetail) {
                    MapSelection.ContactDetail(restoredContact)
                } else {
                    MapSelection.ContactCallout(restoredContact)
                }
            } else {
                viewModel.persistScalarState()
            }
            return@LaunchedEffect
        }
        state.selection = when (val selected = uiState.selection) {
            is MapSelection.ContactCallout -> visibleContactsById[selected.contact.id.value]?.let {
                selected.copy(contact = it)
            }
            is MapSelection.ContactDetail -> visibleContactsById[selected.contact.id.value]?.let {
                selected.copy(contact = it)
            }
            is MapSelection.DiscoveredCallout -> discoveredById[selected.node.id.value]?.let {
                selected.copy(node = it)
            }
            is MapSelection.DiscoveredDetail -> discoveredById[selected.node.id.value]?.let {
                selected.copy(node = it)
            }
            MapSelection.DroppedPin, null -> selected
        }
    }
    val discoveredPoints = loaded.discoveredPoints
    LaunchedEffect(contactPoints, discoveredPoints, uiState.initialCamera) {
        state.frameContactsWhenNothingSaved(contactPoints, discoveredPoints, nodeLocation())
    }
    DisposableEffect(state) {
        onDispose { state.outlierNotice = null }
    }
    val points = loaded.points
    val isNetworkAvailable = !isOffline()
    val viewportRegion = uiState.viewportRegion
    val disabledReasons = remember(isNetworkAvailable, offlinePacks, viewportRegion) {
        mapStyleDisabledReasons(isNetworkAvailable, offlineMapPackRegistry, viewportRegion?.validatedBounds())
    }
    val disabledReasonHints = mapStyleDisabledHints(disabledReasons)
    Box(
        Modifier
            .fillMaxSize()
            .padding(contentPadding),
    ) {
        if (uiState.prefsLoaded) {
            MapLibreHost(
                points = points,
                style = mapChrome.style,
                initialCamera = uiState.initialCamera,
                cameraTarget = uiState.cameraTarget.region,
                cameraTargetVersion = uiState.cameraTarget.version,
                colorSchemePreference = mapChrome.colorScheme,
                isOffline = !isNetworkAvailable,
                showLabels = mapChrome.showLabels,
                showsGrid = mapChrome.showGrid,
                clusteringEnabled = mapChrome.clusteringEnabled,
                northLocked = mapChrome.northLocked,
                showsUserLocation = locationAuthorization.isAuthorized,
                showsScale = true,
                onStyleLoadingChange = { state.isStyleLoading = it },
                onCameraIdle = { region ->
                    state.isCenteredOnUser = false
                    state.outlierNotice = null
                    state.viewportRegion = region
                    scope.persistMapCamera(preferences, region)
                },
                onPointClick = { id -> state.onMapPointClick(id, visibleContactsById, discoveredById) },
                onMapClick = { state.dismissMapCallouts() },
                onMapLongPress = { coordinate -> state.dropMapPin(coordinate, onSetDroppedMapPin) },
                modifier = Modifier.fillMaxSize(),
            )
            Column(Modifier.align(Alignment.TopStart).padding(MAP_FAB_INSET)) {
                MapOfflineBadge(isOffline())
                MapActiveFiltersBar(
                    filter = mapFilter,
                    onChange = { state.updateMapFilter(it, preferences, scope) },
                    onEdit = { state.showAdvancedFilters = true },
                )
            }
            MapOutlierExclusionPill(
                notice = uiState.outlierNotice,
                onShowAll = { fullRegion -> state.showAllFromOutlierNotice(fullRegion, scope, preferences) },
                onDismiss = { state.outlierNotice = null },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(MAP_FAB_INSET),
            )
            MapStyleOrContactsOverlay(uiState.isStyleLoading, uiState.contactsLoadChrome)
            MapCanvasControls(
                uiState = uiState,
                state = state,
                scope = scope,
                preferences = preferences,
                mapChrome = mapChrome,
                locationService = locationService,
                nodeLocation = nodeLocation,
                userLocation = userLocation,
                disabledReasons = disabledReasons,
                disabledReasonHints = disabledReasonHints,
                contactPoints = contactPoints,
                discoveredPoints = discoveredPoints,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(MAP_FAB_INSET),
            )
        }
        if (uiState.showAdvancedFilters) {
            MapAdvancedFiltersSheet(
                filter = mapFilter,
                onChange = { state.updateMapFilter(it, preferences, scope) },
                onDismiss = { state.showAdvancedFilters = false },
            )
        }
    }
}

private val MAP_REFRESH_SPINNER_SIZE = 24.dp
private val MAP_REFRESH_SPINNER_STROKE = 2.dp

@Composable
private fun MapRefreshAction(uiState: MapUiState, state: MapScreenState) {
    Box(contentAlignment = Alignment.Center) {
        AppIconButton(
            icon = AppIcons.Refresh,
            contentDescription = stringResource(R.string.map_controls_refresh),
            onClick = {
                state.userInitiatedContactReload = true
                state.contactReloadKey++
            },
            enabled = !uiState.contactsLoadChrome,
            modifier = Modifier.alpha(if (uiState.contactsLoadChrome) 0f else 1f),
        )
        if (uiState.contactsLoadChrome) {
            CircularProgressIndicator(
                modifier = Modifier.size(MAP_REFRESH_SPINNER_SIZE),
                strokeWidth = MAP_REFRESH_SPINNER_STROKE,
            )
        }
    }
}

@Composable
internal fun MapScreenScaffold(
    uiState: MapUiState,
    state: MapScreenState,
    scope: CoroutineScope,
    modifier: Modifier,
    viewModel: MapScreenViewModel,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            AppRootTopBar(
                title = stringResource(R.string.localizable_tabs_map),
                actions = { MapRefreshAction(uiState = uiState, state = state) },
            )
        },
    ) { padding ->
        MapCanvas(
            uiState = uiState,
            state = state,
            scope = scope,
            contentPadding = padding,
            viewModel = viewModel,
        )
    }
}

private val MAP_LOADING_OVERLAY_PADDING = 16.dp
private val MAP_FAB_GAP = 8.dp

@Composable
internal fun MapOfflineBadge(isOffline: Boolean) {
    if (!isOffline) return
    val offlineLabel = stringResource(R.string.map_offline_badge_label)
    AnnounceOnAppear(announce = true, message = offlineLabel)
    Text(
        text = offlineLabel,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier
            .padding(12.dp)
            .clip(MaterialTheme.shapes.extraSmall)
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

@Composable
private fun MapContactsLoadingOverlay() {
    Box(
        Modifier
            .fillMaxSize()
            .background(mapContactsLoadingScrim(MaterialTheme.colorScheme.scrim)),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surface)
                .padding(MAP_LOADING_OVERLAY_PADDING),
        ) {
            CircularProgressIndicator()
        }
    }
}

@Composable
internal fun MapStyleOrContactsOverlay(isStyleLoading: Boolean, contactsLoadChrome: Boolean) {
    if (isStyleLoading || contactsLoadChrome) MapContactsLoadingOverlay()
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MapFloatingControls(
    mapChrome: MapDisplayChrome,
    styleDisabled: (MapStyleSelection) -> Boolean,
    styleDisabledReason: (MapStyleSelection) -> String?,
    showLocate: Boolean,
    isCenteredOnUser: Boolean,
    onLocate: () -> Unit,
    showCenterAll: Boolean,
    onCenterAll: () -> Unit,
    filter: MapFilterState,
    onFilterChange: (MapFilterState) -> Unit,
    onAdvancedFilters: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val secondaryContainer = MaterialTheme.colorScheme.surfaceContainerHigh
    val secondaryContent = MaterialTheme.colorScheme.onSurface
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(MAP_FAB_GAP),
        horizontalAlignment = Alignment.End,
    ) {
        if (showLocate) {
            SmallFloatingActionButton(
                onClick = onLocate,
                containerColor = if (isCenteredOnUser) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    secondaryContainer
                },
                contentColor = if (isCenteredOnUser) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    secondaryContent
                },
            ) {
                Icon(
                    painter = painterResource(AppIcons.MyLocation),
                    contentDescription = stringResource(R.string.map_controls_center_on_my_location),
                )
            }
        }
        VerticalFloatingToolbar(
            expanded = true,
            colors = FloatingToolbarDefaults.standardFloatingToolbarColors(
                toolbarContainerColor = secondaryContainer,
            ),
        ) {
            MapFilterButton(
                host = MapFilterHost.MAIN_MAP,
                filter = filter,
                onFilterChange = onFilterChange,
                onAdvancedFilters = onAdvancedFilters,
                asToolbarAction = true,
            )
            if (showCenterAll) {
                IconButton(onClick = onCenterAll) {
                    Icon(
                        painter = painterResource(AppIcons.LocationOn),
                        contentDescription = stringResource(R.string.map_controls_center_all),
                    )
                }
            }
            MapOptionsMenu(
                chrome = mapChrome,
                styleDisabled = styleDisabled,
                styleDisabledReason = styleDisabledReason,
                asToolbarAction = true,
            )
        }
    }
}

@Composable
internal fun MapCanvasControls(
    uiState: MapUiState,
    state: MapScreenState,
    scope: CoroutineScope,
    preferences: PreferencesStore,
    mapChrome: MapDisplayChrome,
    locationService: LocationService?,
    nodeLocation: () -> LatLng?,
    userLocation: LatLng?,
    disabledReasons: Map<MapStyleSelection, MapStyleDisabledReason?>,
    disabledReasonHints: Map<MapStyleSelection, String?>,
    contactPoints: List<MapPoint>,
    discoveredPoints: List<MapPoint>,
    modifier: Modifier = Modifier,
) {
    MapFloatingControls(
        mapChrome = mapChrome,
        styleDisabled = { disabledReasons[it] != null },
        styleDisabledReason = { disabledReasonHints[it] },
        showLocate = locationService != null,
        isCenteredOnUser = uiState.isCenteredOnUser,
        onLocate = state.locateOnUser(
            scope = scope,
            preferences = preferences,
            inputs = MapLocateInputs(
                service = locationService,
                userLocation = { userLocation },
                nodeLocation = nodeLocation,
            ),
        ),
        filter = uiState.mapFilter,
        onFilterChange = { next ->
            state.updateMapFilter(next, preferences, scope)
        },
        onAdvancedFilters = { state.showAdvancedFilters = true },
        showCenterAll = hasPinsForCenterAll(contactPoints, discoveredPoints),
        onCenterAll = { state.centerAll(contactPoints, discoveredPoints, scope, preferences, nodeLocation()) },
        modifier = modifier,
    )
}

internal fun MapScreenState.updateMapFilter(
    next: MapFilterState,
    preferences: PreferencesStore,
    scope: CoroutineScope,
) {
    val sanitized = next.sanitized(MapFilterHost.MAIN_MAP)
    outlierNotice = null
    dismissMapCallouts()
    mapFilter = sanitized
    scope.launch { preferences.putString(PersistenceKeys.MAP_FILTER_MAIN_MAP, sanitized.toStorageString()) }
}
