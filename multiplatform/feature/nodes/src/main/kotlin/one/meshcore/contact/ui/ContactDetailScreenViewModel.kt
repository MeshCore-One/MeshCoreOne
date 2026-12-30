package one.meshcore.contact.ui

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.avatar.AvatarCropGeometry
import one.meshcore.avatar.cropAvatarImage
import one.meshcore.backup.ContactDto
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.contactZeroHopPing
import one.meshcore.contact.ContactDetailLogic
import one.meshcore.contact.ContactPingResult
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.contact.VContactIdentity
import one.meshcore.contact.clearContactMessages
import one.meshcore.contact.discoverPath
import one.meshcore.contact.markHeard
import one.meshcore.contact.removeContact
import one.meshcore.contact.setContactFavorite
import one.meshcore.contact.setWatchlistMembership
import one.meshcore.contact.updateContactAvatar
import one.meshcore.contact.updateContactPreferences
import one.meshcore.di.AppClock
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.ListInvalidationBus
import one.meshcore.model.Uuid
import one.meshcore.pathedit.PathManagementViewModel
import one.meshcore.pathedit.RecentHopsStore
import one.meshcore.pathedit.discoverPath
import one.meshcore.pathedit.resetPath
import one.meshcore.pathedit.toPathEditDiscoveredNode
import one.meshcore.runExceptionFallback
import one.meshcore.rust.stores.RustMeshNodeDirectoryStore
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.PersistentLogger

private const val KEY_SHOW_BLOCK_CONFIRM = "contactDetailShowBlockConfirm"
private const val KEY_SHOW_DELETE_CONFIRM = "contactDetailShowDeleteConfirm"
private const val KEY_SHOW_CLEAR_CONFIRM = "contactDetailShowClearConfirm"
private const val KEY_SHOW_FULL_MAP = "contactDetailShowFullMap"
private const val KEY_ERROR_MESSAGE = "contactDetailErrorMessage"
private const val KEY_PATH_STATUS = "contactDetailPathStatus"
private const val KEY_SHARE_ADVERT_STATUS = "contactDetailShareAdvertStatus"
private const val SHARE_SUCCESS_DURATION_MS = 1_500L

@Immutable
internal data class ContactDetailNavigation(
    val onSendMessage: () -> Unit,
    val onEditPath: () -> Unit,
    val onShare: () -> Unit,
    val onShowTelemetry: (() -> Unit)?,
    val onShowSavedHistory: (() -> Unit)?,
    val onRemoteCli: (() -> Unit)?,
    val onJoinRoom: (() -> Unit)?,
    val onManagement: (() -> Unit)?,
    val onOpenInMaps: () -> Unit,
    val onExpandMap: () -> Unit,
)

@Immutable
internal data class ContactDetailErrors(
    val servicesUnavailable: String,
    val errorOccurred: String,
    val shareUnavailable: String,
    val avatarInvalidImage: String,
    val contactErrorText: (Throwable) -> String,
)

@Immutable
internal data class ContactDetailUiState(
    val contact: ContactDto? = null,
    val inboundHopCount: Int? = null,
    val loadFailed: Boolean = false,
    val isRadioReady: Boolean = false,
    val isRadioConnected: Boolean = false,
    val isOffline: Boolean = false,
    val allowDelete: Boolean = true,
    val isVContact: Boolean = false,
    val showBlockConfirm: Boolean = false,
    val showDeleteConfirm: Boolean = false,
    val showClearConfirm: Boolean = false,
    val showFullMap: Boolean = false,
    val errorMessage: String? = null,
    val pathStatus: String? = null,
    val shareAdvertStatus: String? = null,
    val isPinging: Boolean = false,
    val pingResult: ContactPingResult? = null,
    val pathBusy: Boolean = false,
    val shareAdvertBusy: Boolean = false,
    val shareAdvertSuccess: Boolean = false,
    val isClearingMessages: Boolean = false,
    val isSavingNickname: Boolean = false,
    val isSavingAvatar: Boolean = false,
)

