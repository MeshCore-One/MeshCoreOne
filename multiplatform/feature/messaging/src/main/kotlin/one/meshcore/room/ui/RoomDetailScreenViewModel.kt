package one.meshcore.room.ui

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.battery.OCVPreset
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.translation.MessageLanguageCache
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.contact.UserLocation
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.ListInvalidationBus
import one.meshcore.di.RadioActionsPort
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.bestAvailableLocation
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.model.Uuid
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.quickreplies.QuickRepliesStore
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.remotenode.NodeSnapshotService
import one.meshcore.remotenode.ui.RemoteAdminWorkspaces
import one.meshcore.room.RoomAdminService
import one.meshcore.room.RoomMembershipStore
import one.meshcore.room.RoomServerService
import one.meshcore.room.fetchSession
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.ChatDisplayPreferencesStore
import one.meshcore.settings.TranslationTargetPreferencesStore

private const val KEY_SHOW_AUTH = "roomDetailShowAuth"

@Immutable
internal data class RoomDetailUiState(
    val session: RoomMembershipDto? = null,
    val loadFailed: Boolean = false,
    val showInfo: Boolean = false,
    val showAuth: Boolean = false,
    val selectedMessage: RoomMessageDto? = null,
    val sendDmRequest: RoomSendDmRequest? = null,
    val authContact: ContactDto? = null,
)

@Immutable
internal data class RoomSendDmRequest(val senderName: String, val publicKeyPrefix: ByteArray? = null) {
    override fun equals(other: Any?): Boolean = this === other ||
        (
            other is RoomSendDmRequest &&
                senderName == other.senderName &&
                publicKeyPrefix.contentEquals(other.publicKeyPrefix)
            )

    override fun hashCode(): Int = 31 * senderName.hashCode() + (publicKeyPrefix?.contentHashCode() ?: 0)
}

