package one.meshcore.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.channel.ui.ChannelInfoOverlayHost
import one.meshcore.contact.ui.ContactFullMapOverlayHost
import one.meshcore.core.resources.R
import one.meshcore.map.ui.rememberMapDisplayChrome
import one.meshcore.model.Uuid
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.navigation.clearChatRouteIfMatching
import one.meshcore.navigation.pushOverlay
import one.meshcore.remotenode.HistoryTimeRange
import one.meshcore.remotenode.NodeLocationFix
import one.meshcore.remotenode.NodeStatusSnapshotHistory
import one.meshcore.remotenode.ui.NeighborSnrChartContent
import one.meshcore.remotenode.ui.NodeLocationFixContent
import one.meshcore.room.ui.RoomInfoOverlayHost
import one.meshcore.runExceptionFallback
import one.meshcore.settings.ui.BackupImportOverlayHost
import one.meshcore.settings.ui.DeviceIdentityOverlayHost
import one.meshcore.settings.ui.DeviceTelemetryHistoryOverlayHost
import one.meshcore.settings.ui.OfflineRegionPickerOverlayHost
import one.meshcore.settings.ui.RegionManagementOverlayHost
import one.meshcore.tools.ui.SavedPathDetailOverlayHost
import one.meshcore.tools.ui.SavedPathsListOverlayHost
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
@Composable
internal fun ShellOverlayTypedCoverContent(
    route: ShellOverlayRoute,
    coordinator: NavigationCoordinator,
    rootViewModel: AppRootViewModel?,
    popOne: () -> Unit,
) {
    when (route) {
        is ShellOverlayRoute.ContactMap -> ContactMapCoverHost(route.contactId, rootViewModel, popOne)
        is ShellOverlayRoute.RoomInfo -> RoomInfoCoverHost(route.sessionId, coordinator, rootViewModel, popOne)
        is ShellOverlayRoute.ChannelInfo -> ChannelInfoOverlayHost(
            channel = route.channel,
            loadChannelInfo = { ref ->
                val activeRadioId = rootViewModel?.currentRadioId() ?: return@ChannelInfoOverlayHost null
                rootViewModel.channelInfoDependenciesFactory?.loadChannelInfoContext(ref, activeRadioId)
            },
            onNotifyChanged = { rootViewModel?.listInvalidationBus?.notifyChanged() },
            onDismiss = popOne,
            onManageRegions = { coordinator.pushOverlay(ShellOverlayRoute.RegionManagement) },
            onChannelDeleted = {
                val targetId = ChatRoute.Channel(route.channel).conversationId
                popOne()
                coordinator.clearChatRouteIfMatching {
                    it.conversationId == targetId
                }
            },
        )
        ShellOverlayRoute.RegionManagement -> RegionManagementOverlayHost(onDismiss = popOne)
        ShellOverlayRoute.DeviceTelemetryHistory -> DeviceTelemetryHistoryOverlayHost(onDismiss = popOne)
        is ShellOverlayRoute.NodeLocationFix -> {
            val mapChrome = rememberMapDisplayChrome(rootViewModel?.mapDisplayPreferences)
            ShellCoverScaffold(
                onDismiss = popOne,
                title = stringResource(R.string.remotenodes_remote_nodes_status_location_map_title),
            ) { innerPadding ->
                NodeLocationFixContent(
                    fix = NodeLocationFix(route.latitude, route.longitude),
                    label = route.label,
                    colorSchemePreference = resolvedMapColorScheme(rootViewModel?.mapDisplayPreferences),
                    isOffline = rootViewModel?.networkOfflineNow() == true,
                    locationService = rootViewModel?.locationService,
                    userLocation = rootViewModel?.bestAvailableUserLocation(),
                    mapStyle = mapChrome.style,
                    mapChrome = mapChrome,
                    modifier = Modifier.padding(innerPadding),
                )
            }
        }
        is ShellOverlayRoute.NeighborSnrChart -> NeighborSnrChartCoverHost(route, rootViewModel, popOne)
        ShellOverlayRoute.SavedPathsList -> SavedPathsListOverlayHost(onDismiss = popOne)
        is ShellOverlayRoute.SavedPathDetail -> SavedPathDetailOverlayHost(
            pathId = route.pathId,
            onDismiss = popOne,
        )
        is ShellOverlayRoute.DeviceIdentity -> DeviceIdentityOverlayHost(
            modeName = route.modeName,
            onDismiss = popOne,
        )
        ShellOverlayRoute.BackupImport -> BackupImportOverlayHost(onDismiss = popOne)
        is ShellOverlayRoute.OfflineRegionPicker -> OfflineRegionPickerOverlayHost(
            centerLat = route.centerLat,
            centerLon = route.centerLon,
            spanLatDeg = route.spanLatDeg,
            spanLonDeg = route.spanLonDeg,
            onDismiss = popOne,
        )
        else -> Box(Modifier.fillMaxSize())
    }
}

