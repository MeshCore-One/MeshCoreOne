package one.meshcore.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import one.meshcore.backup.ContactDto
import one.meshcore.contact.contactType
import one.meshcore.core.resources.R
import one.meshcore.map.ui.rememberMapDisplayChrome
import one.meshcore.model.RemoteNodeRole
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.navigation.dismissOverlays
import one.meshcore.navigation.navigateToRoom
import one.meshcore.navigation.presentOverlay
import one.meshcore.remotenode.NodeAuthPurpose
import one.meshcore.remotenode.PostLoginDestination
import one.meshcore.remotenode.TelemetryHistoryDemo
import one.meshcore.remotenode.fromContactType
import one.meshcore.remotenode.isAdmin
import one.meshcore.remotenode.postLoginDestination
import one.meshcore.remotenode.ui.NodeAuthenticationSheet
import one.meshcore.remotenode.ui.NodeCliScreen
import one.meshcore.remotenode.ui.NodeManagementSurface
import one.meshcore.remotenode.ui.NodeStatusScreen
import one.meshcore.remotenode.ui.NodeStatusViewModel
import one.meshcore.remotenode.ui.RepeaterSurfaceViewModel
import one.meshcore.remotenode.ui.SensorSettingsScreen
import one.meshcore.remotenode.ui.TelemetryOverviewScreen
import one.meshcore.remotenode.ui.rememberLiveRoutePathContact
import one.meshcore.remotenode.ui.rememberNodeCliMessages
import one.meshcore.remotenode.ui.withDeviceHashSize
import kotlin.time.ExperimentalTime

internal fun contactAuthRoute(contact: ContactDto, purpose: NodeAuthPurpose): ShellOverlayRoute.NodeAuth? {
    val role = RemoteNodeRole.fromContactType(contact.contactType) ?: return null
    return ShellOverlayRoute.NodeAuth(contact.id.value, role, purpose)
}

@Composable
internal fun ShellNodeOverlays(
    route: ShellOverlayRoute,
    contact: ContactDto,
    coordinator: NavigationCoordinator,
    rootViewModel: AppRootViewModel?,
    dismiss: () -> Unit,
) {
    when (route) {
        is ShellOverlayRoute.NodeAuth -> NodeAuthOverlay(
            route = route,
            contact = contact,
            coordinator = coordinator,
            rootViewModel = rootViewModel,
            dismiss = dismiss,
        )

        is ShellOverlayRoute.NodeStatus -> NodeStatusSheetHost(
            contact = contact,
            rootViewModel = rootViewModel,
            onDismiss = dismiss,
            onConnect = {
                contactAuthRoute(contact, NodeAuthPurpose.TELEMETRY)?.let(coordinator::presentOverlay)
            },
        )

        is ShellOverlayRoute.TelemetryHistory -> TelemetryHistorySheetHost(
            contact = contact,
            kindName = route.kindName,
            onDismiss = dismiss,
            rootViewModel = rootViewModel,
        )

        is ShellOverlayRoute.NodeTelemetry -> NodeTelemetrySheetHost(
            contact = contact,
            onDismiss = dismiss,
            rootViewModel = rootViewModel,
        )

        is ShellOverlayRoute.NodeCli -> NodeCliSheetHost(
            contact = contact,
            rootViewModel = rootViewModel,
            onDismiss = dismiss,
            onConnect = {
                contactAuthRoute(contact, NodeAuthPurpose.MANAGE)?.let(coordinator::presentOverlay)
            },
        )

        is ShellOverlayRoute.NodeSettings -> NodeSettingsSheetHost(
            contact = contact,
            rootViewModel = rootViewModel,
            onDismiss = dismiss,
            onConnect = {
                contactAuthRoute(contact, NodeAuthPurpose.MANAGE)?.let(coordinator::presentOverlay)
            },
        )

        is ShellOverlayRoute.RemoteCli -> RemoteCliSheetHost(
            contact = contact,
            rootViewModel = rootViewModel,
            onDismiss = dismiss,
        )

        is ShellOverlayRoute.SensorSettings -> SensorSettingsSheetHost(
            contact = contact,
            rootViewModel = rootViewModel,
            onDismiss = dismiss,
            onConnect = {
                contactAuthRoute(contact, NodeAuthPurpose.MANAGE)?.let(coordinator::presentOverlay)
            },
        )

        is ShellOverlayRoute.RoomStatus -> RoomStatusSheetHost(
            contact = contact,
            rootViewModel = rootViewModel,
            onDismiss = dismiss,
            onConnect = {
                coordinator.presentOverlay(
                    ShellOverlayRoute.NodeAuth(
                        contactId = contact.id.value,
                        role = RemoteNodeRole.ROOM_SERVER,
                        purpose = NodeAuthPurpose.TELEMETRY,
                    ),
                )
            },
        )

        is ShellOverlayRoute.RoomSettings -> RoomSettingsSheetHost(
            contact = contact,
            rootViewModel = rootViewModel,
            onDismiss = dismiss,
            onConnect = {
                coordinator.presentOverlay(
                    ShellOverlayRoute.NodeAuth(
                        contactId = contact.id.value,
                        role = RemoteNodeRole.ROOM_SERVER,
                        purpose = NodeAuthPurpose.MANAGE,
                    ),
                )
            },
        )

        else -> Unit
    }
}

