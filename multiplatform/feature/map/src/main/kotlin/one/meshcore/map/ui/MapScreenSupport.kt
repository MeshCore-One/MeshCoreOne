package one.meshcore.map.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactServiceEvent
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DEFAULT_HASH_SIZE
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.VContactIdentity
import one.meshcore.contact.events
import one.meshcore.contact.hasLocation
import one.meshcore.contact.mapsGeoUri
import one.meshcore.core.resources.R
import one.meshcore.map.CoordinateBounds
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapAdvancedFilterDimension
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapCameraStore
import one.meshcore.map.MapFilterHost
import one.meshcore.map.MapFilterPreferences
import one.meshcore.map.MapFilterState
import one.meshcore.map.MapLastHeardRange
import one.meshcore.map.MapNodesBuilder
import one.meshcore.map.MapPinFilter
import one.meshcore.map.MapPoint
import one.meshcore.map.MapStyleDisabledReason
import one.meshcore.map.MapStyleGate
import one.meshcore.map.MapStyleSelection
import one.meshcore.map.OfflineMapPackRegistry
import one.meshcore.map.PinStyle
import one.meshcore.map.activeAdvancedDimensions
import one.meshcore.map.centerAllFit
import one.meshcore.map.clear
import one.meshcore.map.formatCoordinatePair
import one.meshcore.map.mapContactLoadError
import one.meshcore.model.MeshNodeDirectory
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.MapFocusRequest
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.rememberShellCopyAction

@Composable
internal fun MapScreenCallouts(
    uiState: MapUiState,
    state: MapScreenState,
    scope: CoroutineScope,
    viewModel: MapScreenViewModel,
    onShowTelemetry: (ContactDto) -> Unit,
    onManagement: (ContactDto) -> Unit,
    onJoinRoom: (ContactDto) -> Unit,
    contactErrorText: (Throwable) -> String,
    addInputs: MapDiscoveredAddInputs,
) {
    val platformUiBridge = LocalActivityUiHost.current
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val droppedMapPin = viewModel.droppedMapPin
    val hashSize = viewModel.hashSize
    val copyToClipboard = rememberShellCopyAction(platformUiBridge::copyToClipboard)
    val openExternalUrl = platformUiBridge::openExternalUrl
    val onClearDroppedMapPin = viewModel::clearDroppedMapPin
    val onMessageContact = viewModel::messageContact
    val onZeroHopPing = (viewModel::zeroHopPing).takeIf { viewModel.supportsZeroHopPing }
    val selfPublicKey = viewModel.selfPublicKey
    val nowEpochSeconds = viewModel.nowEpochSeconds
    val isRadioReady = connectionState.isReady
    val contactService = viewModel.contactService
    val calloutHashSize = hashSize() ?: DEFAULT_HASH_SIZE
    val addDiscovered = state.addDiscovered(scope, addInputs)
    val visibility = LocalMapTabVisibility.current
    if (!visibility.visible) return
    val selected = uiState.selection ?: return
    val dismiss = { visibility.ifVisible { state.dismissSelection(selected) } }
    when (selected) {
        is MapSelection.ContactCallout -> ContactCalloutSheet(
            contact = selected.contact,
            hashSize = calloutHashSize,
            onDismiss = dismiss,
            onDetails = { state.selection = MapSelection.ContactDetail(selected.contact) },
            onMessage = {
                state.selection = null
                onMessageContact(selected.contact)
            },
        )
        MapSelection.DroppedPin -> {
            val droppedPinRequest by droppedMapPin.collectAsStateWithLifecycle()
            val pin = focusedMapPin(droppedPinRequest)
            if (pin != null) {
                DroppedPinCalloutSheet(
                    coordinate = pin.coordinate,
                    onDismiss = dismiss,
                    onCopy = {
                        copyToClipboard(formatCoordinatePair(pin.coordinate.latitude, pin.coordinate.longitude))
                    },
                    onOpenInMaps = {
                        openExternalUrl(
                            mapsGeoUri(
                                latitude = pin.coordinate.latitude,
                                longitude = pin.coordinate.longitude,
                                label = null,
                            ),
                        )
                    },
                    onClear = {
                        visibility.ifVisible {
                            onClearDroppedMapPin()
                            state.dismissSelection(selected)
                        }
                    },
                )
            }
        }
        is MapSelection.DiscoveredCallout -> DiscoveredNodeCalloutSheet(
            node = selected.node,
            isAdding = uiState.addingDiscoveredId == selected.node.id,
            hashSize = calloutHashSize,
            onDismiss = dismiss,
            onDetails = { state.selection = MapSelection.DiscoveredDetail(selected.node) },
            onAdd = { addDiscovered(selected.node) },
        )
        is MapSelection.DiscoveredDetail -> DiscoveredNodeDetailSheet(
            node = selected.node,
            isAdding = uiState.addingDiscoveredId == selected.node.id,
            nowEpochSeconds = nowEpochSeconds(),
            onDismiss = dismiss,
            onAdd = { addDiscovered(selected.node) },
        )
        is MapSelection.ContactDetail -> MapContactDetailSheet(
            contact = selected.contact,
            nowEpochSeconds = nowEpochSeconds(),
            isRadioReady = isRadioReady,
            isVContact = mapContactIsVContact(selected.contact, selfPublicKey()),
            contactService = contactService,
            errorText = contactErrorText,
            onDismiss = dismiss,
            onMessage = {
                state.selection = null
                onMessageContact(selected.contact)
            },
            onShowTelemetry = {
                state.selection = null
                onShowTelemetry(selected.contact)
            },
            onManagement = {
                state.selection = null
                onManagement(selected.contact)
            },
            onJoinRoom = {
                state.selection = null
                onJoinRoom(selected.contact)
            },
            onZeroHopPing = onZeroHopPing,
        )
    }
}

