package one.meshcore.ui

import android.content.Context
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.battery.BatteryOcv
import one.meshcore.battery.OCVPreset
import one.meshcore.billing.EntitlementStore
import one.meshcore.channel.ChannelInfoDependenciesFactory
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.Conversation
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.DraftStore
import one.meshcore.chat.translation.MessageLanguageCache
import one.meshcore.cli.CliRemoteTarget
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.BleScanController
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.ConnectionActions
import one.meshcore.connection.ConnectionAlert
import one.meshcore.connection.ConnectionUiState
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.StatusPillState
import one.meshcore.connection.TransportType
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.contact.UserLocation
import one.meshcore.contact.displayName
import one.meshcore.contact.getContactByID
import one.meshcore.core.resources.R
import one.meshcore.di.AppClock
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.ListInvalidationBus
import one.meshcore.di.RadioActionsPort
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.bestAvailableLocation
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.navigation.ContactRef
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.PendingExternalUrl
import one.meshcore.navigation.ShellSheetRoute
import one.meshcore.navigation.removeModal
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.onboarding.OnboardingStateStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.MeshError
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.remotenode.PUBLIC_KEY_PREFIX_LENGTH
import one.meshcore.remotenode.RemoteFloodFallback
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.addressingPrefix
import one.meshcore.remotenode.isAdmin
import one.meshcore.remotenode.toMeshError
import one.meshcore.remotenode.ui.NodeAuthViewModel
import one.meshcore.remotenode.ui.NodeCliViewModel
import one.meshcore.remotenode.ui.NodeTelemetryViewModel
import one.meshcore.remotenode.ui.RemoteAdminWorkspaces
import one.meshcore.remotenode.ui.SensorSettingsViewModel
import one.meshcore.remotenode.ui.resolveNodeAuthErrorText
import one.meshcore.remotenode.ui.resolveNodeCliMessages
import one.meshcore.remotenode.ui.resolveRemoteNodeErrorText
import one.meshcore.room.RoomMembershipStore
import one.meshcore.room.fetchSession
import one.meshcore.session.RadioSettingsCommandController
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.DemoModeStore
import one.meshcore.settings.TranslationTargetPreferencesStore
import one.meshcore.settings.ui.NodeConfigImportWorkspace
import one.meshcore.theme.AppearancePreferencesStore
import one.meshcore.ui.meshseq.MeshSeqPlaybackController
import one.meshcore.whatsnew.WhatsNewStore

private const val KEY_NAVIGATION_STATE = "appRootNavigationStateJson"

