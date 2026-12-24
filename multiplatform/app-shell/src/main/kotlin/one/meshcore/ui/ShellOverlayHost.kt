package one.meshcore.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import one.meshcore.backup.ContactDto
import one.meshcore.channel.ui.ChannelOptionsSheet
import one.meshcore.chat.text.LinkTarget
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.ui.AddContactRoot
import one.meshcore.contact.ui.ContactScanRoot
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.navigation.navigateToChannel
import one.meshcore.navigation.navigateToContactDetail
import one.meshcore.navigation.navigateToRoom
import one.meshcore.navigation.presentOverlay
import one.meshcore.pathedit.PathManagementViewModel
import one.meshcore.pathedit.ui.PathEditingSheet

internal val IDLE_CONNECTION_STATE: StateFlow<RadioConnectionState> =
    MutableStateFlow(RadioConnectionState.Disconnected.Idle)

@Composable
internal fun ShellOverlayContent(
    route: ShellOverlayRoute,
    coordinator: NavigationCoordinator,
    popOne: () -> Unit,
    dismissAll: () -> Unit,
    onLinkTap: (LinkTarget) -> Unit,
    rootViewModel: AppRootViewModel? = null,
) {
    val uiBridge = LocalActivityUiHost.current
    val overlayScope = rememberCoroutineScope()
    when (route) {
        ShellOverlayRoute.UnderlyingShell -> Box(Modifier.fillMaxSize())

        ShellOverlayRoute.ChannelOptions -> {
            val channelProviders = remember(rootViewModel, uiBridge, overlayScope) {
                rememberShellChannelFlowProviders(
                    channelService = { rootViewModel?.activeSession?.services?.channelService },
                    radioId = { rootViewModel?.activePartition?.currentRadioId() },
                    maxChannels = { rootViewModel?.runtimeChannels?.maxChannelsCap?.value },
                    uiBridge = uiBridge,
                    scope = overlayScope,
                )
            }
            ChannelOptionsSheet(
                providers = channelProviders,
                onDismiss = {
                    rootViewModel?.listInvalidationBus?.notifyChanged()
                    popOne()
                },
                onChannelChanged = { channel ->
                    popOne()
                    coordinator.navigateToChannel(channel.id.value)
                },
            )
        }

        ShellOverlayRoute.AddContact -> {
            AddContactRoot(
                contactService = { rootViewModel?.contactService() },
                radioId = { rootViewModel?.currentRadioId() },
                isRadioConnected = { rootViewModel?.connectionState?.value?.isConnected == true },
                maxContacts = { rootViewModel?.runtimeChannels?.maxContactsCap?.value },
                now = { rootViewModel?.clock?.nowEpochSeconds()?.toLong() ?: 0L },
                onScanRequested = { coordinator.presentOverlay(ShellOverlayRoute.ScanContact) },
                onCancel = dismissAll,
                onAdded = dismissAll,
                readClipboard = uiBridge::readClipboard,
                contactStore = { rootViewModel?.effectiveContactStore() },
                onViewExisting = { existing ->
                    dismissAll()
                    coordinator.navigateToContactDetail(existing.id.value)
                },
            )
        }

        ShellOverlayRoute.ScanContact -> {
            ContactScanRoot(
                contactService = { rootViewModel?.contactService() },
                radioId = { rootViewModel?.currentRadioId() },
                isRadioConnected = { rootViewModel?.connectionState?.value?.isConnected == true },
                maxContacts = { rootViewModel?.runtimeChannels?.maxContactsCap?.value },
                now = { rootViewModel?.clock?.nowEpochSeconds()?.toLong() ?: 0L },
                onScanned = { contact ->
                    dismissAll()
                    coordinator.navigateToContactDetail(contact.id.value)
                },
                onBack = popOne,
                scanner = uiBridge.contactScanner ?: { _, _, _ -> },
                onOpenSettings = uiBridge::openAppSettings,
                onScanSuccess = uiBridge::scanHaptic,
                contactStore = { rootViewModel?.effectiveContactStore() },
            )
        }

        is ShellOverlayRoute.RoomAuth -> {
            RoomAuthSheetHost(
                sessionId = route.sessionId,
                rootViewModel = rootViewModel,
                onSuccess = { authenticated ->
                    popOne()
                    rootViewModel?.listInvalidationBus?.notifyChanged()
                    coordinator.navigateToRoom(authenticated.id.value)
                },
                onDismiss = popOne,
            )
        }

        is ShellOverlayRoute.EditPath -> ResolvedContactOverlay(
            contactId = route.contactId,
            rootViewModel = rootViewModel,
            onMissing = popOne,
        ) { contact ->
            EditPathOverlayContent(
                contact = contact,
                onDismiss = dismissAll,
            )
        }

        is ShellOverlayRoute.RoomConversation -> ResolvedContactOverlay(
            contactId = route.contactId,
            rootViewModel = rootViewModel,
            onMissing = popOne,
        ) { contact ->
            RoomConversationSheetHost(
                contact = contact,
                coordinator = coordinator,
                rootViewModel = rootViewModel,
                onDismiss = dismissAll,
                onLinkTap = onLinkTap,
            )
        }

        is ShellOverlayRoute.NodeAuth,
        is ShellOverlayRoute.NodeStatus,
        is ShellOverlayRoute.TelemetryHistory,
        is ShellOverlayRoute.NodeTelemetry,
        is ShellOverlayRoute.NodeCli,
        is ShellOverlayRoute.RemoteCli,
        is ShellOverlayRoute.NodeSettings,
        is ShellOverlayRoute.SensorSettings,
        is ShellOverlayRoute.RoomStatus,
        is ShellOverlayRoute.RoomSettings,
        -> ResolvedContactOrDetailOverlay(route, coordinator, rootViewModel, popOne)

        is ShellOverlayRoute.ContactMap,
        is ShellOverlayRoute.RoomInfo,
        is ShellOverlayRoute.ChannelInfo,
        ShellOverlayRoute.RegionManagement,
        ShellOverlayRoute.DeviceTelemetryHistory,
        is ShellOverlayRoute.NodeLocationFix,
        is ShellOverlayRoute.NeighborSnrChart,
        ShellOverlayRoute.SavedPathsList,
        is ShellOverlayRoute.SavedPathDetail,
        is ShellOverlayRoute.DeviceIdentity,
        ShellOverlayRoute.BackupImport,
        is ShellOverlayRoute.OfflineRegionPicker,
        -> ShellOverlayTypedCoverContent(route, coordinator, rootViewModel, popOne)
    }
}