@Composable
private fun ContactMapCoverHost(contactId: String, rootViewModel: AppRootViewModel?, onDismiss: () -> Unit) {
    var resolved by remember(contactId) { mutableStateOf<one.meshcore.backup.ContactDto?>(null) }
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(contactId, rootViewModel) {
        val found = rootViewModel?.fetchContactForActiveRadio(Uuid.normalized(contactId))
        resolved = found
        if (found == null) currentOnDismiss()
    }
    val contact = resolved
    if (contact != null) {
        ContactFullMapOverlayHost(
            contact = contact,
            isOffline = rootViewModel?.networkOfflineNow() == true,
            onDismiss = onDismiss,
        )
    } else {
        Box(Modifier.fillMaxSize())
    }
}

@Composable
private fun RoomInfoCoverHost(
    sessionId: String,
    coordinator: NavigationCoordinator,
    rootViewModel: AppRootViewModel?,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    var resolved by remember(sessionId) { mutableStateOf<RoomMembershipDto?>(null) }
    LaunchedEffect(sessionId, rootViewModel) {
        val found = rootViewModel?.fetchRoomSessionForActiveRadio(Uuid.normalized(sessionId))
        resolved = found
        if (found == null) currentOnDismiss()
    }
    val session = resolved
    if (session != null) {
        RoomInfoOverlayHost(
            session = session,
            onDismiss = onDismiss,
            onOpenStatus = { contactId -> coordinator.pushOverlay(ShellOverlayRoute.RoomStatus(contactId)) },
            onOpenSettings = { contactId -> coordinator.pushOverlay(ShellOverlayRoute.RoomSettings(contactId)) },
            conversationListStore = { rootViewModel?.activeConversationListStore() },
            onConversationsChanged = { rootViewModel?.listInvalidationBus?.notifyChanged() },
            updateBadge = { rootViewModel?.notificationCoordinator?.updateBadge() },
            connectionState = rootViewModel?.connectionState ?: IDLE_CONNECTION_STATE,
            roomAdminService = { rootViewModel?.activeSession?.services?.roomAdminService },
            contactService = { rootViewModel?.contactService() },
            radioId = { rootViewModel?.currentRadioId() },
            scope = scope,
        )
    } else {
        Box(Modifier.fillMaxSize())
    }
}

@OptIn(ExperimentalTime::class, ExperimentalStdlibApi::class)
@Composable
private fun NeighborSnrChartCoverHost(
    route: ShellOverlayRoute.NeighborSnrChart,
    rootViewModel: AppRootViewModel?,
    onDismiss: () -> Unit,
) {
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val nowEpochSeconds = remember { Clock.System.now().epochSeconds.toDouble() }
    var historyRange by remember(route.contactId) { mutableStateOf(HistoryTimeRange.DEFAULT) }
    var loadedHistoryRange by remember(route.contactId) { mutableStateOf(HistoryTimeRange.DEFAULT) }
    var history by remember(route.contactId) {
        mutableStateOf(NodeStatusSnapshotHistory(emptyList(), hasAnyHistory = false))
    }
    LaunchedEffect(route.contactId, rootViewModel, loadedHistoryRange) {
        val contact = rootViewModel?.fetchContactForActiveRadio(Uuid.normalized(route.contactId))
        if (contact == null) {
            currentOnDismiss()
            return@LaunchedEffect
        }
        val since = loadedHistoryRange.startEpochSeconds(Clock.System.now().epochSeconds.toDouble())
        history = runExceptionFallback({ NodeStatusSnapshotHistory(emptyList(), hasAnyHistory = false) }) {
            rootViewModel.activeSession?.services?.nodeSnapshotService?.fetchSnapshotHistory(
                contact.publicKey,
                since = since,
            ) ?: NodeStatusSnapshotHistory(emptyList(), hasAnyHistory = false)
        }
    }
    val prefixBytes = remember(route.prefixHex) {
        runCatching { route.prefixHex.hexToByteArray() }.getOrDefault(ByteArray(0))
    }
    ShellCoverScaffold(onDismiss = onDismiss, title = route.neighborName) { innerPadding ->
        NeighborSnrChartContent(
            name = route.neighborName,
            prefix = prefixBytes,
            snapshots = history.snapshots,
            nowEpochSeconds = nowEpochSeconds,
            selectedRange = historyRange,
            onRangeChange = { next ->
                historyRange = next
                if (next.ordinal > loadedHistoryRange.ordinal) {
                    loadedHistoryRange = next
                }
            },
            modifier = Modifier.padding(innerPadding),
        )
    }
}