@Suppress("LongParameterList", "TooManyFunctions")
class AppRootViewModel(
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    val coordinator: NavigationCoordinator,
    val onboarding: OnboardingStateStore,
    val preferences: PreferencesStore,
    val bleScan: BleScanController,
    val actions: ConnectionActions,
    initialOnboardingComplete: Boolean? = false,
    private val resolveOnboardingComplete: suspend () -> Boolean = { initialOnboardingComplete ?: false },
    val statusPill: StateFlow<StatusPillState> = MutableStateFlow(StatusPillState.Hidden),
    val battery: StateFlow<BatteryInfo?> = MutableStateFlow(null),
    val batteryOcvArray: StateFlow<List<Int>> = MutableStateFlow(OCVPreset.LI_ION.ocvArray),
    val connectionState: StateFlow<RadioConnectionState> = MutableStateFlow(RadioConnectionState.Disconnected.Idle),
    val transportType: StateFlow<TransportType?> = MutableStateFlow(null),
    val connectionAlert: StateFlow<ConnectionAlert?> = MutableStateFlow(null),
    val shouldShowConnectPicker: StateFlow<Boolean> = MutableStateFlow(false),
    val settingsStartupReadsAllowed: StateFlow<Boolean> = MutableStateFlow(false),
    val unreadCount: StateFlow<Int> = MutableStateFlow(0),
    val localNodeName: StateFlow<String?> = MutableStateFlow(null),
    val radioClientRepeat: StateFlow<Boolean> = MutableStateFlow(false),
    val networkOffline: StateFlow<Boolean>? = null,
    val companionDevices: CompanionDeviceRegistry? = null,
    val appearancePreferences: AppearancePreferencesStore? = null,
    val mapDisplayPreferences: MapDisplayPreferencesStore? = null,
    val whatsNewStore: WhatsNewStore? = null,
    val coachMarkStore: CoachMarkStore? = null,
    val billingEnabled: Boolean = false,
    val entitlementStore: EntitlementStore? = null,
    val nodeConfigImportWorkspace: NodeConfigImportWorkspace? = null,
    val draftStore: DraftStore? = null,
    val meshSeqPlayback: MeshSeqPlaybackController? = null,
    val connectionUi: ConnectionUiState? = null,
    val radioSettingsController: RadioSettingsCommandController? = null,
    val radioActionsPort: RadioActionsPort? = null,
    val activeSession: ActiveSessionProvider? = null,
    val activePartition: ActivePartitionTracker? = null,
    val runtimeChannels: AppRuntimeChannels? = null,
    val pendingExternalUrl: PendingExternalUrl? = null,
    val clock: AppClock? = null,
    val contactStore: ContactStore? = null,
    private val storedConversationListStore: ConversationListStore? = null,
    val listInvalidationBus: ListInvalidationBus? = null,
    val appContext: Context? = null,
    val demoModeStore: DemoModeStore? = null,
    val locationService: LocationService? = null,
    val activeDeviceSettings: ActiveDeviceSettings? = null,
    val remoteAdminWorkspaces: RemoteAdminWorkspaces? = null,
    val discoveredNodeStore: DiscoveredNodeStore? = null,
    val nodePasswordStore: NodePasswordStore? = null,
    val roomMembershipStore: RoomMembershipStore? = null,
    val notificationCoordinator: NotificationCoordinator? = null,
    val translationTargetPreferences: TranslationTargetPreferencesStore? = null,
    val languageCache: MessageLanguageCache? = null,
    val channelInfoDependenciesFactory: ChannelInfoDependenciesFactory? = null,
    val appForeground: Flow<Unit> = emptyFlow(),
    val clearWatchlistFailureAndRefresh: (ContactDto) -> Unit = {},
) : ViewModel() {
    @AssistedInject
    constructor(
        @Assisted savedStateHandle: SavedStateHandle,
        appContext: Context,
        coordinator: NavigationCoordinator,
        onboarding: OnboardingStateStore,
        preferences: PreferencesStore,
        appState: AppSessionCoordinator,
        connectionUi: ConnectionUiState,
        runtimeChannels: AppRuntimeChannels,
        hostTransport: HostTransportCapabilities,
        radioSettingsController: RadioSettingsCommandController,
        radioActionsPort: RadioActionsPort,
        activePartition: ActivePartitionTracker,
        activeSession: ActiveSessionProvider,
        pendingExternalUrl: PendingExternalUrl,
        clock: AppClock,
        contactStore: ContactStore,
        conversationListStore: ConversationListStore,
        listInvalidationBus: ListInvalidationBus,
        appearancePreferences: AppearancePreferencesStore,
        mapDisplayPreferences: MapDisplayPreferencesStore,
        whatsNewStore: WhatsNewStore,
        coachMarkStore: CoachMarkStore,
        entitlementStore: EntitlementStore,
        nodeConfigImportWorkspace: NodeConfigImportWorkspace,
        draftStore: DraftStore,
        meshSeqPlayback: MeshSeqPlaybackController,
        demoModeStore: DemoModeStore,
        activeDeviceSettings: ActiveDeviceSettings,
        remoteAdminWorkspaces: RemoteAdminWorkspaces,
        discoveredNodeStore: DiscoveredNodeStore,
        nodePasswordStore: NodePasswordStore,
        roomMembershipStore: RoomMembershipStore,
        notificationCoordinator: NotificationCoordinator,
        translationTargetPreferences: TranslationTargetPreferencesStore,
        languageCache: MessageLanguageCache,
        channelInfoDependenciesFactory: ChannelInfoDependenciesFactory,
    ) : this(
        savedStateHandle = savedStateHandle,
        coordinator = coordinator,
        onboarding = onboarding,
        preferences = preferences,
        bleScan = hostTransport.bleScanController,
        actions = appState,
        initialOnboardingComplete = null,
        resolveOnboardingComplete = {
            preferences.getBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING) == true
        },
        statusPill = appState.statusPill,
        battery = appState.battery,
        batteryOcvArray = appState.batteryOcvArray,
        connectionState = appState.connectionState,
        transportType = appState.transportType,
        connectionAlert = connectionUi.connectionAlert,
        shouldShowConnectPicker = connectionUi.shouldShowConnectPicker,
        settingsStartupReadsAllowed = appState.settingsStartupReadsAllowed,
        unreadCount = runtimeChannels.unreadCount,
        localNodeName = runtimeChannels.localNodeName,
        radioClientRepeat = runtimeChannels.clientRepeat,
        networkOffline = hostTransport.isOfflineFlow,
        companionDevices = hostTransport.companionDeviceRegistry,
        appearancePreferences = appearancePreferences,
        mapDisplayPreferences = mapDisplayPreferences,
        whatsNewStore = whatsNewStore,
        coachMarkStore = coachMarkStore,
        billingEnabled = hostTransport.isBillingEnabled,
        entitlementStore = entitlementStore,
        nodeConfigImportWorkspace = nodeConfigImportWorkspace,
        draftStore = draftStore,
        meshSeqPlayback = meshSeqPlayback,
        connectionUi = connectionUi,
        radioSettingsController = radioSettingsController,
        radioActionsPort = radioActionsPort,
        activeSession = activeSession,
        activePartition = activePartition,
        runtimeChannels = runtimeChannels,
        pendingExternalUrl = pendingExternalUrl,
        clock = clock,
        contactStore = contactStore,
        storedConversationListStore = conversationListStore,
        listInvalidationBus = listInvalidationBus,
        appContext = appContext,
        demoModeStore = demoModeStore,
        locationService = hostTransport.locationService,
        activeDeviceSettings = activeDeviceSettings,
        remoteAdminWorkspaces = remoteAdminWorkspaces,
        discoveredNodeStore = discoveredNodeStore,
        nodePasswordStore = nodePasswordStore,
        roomMembershipStore = roomMembershipStore,
        notificationCoordinator = notificationCoordinator,
        translationTargetPreferences = translationTargetPreferences,
        languageCache = languageCache,
        channelInfoDependenciesFactory = channelInfoDependenciesFactory,
        appForeground = runtimeChannels.appForegroundEvents,
        clearWatchlistFailureAndRefresh = appState.watchlistRefresh::clearFailureAndRefresh,
    )

    private val _initialOnboardingComplete = MutableStateFlow(initialOnboardingComplete)
    val initialOnboardingComplete: StateFlow<Boolean?> = _initialOnboardingComplete.asStateFlow()

    init {
        savedStateHandle.get<String>(KEY_NAVIGATION_STATE)?.let { savedJson ->
            coordinator.seedSavedNavigationJson(
                raw = savedJson,
                isConnected = connectionState.value.isConnected,
            )
        }
        viewModelScope.launch {
            coordinator.navigationStateJsonFlow().collect { json ->
                savedStateHandle[KEY_NAVIGATION_STATE] = json
            }
        }
        if (_initialOnboardingComplete.value == null) {
            viewModelScope.launch {
                _initialOnboardingComplete.value = resolveOnboardingComplete()
            }
        }
    }

    fun activeConversationListStore(): ConversationListStore? =
        activeSession?.services?.conversationListStore ?: storedConversationListStore

    fun currentRadioId(): Uuid? = activePartition?.currentRadioId()

    fun contactService(): ContactService? = activeSession?.services?.contactService

    fun effectiveContactStore(): ContactStore? = contactStore ?: contactService()?.store

    fun networkOfflineNow(): Boolean = networkOffline?.value == true

    fun bestAvailableUserLocation(): UserLocation? = bestAvailableUserLocation(
        locationService = locationService,
        nodeLocationSnapshot = activeDeviceSettings?.location,
    )

    suspend fun fetchContactForActiveRadio(id: Uuid): ContactDto? {
        val activeRadioId = currentRadioId() ?: return null
        val found = contactStore?.fetchContact(id) ?: contactService()?.getContactByID(id)
        return found?.takeIf { it.radioID == activeRadioId }
    }

    suspend fun fetchContactForActiveRadio(contact: ContactRef): ContactDto? = when (contact) {
        is ContactRef.ById -> fetchContactForActiveRadio(contact.id)
        is ContactRef.ByPublicKey -> {
            val activeRadioId = currentRadioId()
            val keyBytes = decodeHex(contact.publicKeyHex)
            if (activeRadioId != null && keyBytes != null) {
                effectiveContactStore()?.fetchContact(activeRadioId, keyBytes)
            } else {
                null
            }
        }
    }

    suspend fun fetchRoomSessionForActiveRadio(id: Uuid): RoomMembershipDto? {
        val activeRadioId = currentRadioId() ?: return null
        val found = activeSession?.services?.roomServerService?.fetchSession(id)
            ?: roomMembershipStore?.fetchMembershipById(id)
        return found?.takeIf { it.radioID == activeRadioId }
    }

    private data class AuthCacheKey(
        val contactId: Uuid,
        val radioId: Uuid,
        val publicKeyHash: Int,
        val role: RemoteNodeRole,
        val requireAdmin: Boolean,
    )

    private data class ContactCacheKey(val contactId: Uuid, val radioId: Uuid, val publicKeyHash: Int)

    private data class RemoteCliCacheKey(val contactId: Uuid, val radioId: Uuid, val displayName: String)

    private data class SensorCacheKey(val sessionId: Uuid, val radioId: Uuid)

    private var cachedAuthKey: AuthCacheKey? = null
    private var cachedAuthModel: NodeAuthViewModel? = null
    private var cachedTelemetryKey: ContactCacheKey? = null
    private var cachedTelemetryModel: NodeTelemetryViewModel? = null
    private var cachedRemoteCliKey: RemoteCliCacheKey? = null
    private var cachedRemoteCliModel: NodeCliViewModel? = null
    private var cachedSensorKey: SensorCacheKey? = null
    private var cachedSensorTarget: MutableStateFlow<RemoteAdminTargetDto>? = null
    private var cachedSensorModels: Pair<SensorSettingsViewModel, NodeCliViewModel>? = null

    private fun servicesForRadio(radioId: Uuid) = activeSession?.services?.takeIf { it.activeRadioId == radioId }

    fun authViewModelFor(
        contact: ContactDto,
        role: RemoteNodeRole,
        requireAdmin: Boolean = true,
        fallbackContext: Context? = null,
    ): NodeAuthViewModel {
        val key = AuthCacheKey(contact.id, contact.radioID, contact.publicKey.contentHashCode(), role, requireAdmin)
        val existing = cachedAuthModel
        if (existing != null && cachedAuthKey == key) return existing
        existing?.close()
        cachedAuthKey = key
        val ctx = appContext ?: fallbackContext
        return NodeAuthViewModel(
            scope = viewModelScope,
            contact = contact,
            role = role,
            requireAdmin = requireAdmin,
            dependencies = NodeAuthViewModel.Dependencies(
                repeaterAdminService = { servicesForRadio(contact.radioID)?.repeaterAdminService },
                roomServerService = { servicesForRadio(contact.radioID)?.roomServerService },
                sensorAdminService = { servicesForRadio(contact.radioID)?.sensorAdminService },
                passwordStore = { nodePasswordStore },
                contactService = { servicesForRadio(contact.radioID)?.contactService },
                radioId = { currentRadioId() },
                isRadioConnected = {
                    connectionState.value.isConnected && activeSession?.radioId == contact.radioID
                },
                discoveredNodeStore = { discoveredNodeStore },
                errorText = { error ->
                    ctx?.let { resolveNodeAuthErrorText(it.localizedForAppLocale(), error) } ?: error.message.orEmpty()
                },
                userLocation = {
                    bestAvailableLocation(
                        phoneLocation = locationService?.currentLocation?.value,
                        nodeLocation = activeDeviceSettings?.location
                            ?.takeIf { it.hasLocation }
                            ?.let { LatLng(it.latitude, it.longitude) },
                    )?.let { UserLocation(it.latitude, it.longitude) }
                },
                pathFallbackEnabled = { RemoteFloodFallback.isEnabled(preferences) },
                contactStore = { contactStore },
            ),
        ).also { cachedAuthModel = it }
    }

    fun telemetryViewModelFor(contact: ContactDto): NodeTelemetryViewModel {
        val key = ContactCacheKey(contact.id, contact.radioID, contact.publicKey.contentHashCode())
        val existing = cachedTelemetryModel
        if (existing != null && cachedTelemetryKey == key) return existing
        existing?.close()
        cachedTelemetryKey = key
        val prefix = contact.publicKey.addressingPrefix()
        return NodeTelemetryViewModel(
            scope = viewModelScope,
            publicKey = contact.publicKey,
            dependencies = NodeTelemetryViewModel.Dependencies(
                requestTelemetry = { { publicKey -> requestContactTelemetry(contact.radioID, publicKey) } },
                expectedPrefix = prefix.takeIf { it.size == PUBLIC_KEY_PREFIX_LENGTH },
                ocvValues = BatteryOcv.activeArray(contact),
            ),
        ).also { cachedTelemetryModel = it }
    }

    private suspend fun requestContactTelemetry(radioId: Uuid, publicKey: ByteArray): TelemetryResponse {
        val services = servicesForRadio(radioId) ?: throw MeshError.NotConnected
        return try {
            services.requestTelemetry(publicKey, MeshRequestPriority.INTERACTIVE)
        } catch (error: MeshBridgeException) {
            throw error.toMeshError()
        }
    }

    fun remoteCliViewModelFor(contact: ContactDto, fallbackContext: Context? = null): NodeCliViewModel {
        val name = contact.displayName
        val key = RemoteCliCacheKey(contact.id, contact.radioID, name)
        val existing = cachedRemoteCliModel
        if (existing != null && cachedRemoteCliKey == key) return existing
        existing?.close()
        cachedRemoteCliKey = key
        val ctx = requireNotNull(appContext ?: fallbackContext)
        return NodeCliViewModel(
            scope = viewModelScope,
            sessionName = name,
            messages = {
                val radioBanner = ctx.getString(R.string.remotenodes_remote_nodes_node_cli_radio_banner)
                resolveNodeCliMessages(ctx).copy(
                    bannerConnected = { targetName -> formatTemplate(radioBanner, listOf(targetName)) },
                )
            },
            dependencies = NodeCliViewModel.Dependencies(
                repeaterAdminService = { null },
                sessionId = { null },
                remoteTarget = CliRemoteTarget.RADIO,
                sendRawCommand = { command, timeout ->
                    if (activeSession?.radioId != contact.radioID) throw RemoteNodeError.NotConnected
                    val port = radioActionsPort ?: throw RemoteNodeError.NotConnected
                    try {
                        port.sendRadioCliCommand(contact.publicKey, command, timeout)
                    } catch (_: RemoteNodeError.Timeout) {
                        val noReply = formatTemplate(
                            ctx.getString(R.string.remotenodes_remote_nodes_node_cli_radio_no_reply),
                            listOf(name),
                        )
                        throw RemoteCliTimeoutException(noReply)
                    }
                },
            ),
        ).also { cachedRemoteCliModel = it }
    }

    fun sensorSessionModelsFor(
        ready: RemoteAdminTargetDto,
        fallbackContext: Context? = null,
    ): Pair<SensorSettingsViewModel, NodeCliViewModel> {
        val key = SensorCacheKey(ready.id, ready.radioID)
        val existing = cachedSensorModels
        if (existing != null && cachedSensorKey == key) {
            cachedSensorTarget?.value = ready
            return existing
        }
        existing?.let { (settings, cli) ->
            settings.close()
            cli.close()
        }
        val targetState = MutableStateFlow(ready)
        cachedSensorKey = key
        cachedSensorTarget = targetState
        val ctx = requireNotNull(appContext ?: fallbackContext)
        val settings = SensorSettingsViewModel(
            scope = viewModelScope,
            sessionId = ready.id,
            dependencies = SensorSettingsViewModel.Dependencies(
                sensorAdminService = { servicesForRadio(ready.radioID)?.sensorAdminService },
                isSessionAuthorized = {
                    val current = targetState.value
                    current.isConnected &&
                        current.isAdmin &&
                        servicesForRadio(ready.radioID) != null &&
                        connectionState.value.isReady
                },
                errorText = { error ->
                    resolveRemoteNodeErrorText(ctx, error)
                        ?: ctx.getString(R.string.contacts_common_error_occurred)
                },
            ),
        )
        val cli = NodeCliViewModel(
            scope = viewModelScope,
            sessionName = ready.name,
            messages = { resolveNodeCliMessages(ctx) },
            dependencies = NodeCliViewModel.Dependencies(
                repeaterAdminService = { null },
                sessionId = { ready.id },
                sendRawCommand = settings::sendRawCommand,
                remoteTarget = CliRemoteTarget.SENSOR,
            ),
        )
        return (settings to cli).also { cachedSensorModels = it }
    }

    override fun onCleared() {
        cachedAuthModel?.close()
        cachedAuthModel = null
        cachedAuthKey = null
        cachedTelemetryModel?.close()
        cachedTelemetryModel = null
        cachedTelemetryKey = null
        cachedRemoteCliModel?.close()
        cachedRemoteCliModel = null
        cachedRemoteCliKey = null
        cachedSensorModels?.let { (settings, cli) ->
            settings.close()
            cli.close()
        }
        cachedSensorModels = null
        cachedSensorTarget = null
        cachedSensorKey = null
        super.onCleared()
    }

    suspend fun stageSharedTextDraftAndOpen(conversation: Conversation, text: String) {
        val conversationId = when (conversation) {
            is Conversation.Direct -> ChatConversationID.dm(
                radioID = conversation.contact.radioID,
                contactID = conversation.contact.id,
            )
            is Conversation.Channel -> ChatConversationID.channel(
                radioID = conversation.channel.radioID,
                channelID = conversation.channel.id,
            )
            is Conversation.Room -> null
        }
        if (conversationId != null) {
            draftStore?.setDraft(text, conversationId)
        }
        coordinator.removeModal { it is ShellSheetRoute.ShareTextPicker }
        coordinator.openConversation(conversation)
    }

    @AssistedFactory
    @ViewModelAssistedFactoryKey(AppRootViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): AppRootViewModel = create(extras.createSavedStateHandle())

        fun create(@Assisted savedStateHandle: SavedStateHandle): AppRootViewModel
    }
}

private class RemoteCliTimeoutException(message: String) : Exception(message)
