package one.meshcore.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.chat.text.LinkTarget
import one.meshcore.chat.ui.ConversationListRoot
import one.meshcore.chat.ui.PendingChatScroll
import one.meshcore.contact.displayName
import one.meshcore.contact.ui.ContactDetailScreen
import one.meshcore.contact.ui.ContactListRoot
import one.meshcore.contact.ui.DiscoveryScreen
import one.meshcore.contact.ui.WatchlistScreen
import one.meshcore.map.ui.MapScreen
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.ContactRef
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.SettingsDestination
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.navigation.ShellSheetRoute
import one.meshcore.navigation.ToolSelection
import one.meshcore.navigation.clearChatRouteIfMatching
import one.meshcore.navigation.navigateToBlockedContacts
import one.meshcore.navigation.navigateToChat
import one.meshcore.navigation.navigateToContactDetail
import one.meshcore.navigation.navigateToContactDetailFromChat
import one.meshcore.navigation.navigateToDiscovery
import one.meshcore.navigation.navigateToNewChat
import one.meshcore.navigation.navigateToWatchlist
import one.meshcore.navigation.pop
import one.meshcore.navigation.presentOverlay
import one.meshcore.navigation.pushModal
import one.meshcore.navigation.pushOverlay
import one.meshcore.navigation.reconcileSelectedChatRoute
import one.meshcore.navigation.selectSetting
import one.meshcore.navigation.showSavedHistory
import one.meshcore.remotenode.NodeAuthPurpose
import one.meshcore.room.ui.RoomDetailPane
import one.meshcore.settings.ui.BlockedContactsScreen
import one.meshcore.settings.ui.SettingsHubDetailScreen
import one.meshcore.settings.ui.SettingsHubListScreen
import one.meshcore.tools.ui.ToolsHubDetailScreen
import one.meshcore.tools.ui.ToolsHubListScreen

@Composable
internal fun ShellNodesTab(coordinator: NavigationCoordinator) {
    val showingWatchlist by coordinator.nodesShowingWatchlist.collectAsStateWithLifecycle()
    ContactListRoot(
        onContactTap = { contactId -> coordinator.navigateToContactDetail(Uuid.normalized(contactId)) },
        onSendMessage = { contactId -> coordinator.navigateToChat(Uuid.normalized(contactId)) },
        onAddContact = { coordinator.presentOverlay(ShellOverlayRoute.AddContact) },
        onShareMyContact = { coordinator.pushModal(ShellSheetRoute.ShareMyContact) },
        showingWatchlist = showingWatchlist,
        onDiscover = { coordinator.navigateToDiscovery() },
        onBlockedContacts = { coordinator.navigateToBlockedContacts() },
        onOpenWatchlist = { coordinator.navigateToWatchlist() },
    )
}

@Composable
internal fun ShellDiscoveryPane(coordinator: NavigationCoordinator) {
    DiscoveryScreen(
        onBack = { coordinator.pop(AppTab.NODES) },
    )
}

@Composable
internal fun ShellBlockedContactsPane(coordinator: NavigationCoordinator) {
    BlockedContactsScreen(
        onBack = { coordinator.pop(AppTab.NODES) },
        onContactTap = { contact -> coordinator.navigateToContactDetail(contact.id) },
    )
}

@Composable
internal fun ShellWatchlistBoard(coordinator: NavigationCoordinator) {
    WatchlistScreen(
        onSelect = { contact -> coordinator.navigateToContactDetail(contact.id) },
        onLogIn = { contact ->
            coordinator.presentOverlay(
                ShellOverlayRoute.NodeAuth(
                    contactId = contact.id.value,
                    role = RemoteNodeRole.REPEATER,
                    purpose = NodeAuthPurpose.WATCHLIST,
                ),
            )
        },
        onBack = { coordinator.pop(AppTab.NODES) },
    )
}

@Composable
internal fun ShellChatsTab(coordinator: NavigationCoordinator) {
    val selectedChat by coordinator.chatsSelectedRoute.collectAsStateWithLifecycle()
    ConversationListRoot(
        onConversationTap = { conversation ->
            coordinator.openConversation(conversation)
        },
        onStartNewChat = { contact ->
            coordinator.navigateToNewChat(
                contact.id,
                displayTitle = contact.displayName,
            )
        },
        selectedRoute = selectedChat,
        onNewChannel = { coordinator.presentOverlay(ShellOverlayRoute.ChannelOptions) },
        onConversationDeleted = { conversation ->
            coordinator.clearChatRouteIfMatching { it.matchesConversation(conversation) }
        },
        onSnapshotRefreshed = { conversations, retainingDirectContactIDs ->
            coordinator.reconcileSelectedChatRoute(retainingDirectContactIDs) { route ->
                route.refreshedPayload(conversations)
            }
        },
        onSelectSearchHit = { hit, queryTokens, conversations ->
            coordinator.openGlobalSearchHit(hit, queryTokens, conversations)
        },
    )
}