internal const val FOCUS_SPAN_DEG = 0.01

internal const val FOCUSED_PIN_ID = "map-focused-pin"

internal fun focusCameraRegion(center: LatLng): MapCameraRegion = MapCameraRegion(
    center = center,
    spanLatDeg = FOCUS_SPAN_DEG,
    spanLonDeg = FOCUS_SPAN_DEG,
)

internal fun focusedMapPin(request: MapFocusRequest?): MapPoint? {
    val focus = request ?: return null
    return MapPoint(
        id = FOCUSED_PIN_ID,
        coordinate = LatLng(focus.latitude, focus.longitude),
        pinStyle = PinStyle.DROPPED_PIN,
        label = null,
        isClusterable = false,
    )
}

internal fun discoveredRowsForRadio(
    snapshot: List<DiscoveredNodeRecord>,
    activeRadio: Uuid?,
    contacts: Collection<ContactDto>,
    mapFilter: MapFilterState,
    now: Long,
): List<DiscoveredNodeRecord> {
    if (!mapFilter.effectiveShowDiscovered || activeRadio == null) return emptyList()
    val contactKeyHexes = contacts.map { it.publicKey.toUppercaseHex() }.toSet()
    val located = snapshot.filter { node ->
        node.radioID == activeRadio &&
            node.hasLocation &&
            node.publicKey.toUppercaseHex() !in contactKeyHexes
    }
    return MapPinFilter.discovered(located, mapFilter, now)
}

@Suppress("LongParameterList")
internal fun mapLoadPins(
    contacts: Collection<ContactDto>,
    discoveredSnapshot: List<DiscoveredNodeRecord>,
    activeRadio: Uuid?,
    mapFilter: MapFilterState,
    now: Long,
    droppedPin: MapPoint?,
): MapLoadPins {
    val inboundHopByKey = mapInboundHops(discoveredSnapshot, activeRadio)
    val discovered = discoveredRowsForRadio(
        snapshot = discoveredSnapshot,
        activeRadio = activeRadio,
        contacts = contacts,
        mapFilter = mapFilter,
        now = now,
    )
    val locatedContacts = contacts.filter { it.hasLocation }
    val visibleContacts = MapPinFilter.contacts(locatedContacts, mapFilter, now, inboundHopByKey)
    val contactPoints = MapNodesBuilder.pointsFromContacts(visibleContacts)
    val discoveredPoints = MapNodesBuilder.pointsFromDiscovered(discovered, emptySet())
    return MapLoadPins(
        discovered = discovered,
        visibleContacts = visibleContacts,
        contactPoints = contactPoints,
        discoveredPoints = discoveredPoints,
        points = contactPoints + discoveredPoints + listOfNotNull(droppedPin),
    )
}