@Suppress("LongParameterList", "TooManyFunctions")
class ContactDetailScreenViewModel(
    val contactId: String,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    val contactService: () -> ContactService? = { null },
    private val radioIdProvider: () -> Uuid? = { null },
    private val connectionState: StateFlow<RadioConnectionState> =
        MutableStateFlow(RadioConnectionState.Ready("")),
    private val isOfflineFlow: StateFlow<Boolean> = MutableStateFlow(false),
    private val selfPublicKeyFlow: StateFlow<ByteArray?> = MutableStateFlow(null),
    val listInvalidations: Flow<Unit>? = null,
    private val localRadioSupportsCliProvider: () -> Boolean = { false },
    buildPathViewModel: ((CoroutineScope) -> PathManagementViewModel)? = null,
    private val pingHandler: (suspend (ContactDto) -> ContactPingResult)? = null,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val contactStoreProvider: () -> ContactStore? = { contactService()?.store },
    private val meshNodeDirectoryStoreProvider: () -> RustMeshNodeDirectoryStore? = { null },
) : ViewModel() {
    @AssistedInject
    constructor(
        @Assisted contactId: String,
        @Assisted savedStateHandle: SavedStateHandle,
        clock: AppClock,
        activePartition: ActivePartitionTracker,
        contactStore: ContactStore,
        activeSession: ActiveSessionProvider,
        appState: AppSessionCoordinator,
        runtimeChannels: AppRuntimeChannels,
        activeDeviceSettings: ActiveDeviceSettings,
        recentHopsStore: RecentHopsStore,
        discoveredNodeStore: DiscoveredNodeStore,
        meshNodeDirectoryStore: RustMeshNodeDirectoryStore,
        platformPorts: HostTransportCapabilities,
        listInvalidationBus: ListInvalidationBus,
    ) : this(
        contactId = contactId,
        savedStateHandle = savedStateHandle,
        contactService = { activeSession.services?.contactService },
        radioIdProvider = { activePartition.currentRadioId() },
        connectionState = appState.connectionState,
        isOfflineFlow = platformPorts.isOfflineFlow,
        selfPublicKeyFlow = runtimeChannels.selfPublicKeyBytes,
        listInvalidations = listInvalidationBus.contactInvalidations,
        localRadioSupportsCliProvider = { activeSession.services?.settingsService?.supportsRadioCli == true },
        buildPathViewModel = { pathScope ->
            val pathLogger = PersistentLogger(pathScope, category = "PathEdit")
            PathManagementViewModel(
                scope = pathScope,
                recents = recentHopsStore,
                dependencies = PathManagementViewModel.Dependencies(
                    contactService = { activeSession.services?.contactService },
                    radioId = { activePartition.currentRadioId() },
                    isRadioConnected = { activeSession.connectionState.value.isConnected },
                    hashSize = { activeDeviceSettings.routingHopBytes() },
                    discoveredNodes = { radio ->
                        discoveredNodeStore.list(radio).map { it.toPathEditDiscoveredNode() }
                    },
                    warning = pathLogger::warning,
                    contactStore = { contactStore },
                ),
            )
        },
        pingHandler = { contact ->
            val services = activeSession.services
            if (services == null) {
                ContactPingResult.NoResponse
            } else {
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
            }
        },
        contactStoreProvider = { contactStore },
        meshNodeDirectoryStoreProvider = { meshNodeDirectoryStore },
    )

    val pathViewModel: PathManagementViewModel? = buildPathViewModel?.invoke(viewModelScope)
    val currentRadioId: Uuid? get() = radioIdProvider()
    val localRadioSupportsCli: Boolean get() = localRadioSupportsCliProvider()

    private val mutableUiState = MutableStateFlow(
        ContactDetailUiState(
            isRadioReady = connectionState.value.isReady,
            isRadioConnected = connectionState.value.isConnected,
            isOffline = isOfflineFlow.value,
            showBlockConfirm = savedStateHandle.get<Boolean>(KEY_SHOW_BLOCK_CONFIRM) == true,
            showDeleteConfirm = savedStateHandle.get<Boolean>(KEY_SHOW_DELETE_CONFIRM) == true,
            showClearConfirm = savedStateHandle.get<Boolean>(KEY_SHOW_CLEAR_CONFIRM) == true,
            showFullMap = savedStateHandle.get<Boolean>(KEY_SHOW_FULL_MAP) == true,
            errorMessage = savedStateHandle.get<String>(KEY_ERROR_MESSAGE),
            pathStatus = savedStateHandle.get<String>(KEY_PATH_STATUS),
            shareAdvertStatus = savedStateHandle.get<String>(KEY_SHARE_ADVERT_STATUS),
        ),
    )
    internal val uiState: StateFlow<ContactDetailUiState> = mutableUiState.asStateFlow()

    private var activeRadioId: Uuid? = radioIdProvider()

    internal suspend fun collectLiveInputs() {
        coroutineScope {
            launch {
                connectionState.drop(1).collect { state ->
                    mutableUiState.update {
                        it.copy(
                            isRadioReady = state.isReady,
                            isRadioConnected = state.isConnected,
                        )
                    }
                }
            }
            launch {
                isOfflineFlow.drop(1).collect { offline ->
                    mutableUiState.update { it.copy(isOffline = offline) }
                }
            }
            launch {
                selfPublicKeyFlow.drop(1).collect { selfKey ->
                    mutableUiState.update { current ->
                        current.copy(
                            allowDelete = current.contact?.let {
                                allowDeleteContact(selfKey, it.publicKey, it.isVirtualLocalCli)
                            } ?: true,
                            isVContact = current.contact?.let {
                                it.isVirtualLocalCli ||
                                    (selfKey != null && VContactIdentity.isVContact(it.publicKey, selfKey))
                            } ?: false,
                        )
                    }
                }
            }
        }
    }

    fun syncRadio(radioId: Uuid?) {
        if (radioId == activeRadioId) return
        activeRadioId = radioId
        resetTransientState()
    }

    fun resetTransientState() {
        mutableUiState.update {
            it.copy(
                isPinging = false,
                pingResult = null,
                pathBusy = false,
                shareAdvertBusy = false,
                shareAdvertSuccess = false,
                isClearingMessages = false,
                isSavingNickname = false,
                isSavingAvatar = false,
            )
        }
    }

    fun contactStore(): ContactStore? = contactStoreProvider()

    suspend fun reload(store: ContactStore? = contactStoreProvider()) {
        val current = mutableUiState.value.contact
        val next = if (store == null) {
            ContactDetailLogic.ContactReload(contact = null, loadFailed = true)
        } else {
            ContactDetailLogic.reloadContact(current) {
                store.fetchContact(Uuid.normalized(contactId))
            }
        }
        val selfKey = selfPublicKeyFlow.value
        val inboundHopCount = next.contact?.let { loaded ->
            meshNodeDirectoryStoreProvider()?.let { directoryStore ->
                runExceptionFallback({ null }) {
                    directoryStore.fetchMeshNodeByPublicKey(loaded.radioID, loaded.publicKey)?.inboundHopCount?.toInt()
                }
            }
        }
        mutableUiState.update {
            it.copy(
                contact = next.contact,
                inboundHopCount = inboundHopCount,
                loadFailed = next.loadFailed,
                allowDelete = next.contact?.let { loaded ->
                    allowDeleteContact(selfKey, loaded.publicKey, loaded.isVirtualLocalCli)
                } ?: true,
                isVContact = next.contact?.let { loaded ->
                    loaded.isVirtualLocalCli ||
                        (selfKey != null && VContactIdentity.isVContact(loaded.publicKey, selfKey))
                } ?: false,
            )
        }
    }

    suspend fun reload(service: ContactService?) {
        reload(service?.store ?: contactStoreProvider())
    }

    internal suspend fun performAction(
        errors: ContactDetailErrors,
        onSucceeded: suspend () -> Unit,
        action: suspend (ContactService) -> Unit,
    ) {
        when (
            val outcome = ContactDetailLogic.runContactAction(
                ContactDetailLogic.writeService(contactService(), connectionState.value.isConnected),
                action,
            )
        ) {
            ContactDetailLogic.ActionOutcome.Succeeded -> onSucceeded()
            ContactDetailLogic.ActionOutcome.Unavailable -> setErrorMessage(errors.servicesUnavailable)
            is ContactDetailLogic.ActionOutcome.Failed -> setErrorMessage(errors.contactErrorText(outcome.error))
        }
    }

    internal fun blockContact(contact: ContactDto, errors: ContactDetailErrors) {
        if (contact.isVirtualLocalCli) return
        viewModelScope.launch {
            performAction(errors, onSucceeded = { reload() }) { service ->
                service.updateContactPreferences(contactID = contact.id, isBlocked = true)
            }
        }
    }

    internal fun unblockContact(contact: ContactDto, errors: ContactDetailErrors) {
        if (contact.isVirtualLocalCli) return
        viewModelScope.launch {
            performAction(errors, onSucceeded = { reload() }) { service ->
                service.updateContactPreferences(contactID = contact.id, isBlocked = false)
            }
        }
    }

    internal fun deleteContact(contact: ContactDto, errors: ContactDetailErrors, onDeleted: () -> Unit) {
        if (contact.isVirtualLocalCli) return
        viewModelScope.launch {
            performAction(errors, onSucceeded = { onDeleted() }) { service ->
                service.removeContact(contact.radioID, contact.publicKey)
            }
        }
    }

    internal fun clearMessages(contact: ContactDto, errors: ContactDetailErrors, onCleared: () -> Unit) {
        viewModelScope.launch {
            setClearingMessages(true)
            try {
                performAction(errors, onSucceeded = { onCleared() }) { service ->
                    service.clearContactMessages(contact.id)
                }
            } finally {
                setClearingMessages(false)
            }
        }
    }

    internal fun toggleFavorite(contact: ContactDto, errors: ContactDetailErrors) {
        viewModelScope.launch {
            performAction(errors, onSucceeded = { reload() }) { service ->
                service.setContactFavorite(contact.id, !contact.isFavorite)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    internal fun toggleWatchlist(contact: ContactDto, errors: ContactDetailErrors) {
        viewModelScope.launch {
            if (contact.isMyNode) {
                val service = contactService()
                val store = contactStoreProvider()
                if (service == null && store == null) {
                    setErrorMessage(errors.servicesUnavailable)
                    return@launch
                }
                val failed = runCatching {
                    if (service != null) {
                        service.setWatchlistMembership(contact.id, contact.radioID, false)
                    } else {
                        requireNotNull(store).removeFromWatchlist(contact.id, contact.radioID)
                    }
                }.exceptionOrNull()
                when (failed) {
                    null -> reload()
                    is CancellationException -> throw failed
                    else -> setErrorMessage(errors.contactErrorText(failed))
                }
            } else {
                performAction(errors, onSucceeded = { reload() }) { service ->
                    service.setWatchlistMembership(contact.id, contact.radioID, true)
                }
            }
        }
    }

    internal fun saveNickname(
        contact: ContactDto,
        nickname: String,
        errors: ContactDetailErrors,
        onFinished: () -> Unit,
    ) {
        viewModelScope.launch {
            setSavingNickname(true)
            try {
                performAction(errors, onSucceeded = { reload() }) { service ->
                    service.updateContactPreferences(contactID = contact.id, nickname = nickname)
                }
            } finally {
                setSavingNickname(false)
                onFinished()
            }
        }
    }

    internal fun shareViaAdvert(contact: ContactDto, errors: ContactDetailErrors) {
        if (mutableUiState.value.shareAdvertBusy) return
        setShareAdvertBusy(true)
        setShareAdvertStatus(null)
        viewModelScope.launch {
            val outcome = ContactDetailLogic.shareViaAdvert(
                contactService(),
                connectionState.value.isConnected,
                contact.publicKey,
            )
            setShareAdvertBusy(false)
            when (outcome) {
                ContactDetailLogic.ActionOutcome.Succeeded -> {
                    setShareAdvertSuccess(true)
                    delay(SHARE_SUCCESS_DURATION_MS)
                    setShareAdvertSuccess(false)
                }
                ContactDetailLogic.ActionOutcome.Unavailable -> setErrorMessage(errors.servicesUnavailable)
                is ContactDetailLogic.ActionOutcome.Failed -> setShareAdvertStatus(
                    shareAdvertFailureMessage(
                        outcome.error,
                        errors.shareUnavailable,
                        errors.contactErrorText,
                        errors.errorOccurred,
                    ),
                )
            }
        }
    }

    internal fun pingContact(contact: ContactDto) {
        if (mutableUiState.value.isPinging) return
        setPinging(true)
        setPingResult(null)
        viewModelScope.launch {
            setPingResult(zeroHopPing(contact))
            setPinging(false)
        }
    }

    internal fun discoverPath(contact: ContactDto, errors: ContactDetailErrors) {
        val pathVm = pathViewModel
        if (pathVm != null) {
            pathVm.discoverPath(contact)
        } else if (!mutableUiState.value.pathBusy) {
            setPathBusy(true)
            setPathStatus(null)
            viewModelScope.launch {
                performAction(errors, onSucceeded = { reload() }) { service ->
                    service.discoverPath(
                        radioID = contact.radioID,
                        publicKey = contact.publicKey,
                    )
                }
                setPathBusy(false)
            }
        }
    }

    internal fun resetPath(contact: ContactDto, errors: ContactDetailErrors) {
        val pathVm = pathViewModel
        if (pathVm != null) {
            viewModelScope.launch {
                pathVm.resetPath(contact)
                reload()
            }
        } else if (!mutableUiState.value.pathBusy) {
            setPathBusy(true)
            setPathStatus(null)
            viewModelScope.launch {
                performAction(errors, onSucceeded = { reload() }) { service ->
                    service.resetPath(contact.radioID, contact.publicKey)
                }
                setPathBusy(false)
            }
        }
    }

    internal fun removeAvatar(contactId: Uuid, errors: ContactDetailErrors) {
        if (mutableUiState.value.isSavingAvatar) return
        setSavingAvatar(true)
        viewModelScope.launch {
            performAction(errors, onSucceeded = { reload() }) { service ->
                service.updateContactAvatar(contactId, null)
            }
            setSavingAvatar(false)
        }
    }

    internal fun saveAvatarCrop(
        contactId: Uuid,
        source: ByteArray,
        geometry: AvatarCropGeometry,
        errors: ContactDetailErrors,
    ) {
        setSavingAvatar(true)
        viewModelScope.launch {
            val cropped = withContext(computeDispatcher) {
                cropAvatarImage(source, geometry)
            }
            if (cropped != null) {
                performAction(errors, onSucceeded = { reload() }) { service ->
                    service.updateContactAvatar(contactId, cropped)
                }
            } else {
                setErrorMessage(errors.avatarInvalidImage)
            }
            setSavingAvatar(false)
        }
    }

    fun setPinging(pinging: Boolean) = mutableUiState.update { it.copy(isPinging = pinging) }

    fun setPingResult(result: ContactPingResult?) = mutableUiState.update { it.copy(pingResult = result) }

    fun setPathBusy(busy: Boolean) = mutableUiState.update { it.copy(pathBusy = busy) }

    fun setShareAdvertBusy(busy: Boolean) = mutableUiState.update { it.copy(shareAdvertBusy = busy) }

    fun setShareAdvertSuccess(success: Boolean) = mutableUiState.update { it.copy(shareAdvertSuccess = success) }

    fun setClearingMessages(clearing: Boolean) = mutableUiState.update { it.copy(isClearingMessages = clearing) }

    fun setSavingNickname(saving: Boolean) = mutableUiState.update { it.copy(isSavingNickname = saving) }

    fun setSavingAvatar(saving: Boolean) = mutableUiState.update { it.copy(isSavingAvatar = saving) }

    fun setShowBlockConfirm(show: Boolean) {
        savedStateHandle[KEY_SHOW_BLOCK_CONFIRM] = show
        mutableUiState.update { it.copy(showBlockConfirm = show) }
    }

    fun setShowDeleteConfirm(show: Boolean) {
        savedStateHandle[KEY_SHOW_DELETE_CONFIRM] = show
        mutableUiState.update { it.copy(showDeleteConfirm = show) }
    }

    fun setShowClearConfirm(show: Boolean) {
        savedStateHandle[KEY_SHOW_CLEAR_CONFIRM] = show
        mutableUiState.update { it.copy(showClearConfirm = show) }
    }

    fun setShowFullMap(show: Boolean) {
        savedStateHandle[KEY_SHOW_FULL_MAP] = show
        mutableUiState.update { it.copy(showFullMap = show) }
    }

    fun setErrorMessage(message: String?) {
        savedStateHandle[KEY_ERROR_MESSAGE] = message
        mutableUiState.update { it.copy(errorMessage = message) }
    }

    fun setPathStatus(status: String?) {
        savedStateHandle[KEY_PATH_STATUS] = status
        mutableUiState.update { it.copy(pathStatus = status) }
    }

    fun setShareAdvertStatus(status: String?) {
        savedStateHandle[KEY_SHARE_ADVERT_STATUS] = status
        mutableUiState.update { it.copy(shareAdvertStatus = status) }
    }

    suspend fun zeroHopPing(contact: ContactDto): ContactPingResult =
        pingHandler?.invoke(contact) ?: ContactPingResult.NoResponse

    override fun onCleared() {
        pathViewModel?.close()
        super.onCleared()
    }

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(
            @Assisted contactId: String,
            @Assisted savedStateHandle: SavedStateHandle,
        ): ContactDetailScreenViewModel
    }
}