@Composable
internal fun NodeAuthOverlay(
    route: ShellOverlayRoute.NodeAuth,
    contact: ContactDto,
    coordinator: NavigationCoordinator,
    rootViewModel: AppRootViewModel? = null,
    dismiss: () -> Unit,
) {
    val appContext = LocalContext.current.applicationContext
    val authViewModel = rootViewModel?.authViewModelFor(
        contact = contact,
        role = route.role,
        requireAdmin = route.purpose == NodeAuthPurpose.MANAGE || route.purpose == NodeAuthPurpose.WATCHLIST,
        fallbackContext = appContext,
    ) ?: return
    NodeAuthenticationSheet(
        viewModel = authViewModel,
        contact = contact,
        role = route.role,
        customTitle = if (route.purpose == NodeAuthPurpose.TELEMETRY) {
            stringResource(R.string.contacts_detail_telemetry_access)
        } else {
            null
        },
        onSuccess = { authenticated ->
            when (postLoginDestination(route.role, authenticated.isAdmin, route.purpose)) {
                PostLoginDestination.ROOM -> {
                    coordinator.navigateToRoom(authenticated.id.value)
                    coordinator.dismissOverlays()
                }
                PostLoginDestination.SETTINGS ->
                    coordinator.presentOverlay(
                        when (route.role) {
                            RemoteNodeRole.ROOM_SERVER -> ShellOverlayRoute.RoomSettings(contact.id.value)
                            RemoteNodeRole.SENSOR -> ShellOverlayRoute.SensorSettings(contact.id.value)
                            RemoteNodeRole.REPEATER -> ShellOverlayRoute.NodeSettings(contact.id.value)
                        },
                    )
                PostLoginDestination.STATUS ->
                    coordinator.presentOverlay(
                        when (route.role) {
                            RemoteNodeRole.ROOM_SERVER -> ShellOverlayRoute.RoomStatus(contact.id.value)
                            RemoteNodeRole.SENSOR -> ShellOverlayRoute.NodeTelemetry(contact.id.value)
                            RemoteNodeRole.REPEATER -> ShellOverlayRoute.NodeStatus(contact.id.value)
                        },
                    )
                PostLoginDestination.DISMISS -> {
                    rootViewModel.clearWatchlistFailureAndRefresh(contact)
                    coordinator.dismissOverlays()
                }
            }
        },
        onDismiss = dismiss,
    )
}

