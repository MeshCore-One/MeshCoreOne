package one.meshcore.contact.ui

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
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactoryKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.ContactDto
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.ContactListError
import one.meshcore.contact.ContactListFiltering
import one.meshcore.contact.ContactListState
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactServiceEventBinding
import one.meshcore.contact.ContactStore
import one.meshcore.contact.NodeSegment
import one.meshcore.contact.NodeSortOrder
import one.meshcore.contact.UserLocation
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.ListInvalidationBus
import one.meshcore.map.LatLng
import one.meshcore.map.LocationAuthorizationStatus
import one.meshcore.map.bestAvailableLocation
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.ContactRef
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.clearSelectedContactIfMatching
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.stores.RustMeshNodeDirectoryStore
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

private const val KEY_SEARCH_QUERY = "contactListSearchQuery"
private const val KEY_SEGMENT = "contactListSegment"
private const val KEY_SORT_ORDER = "contactListSortOrder"
private const val KEY_SHOW_LOCATION_DENIED = "contactListShowLocationDenied"

@OptIn(ExperimentalTime::class)
@Suppress("LongParameterList", "TooManyFunctions")
class ContactListScreenViewModel(
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    internal val contactServiceProvider: () -> ContactService? = { null },
    internal val radioIdProvider: () -> Uuid? = { null },
    val connectionState: StateFlow<RadioConnectionState> =
        MutableStateFlow(RadioConnectionState.Disconnected.Idle),
    val selfPublicKeyFlow: StateFlow<ByteArray?> = MutableStateFlow(null),
    val maxContactsFlow: StateFlow<Int?> = MutableStateFlow(null),
    val selectedContactFlow: StateFlow<ContactRef?> = MutableStateFlow(null),
    val listInvalidations: Flow<Unit> = emptyFlow(),
    val locationStatusFlow: StateFlow<LocationAuthorizationStatus?> = MutableStateFlow(null),
    internal val userLocationProvider: () -> UserLocation? = { null },
    internal val inboundHops: suspend (Uuid) -> Map<String, Int> = { emptyMap() },
    internal val sortOrderStore: PreferencesStore? = null,
    private val deviceHashSizeProvider: () -> Int? = { DEFAULT_HASH_SIZE },
    private val requestLocationHandler: () -> Unit = {},
    private val requestLocationPermissionHandler: () -> Unit = {},
    internal val onContactRemoved: (ContactDto) -> Unit = {},
    internal val contactStoreProvider: () -> ContactStore? = { contactServiceProvider()?.store },
    internal val isConnectedProvider: () -> Boolean = { connectionState.value.isConnected },
    internal val isReadyProvider: () -> Boolean = { connectionState.value.isReady },
    internal val errorText: ((Throwable) -> String)? = null,
    servicesFlow: StateFlow<RustHostServices?> = MutableStateFlow(null),
) : ViewModel() {
    @AssistedInject
    constructor(
        @Assisted savedStateHandle: SavedStateHandle,
        activePartition: ActivePartitionTracker,
        activeSession: ActiveSessionProvider,
        contactStore: ContactStore,
        appState: AppSessionCoordinator,
        runtimeChannels: AppRuntimeChannels,
        activeDeviceSettings: ActiveDeviceSettings,
        meshNodeDirectoryStore: RustMeshNodeDirectoryStore,
        preferencesStore: PreferencesStore,
        platformPorts: HostTransportCapabilities,
        listInvalidationBus: ListInvalidationBus,
        navigationCoordinator: NavigationCoordinator,
    ) : this(
        savedStateHandle = savedStateHandle,
        contactServiceProvider = { activeSession.services?.contactService },
        radioIdProvider = { activePartition.currentRadioId() },
        connectionState = appState.connectionState,
        selfPublicKeyFlow = runtimeChannels.selfPublicKeyBytes,
        maxContactsFlow = runtimeChannels.maxContactsCap,
        selectedContactFlow = navigationCoordinator.selectedContact,
        listInvalidations = listInvalidationBus.contactInvalidations,
        locationStatusFlow = platformPorts.locationService?.authorizationStatus
            ?: MutableStateFlow<LocationAuthorizationStatus?>(null),
        userLocationProvider = {
            val phone = platformPorts.locationService?.currentLocation?.value
            val node = activeDeviceSettings.location
                ?.takeIf { it.hasLocation }
                ?.let { LatLng(it.latitude, it.longitude) }
            bestAvailableLocation(phone, node)?.let { UserLocation(it.latitude, it.longitude) }
        },
        inboundHops = { radio ->
            meshNodeDirectoryStore.fetchMeshNodeDirectory(radio).entries.mapNotNull { entry ->
                entry.inboundHopCount?.let { entry.publicKey.toUppercaseHex() to it.toInt() }
            }.toMap()
        },
        sortOrderStore = preferencesStore,
        deviceHashSizeProvider = { activeDeviceSettings.routingHopBytes() },
        requestLocationHandler = { platformPorts.locationService?.requestLocation() },
        requestLocationPermissionHandler = { platformPorts.locationService?.requestPermissionIfNeeded() },
        onContactRemoved = { contact ->
            navigationCoordinator.clearSelectedContactIfMatching(contact.id)
        },
        contactStoreProvider = { contactStore },
        servicesFlow = activeSession.servicesFlow,
    )

    internal val scope: CoroutineScope get() = viewModelScope
    internal val mutableState = MutableStateFlow(ContactListState())
    val listState: StateFlow<ContactListState> = mutableState.asStateFlow()

    internal val serviceEvents = ContactServiceEventBinding(scope)
    internal var sortRestoreJob: Job? = null
    internal var invalidationsJob: Job? = null
    internal var servicesCollectorJob: Job? = null
    internal var contactsObserveJob: Job? = null
    internal var invalidationsFlow: Flow<Unit>? = null
    internal var observedRadioId: Uuid? = null
    internal val admissions = ContactListAdmission()
    internal var loadGeneration = 0L
    var isClosed = false
        private set

    private val _showLocationDeniedAlert = MutableStateFlow(
        savedStateHandle.get<Boolean>(KEY_SHOW_LOCATION_DENIED) == true,
    )
    val showLocationDeniedAlert: StateFlow<Boolean> = _showLocationDeniedAlert.asStateFlow()

    init {
        val savedSortOrder = savedStateHandle.get<String>(KEY_SORT_ORDER)
        if (savedSortOrder == null) {
            sortOrderStore?.let { store ->
                sortRestoreJob = scope.launch {
                    store.getString(NodeSortOrder.SORT_ORDER_PREFERENCE_KEY)?.let { raw ->
                        mutableState.update { it.copy(sortOrder = NodeSortOrder.fromRaw(raw)) }
                    }
                }
            }
        }
        savedStateHandle.get<String>(KEY_SEARCH_QUERY)?.let(::setSearchText)
        savedStateHandle.get<String>(KEY_SEGMENT)?.let { name ->
            NodeSegment.entries.firstOrNull { it.name == name }?.let(::setSegment)
        }
        savedSortOrder?.let { name ->
            NodeSortOrder.entries.firstOrNull { it.name == name }?.let { order ->
                mutableState.update { it.copy(sortOrder = order) }
            }
        }
        bindListInvalidations(listInvalidations)
        servicesCollectorJob = scope.launch {
            servicesFlow.collect { services -> bindServiceEvents(services?.contactService) }
        }
        contactsObserveJob = scope.launch {
            combine(
                mutableState.subscriptionCount.map { it > 0 }.distinctUntilChanged(),
                servicesFlow,
                listInvalidations.onStart { emit(Unit) },
            ) { isForeground, _, _ ->
                if (!isForeground) null else true to radioIdProvider()
            }
                .distinctUntilChanged()
                .collectLatest { active ->
                    if (active == null) return@collectLatest
                    val (_, radioID) = active
                    if (radioID == null) {
                        if (observedRadioId != null) {
                            observedRadioId = null
                            clearLoadedList()
                        }
                        return@collectLatest
                    }
                    if (observedRadioId != radioID) {
                        observedRadioId = radioID
                        mutableState.update {
                            it.copy(
                                contacts = emptyList(),
                                inboundHopByKey = emptyMap(),
                                pendingRemovalIds = emptySet(),
                                deletingIds = emptySet(),
                                hasLoadedOnce = false,
                                isLoading = true,
                            )
                        }
                    }
                    val store = contactStoreProvider() ?: return@collectLatest
                    store.observeContacts(radioID)
                        .conflate()
                        .collect { contacts -> applyObservedContacts(radioID, contacts) }
                }
        }
    }

    fun currentRadioId(): Uuid? = radioIdProvider()

    fun currentContactService(): ContactService? = contactServiceProvider()

    fun currentContactStore(): ContactStore? = contactStoreProvider()

    fun deviceHashSize(): Int = deviceHashSizeProvider() ?: DEFAULT_HASH_SIZE

    fun currentUserLocation(): UserLocation? = userLocationProvider()

    fun requestLocation() = requestLocationHandler()

    fun requestLocationPermission() = requestLocationPermissionHandler()

    fun filteredContacts(
        state: ContactListState,
        referenceSeconds: Long = Clock.System.now().epochSeconds,
    ): List<ContactDto> = ContactListFiltering.filteredContacts(
        ContactListFiltering.Inputs(
            contacts = state.contacts,
            searchText = state.searchText,
            segment = state.segment,
            sortOrder = state.sortOrder,
            userLocation = userLocationProvider(),
            inboundHopByKey = state.inboundHopByKey,
            pendingRemovalIds = state.pendingRemovalIds,
        ),
        referenceSeconds,
    )

    fun setSearchText(query: String) {
        savedStateHandle[KEY_SEARCH_QUERY] = query
        mutableState.update { it.copy(searchText = query) }
    }

    fun setSegment(segment: NodeSegment) {
        savedStateHandle[KEY_SEGMENT] = segment.name
        mutableState.update { it.copy(segment = segment, userSwitchedSegment = true) }
    }

    fun setSortOrder(order: NodeSortOrder) {
        savedStateHandle[KEY_SORT_ORDER] = order.name
        mutableState.update { it.copy(sortOrder = order) }
        sortOrderStore?.let { store ->
            scope.launch { store.putString(NodeSortOrder.SORT_ORDER_PREFERENCE_KEY, order.raw) }
        }
    }

    fun setShowLocationDeniedAlert(show: Boolean) {
        savedStateHandle[KEY_SHOW_LOCATION_DENIED] = show
        _showLocationDeniedAlert.value = show
    }

    fun clearError() {
        mutableState.update { it.copy(error = null) }
    }

    suspend fun load(force: Boolean = false) = if (force) refresh() else loadCurrent()

    internal fun toContactListError(error: Throwable): ContactListError =
        errorText?.let { ContactListError.ServiceMessage(it(error)) }
            ?: ContactListError.ServiceFailure(error)

    fun close() {
        if (isClosed) return
        isClosed = true
        serviceEvents.close()
        sortRestoreJob?.cancel()
        sortRestoreJob = null
        invalidationsJob?.cancel()
        invalidationsJob = null
        invalidationsFlow = null
        servicesCollectorJob?.cancel()
        servicesCollectorJob = null
        contactsObserveJob?.cancel()
        contactsObserveJob = null
    }

    override fun onCleared() {
        close()
        super.onCleared()
    }

    @AssistedFactory
    @ViewModelAssistedFactoryKey(ContactListScreenViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): ContactListScreenViewModel =
            create(extras.createSavedStateHandle())

        fun create(@Assisted savedStateHandle: SavedStateHandle): ContactListScreenViewModel
    }

    companion object {
        private const val DEFAULT_HASH_SIZE = 1
    }
}

internal class ContactListAdmission {
    private val pending = linkedMapOf<Uuid, ContactDto>()

    fun remember(contact: ContactDto) {
        val stale = pending.filter { (id, existing) ->
            id == contact.id || sameContact(existing, contact)
        }.keys.toList()
        stale.forEach { pending.remove(it) }
        pending[contact.id] = contact
    }

    fun drop(id: Uuid) {
        pending.remove(id)
    }

    fun merge(fetched: List<ContactDto>, radioID: Uuid): List<ContactDto> {
        val result = fetched.toMutableList()
        val resolved = mutableListOf<Uuid>()
        for ((id, contact) in pending) {
            if (contact.radioID != radioID) continue
            if (result.any { sameContact(it, contact) }) {
                resolved += id
            } else {
                result += contact
            }
        }
        resolved.forEach { pending.remove(it) }
        return result
    }
}
