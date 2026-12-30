package one.meshcore.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.chat.translation.TranslationTargetPreference
import one.meshcore.chat.translation.platformPreferredLanguage
import one.meshcore.chat.translation.presentMessageTranslation
import one.meshcore.chat.ui.TranslationOfferConfig
import one.meshcore.contact.contactType
import one.meshcore.core.resources.R
import one.meshcore.mecp.MECPCatalog
import one.meshcore.mecp.currentMecpLanguage
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.navigation.pushOverlay
import one.meshcore.remotenode.NodeAuthPurpose
import one.meshcore.remotenode.disconnect
import one.meshcore.remotenode.fromContactType
import one.meshcore.remotenode.ui.NodeAuthenticationSheet
import one.meshcore.room.fetchSession
import one.meshcore.room.ui.RoomConversationScreen
import one.meshcore.room.ui.RoomConversationViewModel
import one.meshcore.room.ui.RoomManagementSurface
import one.meshcore.room.ui.RoomStatusScreen
import one.meshcore.room.ui.RoomStatusViewModel
import one.meshcore.room.ui.bindServicesChanged
import one.meshcore.room.ui.loadRoomAuthContact
import one.meshcore.room.ui.onEnterForeground
import one.meshcore.room.ui.roomStatus
import one.meshcore.settings.TranslationTargetPreferences
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RoomConversationSheetHost(
    contact: ContactDto,
    coordinator: NavigationCoordinator,
    rootViewModel: AppRootViewModel? = null,
    onDismiss: () -> Unit,
    onLinkTap: (one.meshcore.chat.text.LinkTarget) -> Unit = {},
) {
    val session = rememberRoomSession(contact) { rootViewModel?.activeSession?.services?.roomServerService }
    val fallbackLocalNodeName = remember { MutableStateFlow<String?>(null) }
    val connectionStateFlow = rootViewModel?.connectionState ?: IDLE_CONNECTION_STATE
    val localNodeNameFlow = rootViewModel?.localNodeName ?: fallbackLocalNodeName
    val openAuth = {
        val role = RemoteNodeRole.fromContactType(contact.contactType) ?: RemoteNodeRole.ROOM_SERVER
        coordinator.pushOverlay(
            ShellOverlayRoute.NodeAuth(contact.id.value, role, NodeAuthPurpose.JOIN),
        )
    }
    val roomTitle = ((session as? ConnectedSessionLoad.Ready)?.session?.name ?: contact.name)
        .ifEmpty { stringResource(R.string.remotenodes_remote_nodes_room_info_title) }
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppNestedTopBar(
                title = roomTitle,
                onBack = onDismiss,
                actions = {
                    if (
                        session is ConnectedSessionLoad.Ready &&
                        rootViewModel?.activeSession?.services?.roomAdminService != null
                    ) {
                        AppIconButton(
                            icon = AppIcons.Settings,
                            contentDescription = stringResource(
                                R.string.remotenodes_remote_nodes_room_settings_title,
                            ),
                            onClick = {
                                coordinator.pushOverlay(
                                    ShellOverlayRoute.RoomSettings(contact.id.value),
                                )
                            },
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        when (val resolved = session) {
            ConnectedSessionLoad.Loading -> LoadingCenter(Modifier.padding(innerPadding))
            ConnectedSessionLoad.Missing -> NotConnectedPlaceholder(
                onConnect = openAuth,
                modifier = Modifier.padding(innerPadding),
            )
            is ConnectedSessionLoad.Ready -> {
                val radioConnection by connectionStateFlow.collectAsStateWithLifecycle()
                val radioReady = radioConnection.isReady
                val roomViewModel = assistedMetroViewModel<
                    RoomConversationViewModel,
                    RoomConversationViewModel.Factory,
                    >(
                    key = "room-conversation:${resolved.session.id.value}:" +
                        "${resolved.session.radioID.value}:${resolved.session.publicKey.contentHashCode()}",
                ) {
                    create(resolved.session, trackActiveNotifications = false)
                }
                LaunchedEffect(roomViewModel, connectionStateFlow) {
                    roomViewModel.bindServicesChanged(connectionStateFlow)
                }
                val appForeground = rootViewModel?.appForeground
                LaunchedEffect(roomViewModel, appForeground) {
                    appForeground?.collect { roomViewModel.onEnterForeground() }
                }
                val localNodeName by localNodeNameFlow.collectAsStateWithLifecycle()
                val platformUiBridge = LocalActivityUiHost.current
                val translationPrefs by (
                    rootViewModel?.translationTargetPreferences?.state
                        ?: remember { MutableStateFlow(TranslationTargetPreferences()) }
                    ).collectAsStateWithLifecycle()
                val mecpLanguage = currentMecpLanguage()
                val preferredLanguageCode = remember(translationPrefs.languageRawValue) {
                    TranslationTargetPreference(translationPrefs.languageRawValue)
                        .resolvedLanguageCode(platformPreferredLanguage())
                }
                val translationOffer = remember(
                    translationPrefs.translationOffersEnabled,
                    preferredLanguageCode,
                    rootViewModel?.languageCache,
                ) {
                    TranslationOfferConfig(
                        enabled = translationPrefs.translationOffersEnabled,
                        preferredLanguageCode = preferredLanguageCode,
                        languageCache = rootViewModel?.languageCache,
                    )
                }
                RoomConversationScreen(
                    viewModel = roomViewModel,
                    onConnect = openAuth,
                    onLinkTap = onLinkTap,
                    localNodeName = localNodeName,
                    radioReady = radioReady,
                    translationOffer = translationOffer,
                    onTranslate = { item ->
                        val presented = MECPCatalog.presentedReading(item.text, mecpLanguage)
                        presentMessageTranslation(
                            preferences = translationPrefs,
                            text = presented.display,
                            presentSystemTranslation = platformUiBridge::presentSystemTranslation,
                        )
                    },
                    modifier = Modifier.padding(innerPadding),
                )
            }
        }
    }
}

@Composable
internal fun RoomAuthSheetHost(
    sessionId: String,
    rootViewModel: AppRootViewModel? = null,
    onSuccess: (RoomMembershipDto) -> Unit,
    onDismiss: () -> Unit,
) {
    val currentRoomService = rootViewModel?.activeSession?.services?.roomServerService
    val currentContactStore = rootViewModel?.contactStore
    val appContext = LocalContext.current.applicationContext
    var lookup by remember(sessionId, currentRoomService, currentContactStore, rootViewModel) {
        mutableStateOf<RoomAuthLookup>(RoomAuthLookup.Loading)
    }
    LaunchedEffect(sessionId, currentRoomService, currentContactStore, rootViewModel) {
        val activeRadioId = rootViewModel?.currentRadioId()
        val contact = if (activeRadioId == null) {
            null
        } else {
            loadRoomAuthContact(
                fetchSession = {
                    rootViewModel.fetchRoomSessionForActiveRadio(Uuid.normalized(sessionId))
                },
                fetchContact = { session ->
                    currentContactStore?.fetchContact(session.radioID, session.publicKey)
                        ?.takeIf { it.radioID == activeRadioId }
                },
            )
        }
        lookup = if (contact != null) RoomAuthLookup.Ready(contact) else RoomAuthLookup.Missing
    }
    when (val resolved = lookup) {
        RoomAuthLookup.Loading -> LoadingCenter()
        RoomAuthLookup.Missing -> Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(NOT_CONNECTED_SPACING, Alignment.CenterVertically),
            ) {
                Icon(
                    painter = painterResource(ROOM_AUTH_NOT_FOUND_ICON),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
                )
                Text(
                    stringResource(R.string.chats_room_auth_not_found_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    stringResource(R.string.chats_room_auth_not_found_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.chats_common_ok))
            }
        }
        is RoomAuthLookup.Ready -> {
            val authViewModel = rootViewModel?.authViewModelFor(
                contact = resolved.contact,
                role = RemoteNodeRole.ROOM_SERVER,
                fallbackContext = appContext,
            ) ?: return
            NodeAuthenticationSheet(
                viewModel = authViewModel,
                contact = resolved.contact,
                role = RemoteNodeRole.ROOM_SERVER,
                onSuccess = { authenticated ->
                    if (authenticated is one.meshcore.remotenode.ui.AuthenticatedRemoteNode.Room) {
                        onSuccess(authenticated.membership)
                    }
                },
                onDismiss = onDismiss,
                hideNodeDetails = true,
            )
        }
    }
}

private sealed interface RoomAuthLookup {
    data object Loading : RoomAuthLookup
    data object Missing : RoomAuthLookup
    data class Ready(val contact: ContactDto) : RoomAuthLookup
}

@Composable
internal fun RoomStatusSheetHost(
    contact: ContactDto,
    rootViewModel: AppRootViewModel? = null,
    onDismiss: () -> Unit,
    onConnect: () -> Unit,
) {
    val session = rememberRoomSession(contact) { rootViewModel?.activeSession?.services?.roomServerService }
    val connectionStateFlow = rootViewModel?.connectionState ?: IDLE_CONNECTION_STATE
    ConnectedSessionSheet(
        title = stringResource(R.string.remotenodes_remote_nodes_room_status_title),
        session = session,
        onDismiss = onDismiss,
        onConnect = onConnect,
    ) { ready, innerPadding ->
        val scope = rememberCoroutineScope()
        val roomStatusViewModel =
            rootViewModel?.remoteAdminWorkspaces?.family(ready)?.roomStatus()
                ?: remember(ready.id, ready.radioID, ready.publicKey.contentHashCode()) {
                    RoomStatusViewModel(
                        scope = scope,
                        target = one.meshcore.backup.RemoteAdminTargetDto(
                            id = ready.id,
                            radioID = ready.radioID,
                            publicKey = ready.publicKey,
                            name = ready.name,
                            role = RemoteNodeRole.ROOM_SERVER,
                            latitude = ready.latitude,
                            longitude = ready.longitude,
                            isConnected = ready.isConnected,
                            permissionLevel = ready.permissionLevel,
                            lastConnectedDate = ready.lastConnectedDate,
                        ),
                        dependencies = RoomStatusViewModel.Dependencies(
                            roomAdminService = { rootViewModel?.activeSession?.services?.roomAdminService },
                            nodeSnapshotService = { rootViewModel?.activeSession?.services?.nodeSnapshotService },
                            contactService = { rootViewModel?.contactService() },
                            radioId = { rootViewModel?.currentRadioId() },
                            isRadioConnected = { connectionStateFlow.value.isConnected },
                        ),
                    )
                }
        RoomStatusScreen(
            viewModel = roomStatusViewModel,
            session = ready,
            modifier = Modifier.padding(innerPadding),
            isRadioReady = connectionStateFlow.collectAsStateWithLifecycle().value.isReady,
            mapColorSchemePreference = resolvedMapColorScheme(rootViewModel?.mapDisplayPreferences),
            isOffline = rootViewModel?.networkOfflineNow() == true,
            locationService = rootViewModel?.locationService,
            userLocation = rootViewModel?.bestAvailableUserLocation(),
            mapDisplayPreferences = rootViewModel?.mapDisplayPreferences,
            contactId = contact.id.value,
        )
    }
}

@Composable
internal fun RoomSettingsSheetHost(
    contact: ContactDto,
    rootViewModel: AppRootViewModel? = null,
    onDismiss: () -> Unit,
    onConnect: () -> Unit,
) {
    val session = rememberRoomSession(contact) { rootViewModel?.activeSession?.services?.roomServerService }
    val connectionStateFlow = rootViewModel?.connectionState ?: IDLE_CONNECTION_STATE
    ConnectedSessionSheet(
        title = stringResource(R.string.remotenodes_remote_nodes_room_settings_title),
        session = session,
        onDismiss = onDismiss,
        onConnect = onConnect,
    ) { ready, innerPadding ->
        RoomManagementSurface(
            workspaces = rootViewModel?.remoteAdminWorkspaces,
            session = ready,
            roomAdminService = { rootViewModel?.activeSession?.services?.roomAdminService },
            locationService = rootViewModel?.locationService,
            isRadioReady = connectionStateFlow.collectAsStateWithLifecycle().value.isReady,
            isRadioConnected = { connectionStateFlow.value.isConnected },
            nodeSnapshotService = { rootViewModel?.activeSession?.services?.nodeSnapshotService },
            contactService = { rootViewModel?.contactService() },
            radioId = { rootViewModel?.currentRadioId() },
            mapColorSchemePreference = resolvedMapColorScheme(rootViewModel?.mapDisplayPreferences),
            isOffline = rootViewModel?.networkOfflineNow() == true,
            userLocation = rootViewModel?.bestAvailableUserLocation(),
            mapDisplayPreferences = rootViewModel?.mapDisplayPreferences,
            contactId = contact.id.value,
            onRebootDisconnect = {
                rootViewModel?.activeSession?.services?.remoteNodeService?.disconnect(ready.id)
            },
            modifier = Modifier.padding(innerPadding),
        )
    }
}

internal val ROOM_AUTH_NOT_FOUND_ICON get() = AppIcons.Warning