@Composable
internal fun ShellChatDetail(
    route: ChatRoute,
    coordinator: NavigationCoordinator,
    pendingScroll: PendingChatScroll,
    onLinkTap: (LinkTarget) -> Unit,
) {
    when (route) {
        is ChatRoute.Room -> RoomDetailPane(
            sessionId = route.sessionId,
            displayTitle = route.displayTitle,
            pendingScroll = pendingScroll,
            onBack = { coordinator.pop(AppTab.CHATS) },
            onOpenContactChat = { contactId -> coordinator.navigateToChat(Uuid.normalized(contactId)) },
            onLinkTap = onLinkTap,
            onOpenStatus = { contactId ->
                coordinator.pushOverlay(ShellOverlayRoute.RoomStatus(contactId))
            },
            onOpenSettings = { contactId ->
                coordinator.pushOverlay(ShellOverlayRoute.RoomSettings(contactId))
            },
        )
        else -> ChatDetailPane(
            route = route,
            pendingScroll = pendingScroll,
            onBack = { coordinator.pop(AppTab.CHATS) },
            onLinkTap = onLinkTap,
            onOpenContactChat = { contactId -> coordinator.navigateToChat(Uuid.normalized(contactId)) },
            onOpenContactInfo = { contactId ->
                coordinator.navigateToContactDetailFromChat(Uuid.normalized(contactId))
            },
        )
    }
}

@Composable
internal fun ShellContactDetail(
    contact: ContactRef,
    fromDirectChat: Boolean,
    coordinator: NavigationCoordinator,
    rootViewModel: AppRootViewModel? = null,
) {
    val resolvedId: String? = when (contact) {
        is ContactRef.ById -> contact.id.value
        is ContactRef.ByPublicKey -> {
            var lookedUp by remember(contact) { mutableStateOf<String?>(null) }
            LaunchedEffect(contact, rootViewModel) {
                lookedUp = rootViewModel?.fetchContactForActiveRadio(contact)?.id?.value
            }
            lookedUp
        }
    }
    if (resolvedId == null) {
        Box(Modifier.fillMaxSize())
        return
    }
    ContactDetailScreen(
        contactId = resolvedId,
        onBack = {
            if (fromDirectChat) {
                coordinator.pop(AppTab.CHATS)
            } else {
                coordinator.pop(AppTab.NODES)
            }
        },
        onSendMessage = { dto -> coordinator.navigateToChat(dto.id) },
        onEditPath = { dto ->
            coordinator.presentOverlay(ShellOverlayRoute.EditPath(dto.id.value))
        },
        onShare = { dto -> coordinator.pushModal(ShellSheetRoute.ShareContact(dto)) },
        onShowTelemetry = { dto ->
            contactTelemetryRoute(dto)?.let(coordinator::presentOverlay)
        },
        onShowSavedHistory = { dto -> coordinator.showSavedHistory(dto.id) },
        onJoinRoom = { dto ->
            contactNodeAuthRoute(dto, NodeAuthPurpose.JOIN)?.let(coordinator::presentOverlay)
        },
        onManagement = { dto ->
            contactNodeAuthRoute(dto, NodeAuthPurpose.MANAGE)?.let(coordinator::presentOverlay)
        },
        onRemoteCli = { dto ->
            coordinator.presentOverlay(ShellOverlayRoute.RemoteCli(dto.id.value))
        },
        showFromDirectChat = fromDirectChat,
    )
}

@Composable
internal fun ShellToolsTab() {
    ToolsHubListScreen()
}

@Composable
internal fun ShellToolsDetailTab(tool: ToolSelection) {
    ToolsHubDetailScreen(tool = tool)
}

@Composable
internal fun ShellMapTab(coordinator: NavigationCoordinator) {
    MapScreen(
        onShowTelemetry = { contact ->
            contactTelemetryRoute(contact)?.let(coordinator::presentOverlay)
        },
        onManagement = { contact ->
            contactNodeAuthRoute(contact, NodeAuthPurpose.MANAGE)?.let(coordinator::presentOverlay)
        },
        onJoinRoom = { contact ->
            contactNodeAuthRoute(contact, NodeAuthPurpose.JOIN)?.let(coordinator::presentOverlay)
        },
    )
}

@Composable
internal fun ShellSettingsTab(coordinator: NavigationCoordinator, isDeviceConnected: Boolean) {
    val selectedSetting by coordinator.selectedSetting.collectAsStateWithLifecycle()
    SettingsHubListScreen(
        selected = selectedSetting,
        onSelect = { coordinator.selectSetting(it, isDeviceConnected = isDeviceConnected) },
        onConnectDevice = { coordinator.pushModal(RadioConnectEntry.sheet) },
    )
}

@Composable
internal fun ShellSettingsDetailTab(
    setting: SettingsDestination,
    coordinator: NavigationCoordinator,
    isDeviceConnected: Boolean,
) {
    SettingsHubDetailScreen(
        selected = setting,
        onSelect = { coordinator.selectSetting(it, isDeviceConnected = isDeviceConnected) },
        onShareMyContact = { coordinator.pushModal(ShellSheetRoute.ShareMyContact) },
    )
}
