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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.contact.AddContactError
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactServiceError
import one.meshcore.contact.ContactServiceEventBinding
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoverSegment
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.contact.NodeSortOrder
import one.meshcore.contact.UserLocation
import one.meshcore.contact.addOrUpdateContact
import one.meshcore.contact.reloadsContactUi
import one.meshcore.contact.toContactFrame
import one.meshcore.di.AppClock
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.ListInvalidationBus
import one.meshcore.map.LatLng
import one.meshcore.map.bestAvailableLocation
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.prefs.PreferencesStore
import one.meshcore.runReportingException
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.PersistentLogger

private const val KEY_SEARCH_QUERY = "discoverySearchQuery"
private const val KEY_SEGMENT = "discoverySegment"
private const val KEY_SORT_ORDER = "discoverySortOrder"
private const val KEY_SHOW_CLEAR_CONFIRM = "discoveryShowClearConfirm"
private const val MILLIS_PER_SECOND = 1000L

@Suppress("LongParameterList", "TooManyFunctions")
class DiscoveryViewModel(
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val storeProvider: () -> DiscoveredNodeStore? = { null },
    private val contactServiceProvider: () -> ContactService? = { null },
    private val radioIdProvider: () -> Uuid? = { null },
    private val isRadioConnectedProvider: () -> Boolean = { false },
    private val userLocationProvider: () -> UserLocation? = { null },
    sortOrderStore: PreferencesStore? = null,
    val listInvalidations: Flow<Unit> = emptyFlow(),
    private val maxContactsProvider: () -> Int? = { null },
    private val nowEpochSeconds: () -> Long = { 0L },
    discoverTraceOverride: PersistentLogger? = null,
    private val contactStoreProvider: () -> ContactStore? = { contactServiceProvider()?.store },
) : ViewModel(),
    DiscoveryQueryControls {
    @AssistedInject
    constructor(
        @Assisted savedStateHandle: SavedStateHandle,
        clock: AppClock,
        activePartition: ActivePartitionTracker,
        contactStore: ContactStore,
        activeSession: ActiveSessionProvider,
        runtimeChannels: AppRuntimeChannels,
        activeDeviceSettings: ActiveDeviceSettings,
        discoveredNodeStore: DiscoveredNodeStore,
        preferencesStore: PreferencesStore,
        platformPorts: HostTransportCapabilities,
        listInvalidationBus: ListInvalidationBus,
    ) : this(
        savedStateHandle = savedStateHandle,
        storeProvider = { discoveredNodeStore },
        contactServiceProvider = { activeSession.services?.contactService },
        radioIdProvider = { activePartition.currentRadioId() },
        isRadioConnectedProvider = { activeSession.connectionState.value.isConnected },
        userLocationProvider = {
            val phone = platformPorts.locationService?.currentLocation?.value
            val node = activeDeviceSettings.location
                ?.takeIf { it.hasLocation }
                ?.let { LatLng(it.latitude, it.longitude) }
            bestAvailableLocation(phone, node)?.let { UserLocation(it.latitude, it.longitude) }
        },
        sortOrderStore = preferencesStore,
        listInvalidations = listInvalidationBus.invalidations,
        maxContactsProvider = { runtimeChannels.maxContactsCap.value },
        nowEpochSeconds = { clock.nowEpochMillis() / MILLIS_PER_SECOND },
        contactStoreProvider = { contactStore },
    )

    private val discoverTrace: PersistentLogger by lazy {
        discoverTraceOverride ?: PersistentLogger(viewModelScope, category = "discover-trace")
    }
    private val queryEditor = DiscoveryQueryEditor(
        scope = viewModelScope,
        userLocation = userLocationProvider,
        sortOrderStore = sortOrderStore,
    )
    private val _state = queryEditor.state
    val state: StateFlow<DiscoveryState> = _state.asStateFlow()

    private val _showClearConfirm = MutableStateFlow(savedStateHandle.get<Boolean>(KEY_SHOW_CLEAR_CONFIRM) == true)
    val showClearConfirm: StateFlow<Boolean> = _showClearConfirm.asStateFlow()

    private val reloadFailure: (Exception) -> Unit = { error ->
        discoverTrace.error("Discover reload failed: ${error.message ?: error}")
        _state.update {
            it.copy(isLoading = false, hasLoadedOnce = true, loadFailed = true)
        }
    }

    private var observeJob: Job? = null
    private var observedRadioId: Uuid? = null
    private var invalidationsJob: Job? = null
    private var invalidationsFlow: Flow<Unit>? = null
    private val serviceEvents = ContactServiceEventBinding(viewModelScope)

    init {
        savedStateHandle.get<String>(KEY_SEARCH_QUERY)?.let(queryEditor::setSearchText)
        savedStateHandle.get<String>(KEY_SEGMENT)?.let { name ->
            DiscoverSegment.entries.firstOrNull { it.name == name }?.let(queryEditor::setSegment)
        }
        savedStateHandle.get<String>(KEY_SORT_ORDER)?.let { name ->
            NodeSortOrder.entries.firstOrNull { it.name == name }?.let(queryEditor::setSortOrder)
        }
    }

    fun currentRadioId(): Uuid? = radioIdProvider()

    fun currentContactService(): ContactService? = contactServiceProvider()

    fun currentStore(): DiscoveredNodeStore? = storeProvider()

    fun currentUserLocation(): UserLocation? = userLocationProvider()

    override fun filteredNodes(state: DiscoveryState): List<DiscoveredNodeRecord> = queryEditor.filteredNodes(state)

    override fun setSearchText(text: String) {
        savedStateHandle[KEY_SEARCH_QUERY] = text
        queryEditor.setSearchText(text)
    }

    override fun setSegment(segment: DiscoverSegment) {
        savedStateHandle[KEY_SEGMENT] = segment.name
        queryEditor.setSegment(segment)
    }

    override fun setSortOrder(order: NodeSortOrder) {
        savedStateHandle[KEY_SORT_ORDER] = order.name
        queryEditor.setSortOrder(order)
    }

    fun setShowClearConfirm(show: Boolean) {
        savedStateHandle[KEY_SHOW_CLEAR_CONFIRM] = show
        _showClearConfirm.value = show
    }

    fun bindListInvalidations(invalidations: Flow<Unit>? = null) {
        val current = invalidations ?: listInvalidations
        if (invalidationsFlow === current) return
        invalidationsJob?.cancel()
        invalidationsFlow = current
        invalidationsJob = viewModelScope.launch {
            current.collect {
                runReportingException<Unit>(onFailure = reloadFailure) {
                    load()
                }
            }
        }
    }

    suspend fun bindServiceEvents() {
        serviceEvents.bind(contactServiceProvider()) { event ->
            if (event.reloadsContactUi) {
                runReportingException<Unit>(onFailure = reloadFailure) {
                    load()
                }
            }
        }
    }

    fun startObserving() {
        observeJob?.cancel()
        val store = storeProvider() ?: return
        val radioID = radioIdProvider() ?: return
        if (observedRadioId != radioID) {
            observedRadioId = radioID
            _state.update {
                it.copy(nodes = emptyList(), addedPublicKeyHexes = emptySet(), hasLoadedOnce = false)
            }
        }
        val contactStore = contactStoreProvider()
        val addedKeysFlow: Flow<Set<String>> = if (contactStore == null) {
            MutableStateFlow(emptySet())
        } else {
            contactStore.observeContacts(radioID)
                .map { contacts -> contacts.map { it.publicKey.toUppercaseHex() }.toSet() }
                .onStart {
                    val initial = runReportingException(onFailure = { emptySet() }) {
                        contactStore.fetchContacts(radioID)
                            .map { it.publicKey.toUppercaseHex() }
                            .toSet()
                    }
                    emit(initial)
                }
        }
        observeJob = viewModelScope.launch {
            combine(store.observeByRadio(radioID), addedKeysFlow) { nodes, addedKeys ->
                nodes to addedKeys
            }.collect { (nodes, addedKeys) ->
                if (radioIdProvider() != radioID) return@collect
                _state.update {
                    it.copy(
                        nodes = nodes,
                        addedPublicKeyHexes = addedKeys,
                        hasLoadedOnce = true,
                        isLoading = false,
                    )
                }
            }
        }
    }

    suspend fun load() {
        val store = storeProvider()
        val radioID = radioIdProvider()
        if (store == null || radioID == null) {
            observedRadioId = null
            _state.update {
                it.copy(
                    nodes = emptyList(),
                    addedPublicKeyHexes = emptySet(),
                    isLoading = false,
                    hasLoadedOnce = true,
                )
            }
            return
        }
        _state.update { it.copy(isLoading = true) }
        try {
            runReportingException<Unit>(
                onFailure = reloadFailure,
            ) {
                val nodes = store.list(radioID)
                val keys = contactStoreProvider()?.fetchContacts(radioID)
                    ?.map { it.publicKey.toUppercaseHex() }
                    ?.toSet()
                    .orEmpty()
                if (radioIdProvider() != radioID) return@runReportingException
                observedRadioId = radioID
                _state.update {
                    it.copy(
                        nodes = nodes,
                        addedPublicKeyHexes = keys,
                        isLoading = false,
                        hasLoadedOnce = true,
                        loadFailed = false,
                    )
                }
            }
        } finally {
            _state.update { it.copy(isLoading = false) }
        }
    }

    suspend fun clearAll() {
        val store = storeProvider() ?: return
        val radioID = radioIdProvider() ?: return
        runReportingException<Unit>(
            onFailure = { _ -> _state.update { it.copy(loadFailed = true) } },
        ) {
            store.clear(radioID)
            load()
        }
    }

    suspend fun deleteNode(node: DiscoveredNodeRecord) {
        val store = storeProvider() ?: return
        runReportingException<Unit>(
            onFailure = { _ -> _state.update { it.copy(loadFailed = true) } },
        ) {
            store.remove(node.radioID, node.publicKey)
            load()
        }
    }

    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    suspend fun addNode(node: DiscoveredNodeRecord) {
        if (!isRadioConnectedProvider()) return
        val service = contactServiceProvider() ?: return
        _state.update { it.copy(addingNodeId = node.id, loadFailed = false, addError = null, addFailure = null) }
        try {
            service.addOrUpdateContact(
                radioID = node.radioID,
                frame = node.toContactFrame(nowEpochSeconds()),
            )
            load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ContactServiceError.ContactTableFull) {
            _state.update { it.copy(addError = AddContactError.NodeListFull(maxContactsProvider())) }
        } catch (_: ContactServiceError.NotConnected) {
            _state.update { it.copy(addError = AddContactError.NotConnected) }
        } catch (error: Exception) {
            _state.update { it.copy(addFailure = error) }
        } finally {
            _state.update { it.copy(addingNodeId = null) }
        }
    }

    fun clearError() {
        _state.update { it.copy(loadFailed = false, addError = null, addFailure = null) }
    }

    fun close() {
        observeJob?.cancel()
        observeJob = null
        invalidationsJob?.cancel()
        invalidationsJob = null
        invalidationsFlow = null
        serviceEvents.close()
    }

    override fun onCleared() {
        close()
        super.onCleared()
    }

    @AssistedFactory
    @ViewModelAssistedFactoryKey(DiscoveryViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): DiscoveryViewModel = create(extras.createSavedStateHandle())

        fun create(@Assisted savedStateHandle: SavedStateHandle): DiscoveryViewModel
    }
}
