package one.meshcore.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ChatScrollDeliveryMode
import one.meshcore.chat.Conversation
import one.meshcore.chat.GlobalMessageSearchHit
import one.meshcore.chat.SearchConversationKind
import one.meshcore.chat.matchesChatRoute
import one.meshcore.chat.text.LinkTarget
import one.meshcore.contact.contactType
import one.meshcore.model.ContactType
import one.meshcore.model.RemoteNodeRole
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.navigation.navigateToChannel
import one.meshcore.navigation.navigateToChat
import one.meshcore.navigation.navigateToMap
import one.meshcore.navigation.navigateToRoom
import one.meshcore.remotenode.NodeAuthPurpose
import one.meshcore.remotenode.fromContactType
import one.meshcore.settings.PersistentLogger
import one.meshcore.ui.ActivityUiHost

internal fun contactTelemetryRoute(contact: ContactDto): ShellOverlayRoute? = when (contact.contactType) {
    ContactType.CHAT -> ShellOverlayRoute.NodeTelemetry(contact.id.value)
    else -> contactNodeAuthRoute(contact, NodeAuthPurpose.TELEMETRY)
}

internal fun contactNodeAuthRoute(contact: ContactDto, purpose: NodeAuthPurpose): ShellOverlayRoute? =
    RemoteNodeRole.fromContactType(contact.contactType)?.let { role ->
        ShellOverlayRoute.NodeAuth(contact.id.value, role, purpose)
    }

internal fun dispatchLinkTap(target: LinkTarget, viewModel: AppRootViewModel, uiBridge: ActivityUiHost) {
    when (target) {
        is LinkTarget.Coordinate -> viewModel.coordinator.navigateToMap(target.latitude, target.longitude)
        is LinkTarget.MeshCoreLink -> viewModel.pendingExternalUrl?.submit(target.url)
        is LinkTarget.Web -> uiBridge.openExternalUrl(target.url)
        is LinkTarget.Mention, is LinkTarget.Hashtag -> Unit
    }
}

internal fun ChatRoute.matchesConversation(conversation: Conversation): Boolean = conversation.matchesChatRoute(this)

internal fun ChatRoute.refreshedPayload(conversations: List<Conversation>): ChatRoute? {
    val match = conversations.firstOrNull { matchesConversation(it) } ?: return null
    return when (this) {
        is ChatRoute.Direct -> copy(displayTitle = match.displayName)
        is ChatRoute.Channel -> copy(displayTitle = match.displayName)
        is ChatRoute.Room -> copy(
            displayTitle = match.displayName,
            isConnected = (match as Conversation.Room).session.isConnected,
        )
    }
}

internal fun NavigationCoordinator.openConversation(conversation: Conversation) = when (conversation) {
    is Conversation.Direct -> navigateToChat(
        conversation.id.value,
        displayTitle = conversation.displayName,
    )
    is Conversation.Channel -> navigateToChannel(
        conversation.id.value,
        displayTitle = conversation.displayName,
    )
    is Conversation.Room -> navigateToRoom(
        conversation.id.value,
        displayTitle = conversation.displayName,
        isConnected = conversation.session.isConnected,
    )
}

internal fun NavigationCoordinator.openGlobalSearchHit(
    hit: GlobalMessageSearchHit,
    queryTokens: List<String>,
    conversations: List<Conversation>,
) = when (hit.conversationKind) {
    SearchConversationKind.DIRECT -> navigateToChat(
        contactId = hit.conversationID.value,
        scrollToMessageId = hit.id.value,
        displayTitle = hit.conversationTitle,
        deliveryMode = ChatScrollDeliveryMode.CENTERED_WINDOW,
        highlightTokens = queryTokens,
    )
    SearchConversationKind.CHANNEL -> navigateToChannel(
        channelId = hit.conversationID.value,
        scrollToMessageId = hit.id.value,
        displayTitle = hit.conversationTitle,
        deliveryMode = ChatScrollDeliveryMode.CENTERED_WINDOW,
        highlightTokens = queryTokens,
    )
    SearchConversationKind.ROOM -> {
        val room = conversations
            .filterIsInstance<Conversation.Room>()
            .firstOrNull { it.id == hit.conversationID }
        navigateToRoom(
            sessionId = hit.conversationID.value,
            displayTitle = hit.conversationTitle,
            isConnected = room?.session?.isConnected == true,
            scrollToMessageId = hit.id.value,
            allowDisconnectedHistory = true,
            highlightTokens = queryTokens,
        )
    }
}

@Suppress("TooGenericExceptionCaught")
internal fun CoroutineScope.launchDisconnectAction(block: suspend () -> Unit) {
    launch {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            PersistentLogger(this, category = "ConnectionManager")
                .warning("Disconnect action failed: ${error::class.simpleName}")
        }
    }
}