@Immutable
internal data class MapLoadPins(
    val discovered: List<DiscoveredNodeRecord>,
    val visibleContacts: List<ContactDto>,
    val contactPoints: List<MapPoint>,
    val discoveredPoints: List<MapPoint>,
    val points: List<MapPoint>,
)

internal fun visibleContactsByPointId(
    visibleContacts: List<ContactDto>,
    contactPoints: List<MapPoint>,
): Map<String, ContactDto> {
    val pointIds = contactPoints.map { it.id }.toSet()
    return visibleContacts.filter { it.id.value in pointIds }.associateBy { it.id.value }
}

internal fun mapInboundHops(snapshot: List<DiscoveredNodeRecord>, radio: Uuid?): Map<String, Int> =
    snapshot.filter { it.radioID == radio }.mapNotNull { node ->
        node.inboundHopCount?.let { node.publicKey.toUppercaseHex() to it }
    }.toMap()

internal fun mapInboundHops(directory: MeshNodeDirectory): Map<String, Int> = directory.entries.mapNotNull { entry ->
    entry.inboundHopCount?.let { entry.publicKey.toUppercaseHex() to it.toInt() }
}.toMap()

internal fun mapStyleDisabledReasons(
    isNetworkAvailable: Boolean,
    registry: OfflineMapPackRegistry?,
    viewportBounds: CoordinateBounds?,
): Map<MapStyleSelection, MapStyleDisabledReason?> = MapStyleSelection.entries.associateWith { style ->
    MapStyleGate.disabledReason(
        style = style,
        isNetworkAvailable = isNetworkAvailable,
        hasOfflineCoverage = registry?.hasCompletedPack(style.offlineMapLayer, viewportBounds) ?: false,
    )
}

internal fun mapStyleDisabledHint(
    reason: MapStyleDisabledReason?,
    requiresNetwork: String,
    noOfflineCoverage: String,
): String? = when (reason) {
    MapStyleDisabledReason.REQUIRES_NETWORK -> requiresNetwork
    MapStyleDisabledReason.NO_OFFLINE_COVERAGE -> noOfflineCoverage
    null -> null
}

internal fun mapContactIsVContact(contact: ContactDto, selfKey: ByteArray?): Boolean =
    selfKey != null && VContactIdentity.isVContact(contact.publicKey, selfKey)

internal fun contactEventReloadsMap(event: ContactServiceEvent, radio: Uuid): Boolean = when (event) {
    is ContactServiceEvent.ContactAdvertisementApplied -> event.radioID == radio
    ContactServiceEvent.NodeDeleted -> true
    else -> false
}

@Composable
internal fun MapScreenEffects(
    uiState: MapUiState,
    state: MapScreenState,
    viewModel: MapScreenViewModel,
    contactErrorText: (Throwable) -> String,
) {
    val preferences = viewModel.preferences
    val contactService = viewModel.contactService
    val contactStore = viewModel.contactStore
    val radioId = viewModel.radioId
    val pendingMapFocus = viewModel.pendingMapFocus
    val onSetDroppedMapPin = viewModel::setDroppedMapPin
    val onClearMapFocus = viewModel::clearMapFocus
    val locationService = viewModel.locationService
    val listInvalidations = viewModel.listInvalidations
    val focus by pendingMapFocus.collectAsStateWithLifecycle()
    val droppedPin by viewModel.droppedMapPin.collectAsStateWithLifecycle()
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val mapVisible = LocalMapTabVisibility.current.visible
    MapPrefsEffect(
        uiState,
        state,
        preferences,
        hasPendingFocus = focus != null,
        hasDroppedPin = droppedPin != null,
    )
    LaunchedEffect(uiState.showAdvancedFilters, uiState.mapStyle, uiState.viewportRegion, uiState.selection) {
        viewModel.persistScalarState()
    }
    MapContactsReloadEffect(uiState, state, contactStore, radioId, connectionState, mapVisible, contactErrorText)
    MapFilterSelectionEffect(uiState, state)
    MapFocusEffect(uiState, state, focus, onSetDroppedMapPin, onClearMapFocus)
    MapLocationEffect(locationService)
    MapContactEventsEffect(state, contactService, radioId, connectionState)
    MapInvalidationEffect(state, preferences, listInvalidations, mapVisible)
}