@Suppress("LongParameterList", "TooManyFunctions")
class RoomDetailScreenViewModel(
    val sessionId: String,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val roomServerServiceProvider: () -> RoomServerService? = { null },
    private val contactServiceProvider: () -> ContactService? = { null },
    private val radioIdProvider: () -> Uuid? = { null },
    private val conversationListStoreProvider: () -> ConversationListStore? = { null },
    private val roomAdminServiceProvider: () -> RoomAdminService? = { null },
    private val nodePasswordStoreProvider: () -> NodePasswordStore? = { null },
    private val nodeSnapshotServiceProvider: () -> NodeSnapshotService? = { null },
    private val discoveredNodeStoreProvider: () -> DiscoveredNodeStore? = { null },
    private val userLocationProvider: () -> UserLocation? = { null },
    private val replyWithQuoteProvider: () -> Boolean = { false },
    val connectionState: StateFlow<RadioConnectionState> =
        MutableStateFlow(RadioConnectionState.Disconnected.Idle),
    val localNodeName: StateFlow<String?> = MutableStateFlow(null),
    val appForeground: Flow<Unit> = emptyFlow(),
    val locationService: LocationService? = null,
    val translationTargetPreferences: TranslationTargetPreferencesStore? = null,
    val languageCache: MessageLanguageCache? = null,
    val mapDisplayPreferences: MapDisplayPreferencesStore? = null,
    val remoteAdminWorkspaces: RemoteAdminWorkspaces? = null,
    private val conversationsChangedHandler: suspend () -> Unit = {},
    private val updateBadgeHandler: suspend () -> Unit = {},
    val conversationListInvalidations: Flow<Unit> = emptyFlow(),
    private val contactStoreProvider: () -> ContactStore? = { contactServiceProvider()?.store },
    val quickRepliesStore: QuickRepliesStore? = null,
    val battery: StateFlow<BatteryInfo?> = MutableStateFlow(null),
    val batteryOcvArray: StateFlow<List<Int>> = MutableStateFlow(OCVPreset.LI_ION.ocvArray),
    val defaultFloodScopeName: StateFlow<String?> = MutableStateFlow(null),
    private val nodeCoordinateProvider: () -> LatLng? = { null },
    private val roomMembershipStore: RoomMembershipStore? = null,
) : ViewModel() {
    @Suppress("LongParameterList")
    @AssistedInject
    constructor(
        @Assisted sessionId: String,
        @Assisted savedStateHandle: SavedStateHandle,
        activePartition: ActivePartitionTracker,
        contactStore: ContactStore,
        conversationListStore: ConversationListStore,
        activeSession: ActiveSessionProvider,
        appState: AppSessionCoordinator,
        runtimeChannels: AppRuntimeChannels,
        radioActionsPort: RadioActionsPort,
        activeDeviceSettings: ActiveDeviceSettings,
        platformPorts: HostTransportCapabilities,
        notificationCoordinator: NotificationCoordinator,
        listInvalidationBus: ListInvalidationBus,
        nodePasswordStore: NodePasswordStore,
        discoveredNodeStore: DiscoveredNodeStore,
        chatDisplayPreferences: ChatDisplayPreferencesStore,
        translationTargetPreferences: TranslationTargetPreferencesStore,
        languageCache: MessageLanguageCache,
        mapDisplayPreferences: MapDisplayPreferencesStore,
        remoteAdminWorkspaces: RemoteAdminWorkspaces,
        quickRepliesStore: QuickRepliesStore,
        roomMembershipStore: RoomMembershipStore,
    ) : this(
        sessionId = sessionId,
        savedStateHandle = savedStateHandle,
        roomServerServiceProvider = { activeSession.services?.roomServerService },
        contactServiceProvider = { activeSession.services?.contactService },
        radioIdProvider = { activePartition.currentRadioId() },
        conversationListStoreProvider = {
            activeSession.services?.conversationListStore ?: conversationListStore
        },
        roomAdminServiceProvider = { activeSession.services?.roomAdminService },
        nodePasswordStoreProvider = { nodePasswordStore },
        nodeSnapshotServiceProvider = { activeSession.services?.nodeSnapshotService },
        discoveredNodeStoreProvider = { discoveredNodeStore },
        userLocationProvider = {
            bestAvailableLocation(
                phoneLocation = platformPorts.locationService?.currentLocation?.value,
                nodeLocation = activeDeviceSettings.location
                    ?.takeIf { it.hasLocation }
                    ?.let { LatLng(it.latitude, it.longitude) },
            )?.let { UserLocation(it.latitude, it.longitude) }
        },
        replyWithQuoteProvider = { chatDisplayPreferences.state.value.replyWithQuote },
        connectionState = appState.connectionState,
        localNodeName = runtimeChannels.localNodeName,
        appForeground = runtimeChannels.appForegroundEvents,
        locationService = platformPorts.locationService,
        translationTargetPreferences = translationTargetPreferences,
        languageCache = languageCache,
        mapDisplayPreferences = mapDisplayPreferences,
        remoteAdminWorkspaces = remoteAdminWorkspaces,
        conversationsChangedHandler = {
            radioActionsPort.refreshUnread()
            listInvalidationBus.notifyChanged()
        },
        updateBadgeHandler = { notificationCoordinator.updateBadge() },
        conversationListInvalidations = listInvalidationBus.invalidations,
        contactStoreProvider = { contactStore },
        quickRepliesStore = quickRepliesStore,
        battery = appState.battery,
        batteryOcvArray = appState.batteryOcvArray,
        defaultFloodScopeName = runtimeChannels.connectedDefaultFloodScopeName,
        nodeCoordinateProvider = {
            activeDeviceSettings.location
                ?.takeIf { it.hasLocation }
                ?.let { LatLng(it.latitude, it.longitude) }
        },
        roomMembershipStore = roomMembershipStore,
    )

    private val mutableUiState = MutableStateFlow(
        RoomDetailUiState(showAuth = savedStateHandle.get<Boolean>(KEY_SHOW_AUTH) == true),
    )
    internal val uiState: StateFlow<RoomDetailUiState> = mutableUiState.asStateFlow()

    fun roomServerService(): RoomServerService? = roomServerServiceProvider()

    fun contactService(): ContactService? = contactServiceProvider()

    fun contactStore(): ContactStore? = contactStoreProvider()

    fun radioId(): Uuid? = radioIdProvider()

    fun conversationListStore(): ConversationListStore? = conversationListStoreProvider()

    fun roomAdminService(): RoomAdminService? = roomAdminServiceProvider()

    fun nodePasswordStore(): NodePasswordStore? = nodePasswordStoreProvider()

    fun nodeSnapshotService(): NodeSnapshotService? = nodeSnapshotServiceProvider()

    fun discoveredNodeStore(): DiscoveredNodeStore? = discoveredNodeStoreProvider()

    fun userLocation(): UserLocation? = userLocationProvider()

    fun replyWithQuote(): Boolean = replyWithQuoteProvider()

    fun nodeCoordinate(): LatLng? = nodeCoordinateProvider()

    suspend fun onConversationsChanged() = conversationsChangedHandler()

    suspend fun updateBadge() = updateBadgeHandler()

    internal suspend fun loadSession(
        expectedServer: RoomServerService?,
        expectedStore: ConversationListStore?,
        expectedRadioId: Uuid?,
    ) {
        val resolved = resolveRoomSession(expectedServer, expectedStore, expectedRadioId)
        currentCoroutineContext().ensureActive()
        if (roomServerService() !== expectedServer ||
            conversationListStore() !== expectedStore ||
            radioId() != expectedRadioId
        ) {
            return
        }
        mutableUiState.update { current ->
            val updatedSession = resolved
                ?.takeIf { it.id == Uuid.normalized(sessionId) && it.radioID == expectedRadioId }
                ?: current.session
            current.copy(session = updatedSession, loadFailed = updatedSession == null)
        }
    }

    internal suspend fun refreshSessionIfMatches(
        expectedServer: RoomServerService?,
        expectedStore: ConversationListStore?,
        expectedRadioId: Uuid?,
    ) {
        val refreshed = resolveRoomSession(expectedServer, expectedStore, expectedRadioId) ?: return
        if (refreshed.id == Uuid.normalized(sessionId) && refreshed.radioID == expectedRadioId) {
            mutableUiState.update { it.copy(session = refreshed) }
        }
    }

    private suspend fun resolveRoomSession(
        roomServerService: RoomServerService?,
        conversationListStore: ConversationListStore?,
        radioId: Uuid?,
    ): RoomMembershipDto? {
        val id = Uuid.normalized(sessionId)
        val fromService = roomServerService?.fetchSession(id)
        if (fromService != null) return fromService
        val fromList = if (radioId != null) {
            conversationListStore?.fetchRoomMemberships(radioId)?.firstOrNull { it.id == id }
        } else {
            null
        }
        return fromList ?: roomMembershipStore?.fetchMembershipById(id)
    }

    fun resetSessionForRadio() {
        mutableUiState.update { it.copy(session = null, loadFailed = false) }
    }

    fun setShowInfo(show: Boolean) {
        mutableUiState.update { it.copy(showInfo = show) }
    }

    fun selectMessage(message: RoomMessageDto?) {
        mutableUiState.update { it.copy(selectedMessage = message) }
    }

    internal fun setSendDmRequest(request: RoomSendDmRequest?) {
        mutableUiState.update { it.copy(sendDmRequest = request) }
    }

    suspend fun openAuth(session: RoomMembershipDto) {
        val contact = resolveRoomContact(::radioId, ::contactStore, session)
        mutableUiState.update { it.copy(authContact = contact) }
        setShowAuth(true)
    }

    fun onAuthenticated(session: RoomMembershipDto) {
        mutableUiState.update { it.copy(session = session) }
        setShowAuth(false)
    }

    fun setShowAuth(show: Boolean) {
        savedStateHandle[KEY_SHOW_AUTH] = show
        mutableUiState.update { it.copy(showAuth = show) }
    }

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(@Assisted sessionId: String, @Assisted savedStateHandle: SavedStateHandle): RoomDetailScreenViewModel
    }
}