@OptIn(ExperimentalTime::class)
@Composable
internal fun NodeStatusSheetHost(
    contact: ContactDto,
    rootViewModel: AppRootViewModel? = null,
    onDismiss: () -> Unit,
    onConnect: () -> Unit,
) {
    val session = rememberRepeaterSession(contact) { rootViewModel?.activeSession?.services?.repeaterAdminService }
    val demoChrome = rememberMapDisplayChrome(rootViewModel?.mapDisplayPreferences)
    ConnectedSessionSheet(
        title = stringResource(R.string.remotenodes_remote_nodes_status_title),
        session = session,
        onDismiss = onDismiss,
        onConnect = onConnect,
        missing = { innerPadding ->
            val demoHistory = rootViewModel?.demoModeStore?.isEnabled?.collectAsStateWithLifecycle()?.value == true
            if (demoHistory) {
                TelemetryOverviewScreen(
                    snapshots = TelemetryHistoryDemo.sampleSnapshots(
                        nodePublicKey = contact.publicKey,
                        nowEpochSeconds = kotlin.time.Clock.System.now().epochSeconds.toDouble(),
                    ),
                    nowEpochSeconds = kotlin.time.Clock.System.now().epochSeconds.toDouble(),
                    modifier = Modifier.padding(innerPadding),
                    mapColorSchemePreference = resolvedMapColorScheme(rootViewModel.mapDisplayPreferences),
                    isOffline = rootViewModel.networkOfflineNow(),
                    locationService = rootViewModel.locationService,
                    userLocation = rootViewModel.bestAvailableUserLocation(),
                    mapChrome = demoChrome,
                    mapStyle = demoChrome.style,
                )
            } else {
                NotConnectedPlaceholder(
                    onConnect = onConnect,
                    modifier = Modifier.padding(innerPadding),
                )
            }
        },
    ) { ready, innerPadding ->
        val surfaceViewModel: RepeaterSurfaceViewModel = assistedMetroViewModel()
        val demoHistory = surfaceViewModel.isDemoHistoryEnabled()
        val scope = rememberCoroutineScope()
        val publicKeyHash = ready.publicKey.contentHashCode()
        val currentSnapshotService = surfaceViewModel.nodeSnapshotService()
        val invalidations = surfaceViewModel.contactListInvalidations
        val statusViewModel =
            surfaceViewModel.workspaces?.family(ready)?.repeaterStatus()
                ?: remember(ready.id, ready.radioID, publicKeyHash) {
                    NodeStatusViewModel(
                        scope = scope,
                        session = ready,
                        dependencies = NodeStatusViewModel.Dependencies(
                            repeaterAdminService = { surfaceViewModel.repeaterAdminService() },
                            nodeSnapshotService = { surfaceViewModel.nodeSnapshotService() },
                            contactService = { surfaceViewModel.contactService() },
                            radioId = { surfaceViewModel.radioId() },
                            isRadioConnected = { surfaceViewModel.isRadioConnected() },
                        ).withDeviceHashSize { surfaceViewModel.deviceHashSize() },
                    )
                }
        DisposableEffect(statusViewModel) {
            onDispose { if (surfaceViewModel.workspaces == null) statusViewModel.close() }
        }
        val statusState by statusViewModel.state.collectAsStateWithLifecycle()
        var liveSnapshots by remember(ready.id, ready.radioID, publicKeyHash, currentSnapshotService) {
            mutableStateOf<List<one.meshcore.backup.NodeStatusSnapshotDto>>(emptyList())
        }
        LaunchedEffect(
            ready.id,
            publicKeyHash,
            currentSnapshotService,
            statusState.statusLoaded,
            statusState.neighborsLoaded,
        ) {
            liveSnapshots = currentSnapshotService?.fetchSnapshots(ready.publicKey).orEmpty()
        }
        NodeStatusScreen(
            viewModel = statusViewModel,
            session = ready,
            telemetrySnapshots = liveSnapshots,
            useDemoTelemetryHistory = demoHistory && liveSnapshots.isEmpty(),
            contactId = contact.id.value,
            modifier = Modifier.padding(innerPadding),
            routePathContact = rememberLiveRoutePathContact(
                seed = contact,
                session = ready,
                contactService = surfaceViewModel.contactService,
                invalidations = invalidations,
            ),
            surfaceViewModel = surfaceViewModel,
        )
    }
}