@Composable
private fun MapPrefsEffect(
    uiState: MapUiState,
    state: MapScreenState,
    preferences: PreferencesStore,
    hasPendingFocus: Boolean,
    hasDroppedPin: Boolean,
) {
    LaunchedEffect(preferences) {
        if (uiState.prefsLoaded) return@LaunchedEffect
        if (!uiState.hasRestoredStyle) {
            val savedStyle = preferences.getString(PersistenceKeys.MAP_STYLE_SELECTION)
            MapStyleSelection.fromRaw(savedStyle.orEmpty())?.let { state.mapStyle = it }
        }
        if (uiState.initialCamera == null) {
            state.restoreSavedCamera(
                preferences.getString(PersistenceKeys.MAP_CAMERA_REGION),
                hasPendingFocus = hasPendingFocus,
                hasDroppedPin = hasDroppedPin,
            )
        }
        state.mapFilter = MapFilterPreferences.applyMainMap(preferences)
        state.prefsLoaded = true
    }
}

@Composable
private fun MapContactsReloadEffect(
    uiState: MapUiState,
    state: MapScreenState,
    contactStore: () -> ContactStore?,
    radioId: () -> Uuid?,
    connectionState: RadioConnectionState,
    mapVisible: Boolean,
    contactErrorText: (Throwable) -> String,
) {
    val store = contactStore()
    val radio = radioId()
    LaunchedEffect(store, radio, connectionState, mapVisible, uiState.contactReloadKey) {
        if (!mapVisible && uiState.hasCompletedInitialContactLoad) return@LaunchedEffect
        if (store == null || radio == null) {
            state.clearContactsWhenSourceMissing()
            return@LaunchedEffect
        }
        state.reloadMapContacts(store, radio, contactErrorText)
    }
}

internal suspend fun MapScreenState.reloadMapContacts(
    store: ContactStore,
    radio: Uuid,
    contactErrorText: (Throwable) -> String,
) {
    val showChrome = mapContactsLoadShowsChrome(
        userInitiated = userInitiatedContactReload,
        hasCompletedInitialLoad = hasCompletedInitialContactLoad,
    )
    userInitiatedContactReload = false
    contactsLoadChrome = showChrome
    loadContacts(store, radio)
        .onSuccess { contacts ->
            contactsById = contacts.associateBy { it.id.value }
        }
        .onFailure { loadError = mapContactLoadError(it, contactErrorText) }
    contactsLoadChrome = false
    hasCompletedInitialContactLoad = true
}

internal suspend fun MapScreenState.reloadMapContacts(
    service: ContactService,
    radio: Uuid,
    contactErrorText: (Throwable) -> String,
) = reloadMapContacts(service.store, radio, contactErrorText)

@Composable
private fun MapFilterSelectionEffect(uiState: MapUiState, state: MapScreenState) {
    var previousFilter by remember { mutableStateOf(uiState.mapFilter) }
    var wasPrefsLoaded by remember { mutableStateOf(uiState.prefsLoaded) }
    LaunchedEffect(uiState.prefsLoaded, uiState.mapFilter) {
        if (wasPrefsLoaded && uiState.mapFilter != previousFilter) {
            state.dismissMapCallouts()
        }
        wasPrefsLoaded = uiState.prefsLoaded
        previousFilter = uiState.mapFilter
    }
}

@Composable
private fun MapFocusEffect(
    uiState: MapUiState,
    state: MapScreenState,
    focus: MapFocusRequest?,
    onSetDroppedMapPin: (Double, Double) -> Unit,
    onClearMapFocus: () -> Unit,
) {
    LaunchedEffect(focus, uiState.prefsLoaded) {
        val request = focus ?: return@LaunchedEffect
        state.applyPendingMapFocus(request, onSetDroppedMapPin, onClearMapFocus)
    }
}

@Composable
private fun MapLocationEffect(locationService: LocationService?) {
    LaunchedEffect(locationService) {
        locationService?.requestPermissionIfNeeded()
        locationService?.requestLocation()
    }
}

@Composable
private fun MapContactEventsEffect(
    state: MapScreenState,
    contactService: () -> ContactService?,
    radioId: () -> Uuid?,
    connectionState: RadioConnectionState,
) {
    val service = contactService()
    val radio = radioId()
    LaunchedEffect(service, radio, connectionState) {
        service ?: return@LaunchedEffect
        radio ?: return@LaunchedEffect
        service.events().collect { event ->
            if (contactEventReloadsMap(event, radio)) state.contactReloadKey++
        }
    }
}