@Composable
private fun ResolvedContactOrDetailOverlay(
    route: ShellOverlayRoute,
    coordinator: NavigationCoordinator,
    rootViewModel: AppRootViewModel?,
    popOne: () -> Unit,
) {
    val contactId = when (route) {
        is ShellOverlayRoute.NodeAuth -> route.contactId
        is ShellOverlayRoute.NodeStatus -> route.contactId
        is ShellOverlayRoute.TelemetryHistory -> route.contactId
        is ShellOverlayRoute.NodeTelemetry -> route.contactId
        is ShellOverlayRoute.NodeCli -> route.contactId
        is ShellOverlayRoute.RemoteCli -> route.contactId
        is ShellOverlayRoute.NodeSettings -> route.contactId
        is ShellOverlayRoute.SensorSettings -> route.contactId
        is ShellOverlayRoute.RoomStatus -> route.contactId
        is ShellOverlayRoute.RoomSettings -> route.contactId
        else -> null
    }
    if (contactId != null) {
        ResolvedContactOverlay(contactId, rootViewModel, popOne) { contact ->
            ShellNodeOverlays(route, contact, coordinator, rootViewModel, popOne)
        }
    }
}

@Composable
private fun ResolvedContactOverlay(
    contactId: String,
    rootViewModel: AppRootViewModel?,
    onMissing: () -> Unit,
    content: @Composable (ContactDto) -> Unit,
) {
    var resolved by remember(contactId) { mutableStateOf<ContactDto?>(null) }
    var settled by remember(contactId) { mutableStateOf(false) }
    val currentOnMissing by rememberUpdatedState(onMissing)
    LaunchedEffect(contactId, rootViewModel) {
        val found = rootViewModel?.fetchContactForActiveRadio(Uuid.normalized(contactId))
        resolved = found
        settled = true
        if (found == null) currentOnMissing()
    }
    val contact = resolved
    if (contact != null && settled) {
        content(contact)
    } else {
        Box(Modifier.fillMaxSize())
    }
}

@Composable
private fun EditPathOverlayContent(contact: ContactDto, onDismiss: () -> Unit) {
    val pathViewModel = assistedMetroViewModel<PathManagementViewModel, PathManagementViewModel.Factory>(
        key = "edit-path:${contact.id.value}:${contact.radioID.value}:${contact.publicKey.contentHashCode()}",
    ) {
        create(contact.id.value)
    }
    PathEditingSheet(
        viewModel = pathViewModel,
        contact = contact,
        onDismiss = onDismiss,
    )
}