@Composable
internal fun NodeSettingsSheetHost(
    contact: ContactDto,
    rootViewModel: AppRootViewModel? = null,
    onDismiss: () -> Unit,
    onConnect: () -> Unit,
) {
    val session = rememberRepeaterSession(contact) { rootViewModel?.activeSession?.services?.repeaterAdminService }
    ConnectedSessionSheet(
        title = stringResource(R.string.remotenodes_remote_nodes_settings_title),
        session = session,
        onDismiss = onDismiss,
        onConnect = onConnect,
    ) { ready, innerPadding ->
        NodeManagementSurface(
            session = ready,
            routePathContact = contact,
            modifier = Modifier.padding(innerPadding),
        )
    }
}

@Composable
internal fun NodeCliSheetHost(
    contact: ContactDto,
    rootViewModel: AppRootViewModel? = null,
    onDismiss: () -> Unit,
    onConnect: () -> Unit,
) {
    val session = rememberRepeaterSession(contact) { rootViewModel?.activeSession?.services?.repeaterAdminService }
    val messages = rememberNodeCliMessages()
    val currentMessages by rememberUpdatedState(messages)
    ConnectedSessionSheet(
        title = stringResource(R.string.tools_cli),
        session = session,
        onDismiss = onDismiss,
        onConnect = onConnect,
    ) { ready, innerPadding ->
        val cliViewModel =
            rootViewModel?.remoteAdminWorkspaces?.cli(ready, currentMessages) ?: return@ConnectedSessionSheet
        LaunchedEffect(cliViewModel, messages) { cliViewModel.refreshLocalizedCopy() }
        NodeCliScreen(viewModel = cliViewModel, modifier = Modifier.padding(innerPadding))
    }
}

@Composable
internal fun SensorSettingsSheetHost(
    contact: ContactDto,
    rootViewModel: AppRootViewModel? = null,
    onDismiss: () -> Unit,
    onConnect: () -> Unit,
) {
    val appContext = LocalContext.current.applicationContext
    val session = rememberSensorSession(contact) { rootViewModel?.activeSession?.services?.sensorAdminService }
    val radioReady = (rootViewModel?.connectionState ?: IDLE_CONNECTION_STATE)
        .collectAsStateWithLifecycle()
        .value
        .isReady
    ConnectedSessionSheet(
        title = stringResource(R.string.remotenodes_remote_nodes_sensor_title),
        session = session,
        onDismiss = onDismiss,
        onConnect = onConnect,
    ) { ready, innerPadding ->
        val (settings, cli) = rootViewModel?.sensorSessionModelsFor(ready, fallbackContext = appContext)
            ?: return@ConnectedSessionSheet
        LaunchedEffect(cli) { cli.refreshLocalizedCopy() }
        SensorSettingsScreen(
            viewModel = settings,
            cliViewModel = cli,
            isSessionAuthorized = ready.isConnected && ready.isAdmin && radioReady,
            modifier = Modifier.padding(innerPadding),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RemoteCliSheetHost(contact: ContactDto, rootViewModel: AppRootViewModel? = null, onDismiss: () -> Unit) {
    val appContext = LocalContext.current.applicationContext
    val cliViewModel = rootViewModel?.remoteCliViewModelFor(contact, fallbackContext = appContext) ?: return
    LaunchedEffect(cliViewModel) { cliViewModel.refreshLocalizedCopy() }
    Scaffold(
        topBar = {
            AppNestedTopBar(
                title = stringResource(R.string.contacts_detail_remote_cli),
                onBack = onDismiss,
            )
        },
    ) { innerPadding ->
        NodeCliScreen(viewModel = cliViewModel, modifier = Modifier.padding(innerPadding))
    }
}