@Composable
private fun MapInvalidationEffect(
    state: MapScreenState,
    preferences: PreferencesStore,
    listInvalidations: Flow<Unit>,
    mapVisible: Boolean,
) {
    LaunchedEffect(listInvalidations, mapVisible) {
        listInvalidations.collect {
            state.mapFilter = MapFilterPreferences.applyMainMap(preferences)
            if (mapVisible) state.contactReloadKey++
        }
    }
}

@Suppress("TooGenericExceptionCaught")
internal suspend fun loadContacts(store: ContactStore, radio: Uuid): Result<List<ContactDto>> = try {
    Result.success(store.fetchContacts(radio))
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    Result.failure(error)
}

internal suspend fun loadContacts(service: ContactService, radio: Uuid): Result<List<ContactDto>> =
    loadContacts(service.store, radio)

private val ACTIVE_FILTER_GAP = 8.dp
private const val MAP_TIME_WINDOW_REFRESH_MS = 60_000L

@Composable
internal fun MapActiveFiltersBar(filter: MapFilterState, onChange: (MapFilterState) -> Unit, onEdit: () -> Unit) {
    val editHint = stringResource(R.string.map_filters_edit_hint)
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(ACTIVE_FILTER_GAP),
    ) {
        filter.activeAdvancedDimensions(MapFilterHost.MAIN_MAP).forEach { dimension ->
            val label = when (dimension) {
                MapAdvancedFilterDimension.LAST_HEARD -> filter.lastHeard.label()
                MapAdvancedFilterDimension.HOPS -> filter.hops.label()
            }
            val removeLabel = stringResource(R.string.map_filters_remove, label)
            InputChip(
                selected = true,
                onClick = onEdit,
                label = { Text(label) },
                modifier = Modifier.semantics { onClick(label = editHint, action = null) },
                trailingIcon = {
                    IconButton(onClick = { onChange(filter.clear(dimension)) }) {
                        Icon(painter = painterResource(AppIcons.Close), removeLabel)
                    }
                },
            )
        }
    }
}

internal fun discoveredCalloutHeadlineContentDescription(discoveredLabel: String, name: String): String =
    "$discoveredLabel, $name"

@Composable
internal fun rememberMapFilterTime(range: MapLastHeardRange, nowEpochSeconds: () -> Long): State<Long> {
    val now = remember { mutableLongStateOf(nowEpochSeconds()) }
    val currentClock by rememberUpdatedState(nowEpochSeconds)
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(range) {
        val refresh = if (range.isActive) {
            now.longValue = currentClock()
            scope.launch {
                while (true) {
                    delay(MAP_TIME_WINDOW_REFRESH_MS)
                    now.longValue = currentClock()
                }
            }
        } else {
            null
        }
        onPauseOrDispose { refresh?.cancel() }
    }
    return now
}

internal fun MapScreenState.applyPendingMapFocus(
    request: MapFocusRequest,
    onSetDroppedMapPin: (Double, Double) -> Unit,
    onClearMapFocus: () -> Unit,
) {
    if (!prefsLoaded) return
    outlierNotice = null
    onSetDroppedMapPin(request.latitude, request.longitude)
    cameraTarget = cameraTarget.requesting(
        focusCameraRegion(LatLng(request.latitude, request.longitude)),
    )
    onClearMapFocus()
}

internal fun MapScreenState.restoreSavedCamera(stored: String?, hasPendingFocus: Boolean, hasDroppedPin: Boolean) {
    if (hasPendingFocus || hasDroppedPin || cameraTarget.region != null) return
    val saved = stored?.let(MapCameraStore::decode)
    initialCamera = saved
    viewportRegion = saved
}

internal fun MapScreenState.frameContactsWhenNothingSaved(
    contactPoints: List<MapPoint>,
    discoveredPoints: List<MapPoint>,
    radioLocation: LatLng? = null,
) {
    if (initialCamera != null || cameraTarget.region != null) return
    val fit = centerAllFit(contactPoints, discoveredPoints, radioLocation) ?: return
    cameraTarget = cameraTarget.requesting(fit.region)
    viewportRegion = fit.region
    outlierNotice = MapOutlierNotice.fromFit(fit)
}
