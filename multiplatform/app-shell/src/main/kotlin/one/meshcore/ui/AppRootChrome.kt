package one.meshcore.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.meshcore.chat.pathdetail.loadContacts
import one.meshcore.chat.text.HashtagChannelRef
import one.meshcore.chat.text.HashtagTapResult
import one.meshcore.chat.text.LinkTarget
import one.meshcore.chat.text.MentionTapEvaluator
import one.meshcore.chat.text.MentionTapResult
import one.meshcore.chat.text.resolveHashtagTap
import one.meshcore.chat.ui.PendingChatScroll
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.displayName
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.navigation.MeshCoreDeepLink
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.ShellSheetRoute
import one.meshcore.navigation.consumePendingScrollRequest
import one.meshcore.navigation.navigateToChannel
import one.meshcore.navigation.navigateToContactDetail
import one.meshcore.navigation.pushReplacingKind
import one.meshcore.navigation.resolveChannelTarget
import one.meshcore.navigation.resolveContactTarget

@Composable
internal fun shellNetworkOffline(viewModel: AppRootViewModel): Boolean =
    viewModel.networkOffline?.collectAsStateWithLifecycle()?.value == true

internal suspend fun resolveSendMessageRecipientName(
    request: MeshCoreDeepLink.SendMessage,
    viewModel: AppRootViewModel,
): String {
    val radio = viewModel.activePartition?.currentRadioId()
    val storedName = when (request.kind) {
        MeshCoreDeepLink.SendMessage.Kind.CONTACT -> {
            val contacts = loadContacts(viewModel.contactStore, radio)
            resolveContactTarget(request.targetId, contacts)?.displayName
        }
        MeshCoreDeepLink.SendMessage.Kind.CHANNEL -> {
            val channels = radio?.let { viewModel.activeConversationListStore()?.fetchChannels(it) }.orEmpty()
            resolveChannelTarget(request.targetId, channels)?.name
        }
    }
    return storedName?.takeIf { it.isNotBlank() } ?: request.targetId
}

internal fun formatSendMessageConfirmBody(confirmHeader: String, messageText: String): String =
    if (messageText.isBlank()) confirmHeader else "$confirmHeader\n\n$messageText"

internal fun coordinatorChatScroll(coordinator: NavigationCoordinator): PendingChatScroll = object : PendingChatScroll {
    override val requests = coordinator.pendingScrollTarget
    override fun peek() = requests.value
    override fun consume(requestID: Uuid): Boolean = coordinator.consumePendingScrollRequest(requestID)
}

internal fun CoroutineScope.handleShellLinkTap(
    target: LinkTarget,
    viewModel: AppRootViewModel,
    uiBridge: ActivityUiHost,
) {
    when (target) {
        is LinkTarget.Mention -> launch {
            openMentionLink(target, viewModel)?.let(viewModel.coordinator::pushReplacingKind)
        }
        is LinkTarget.Hashtag -> launch {
            openHashtagLink(target, viewModel)?.let(viewModel.coordinator::pushReplacingKind)
        }
        else -> dispatchLinkTap(target, viewModel, uiBridge)
    }
}

internal suspend fun openMentionLink(target: LinkTarget.Mention, viewModel: AppRootViewModel): ShellSheetRoute? {
    val contacts = loadContacts(viewModel.contactStore, viewModel.activePartition?.currentRadioId())
    return when (
        val result = MentionTapEvaluator.evaluate(
            name = target.name,
            contacts = contacts,
            connectedDeviceName = viewModel.localNodeName.value,
        )
    ) {
        is MentionTapResult.NavigateToContact -> {
            viewModel.coordinator.navigateToContactDetail(result.contact.id.value)
            null
        }
        is MentionTapResult.Picker -> ShellSheetRoute.MentionPicker(
            name = result.name,
            matches = result.matches,
            isSelfMention = result.isSelfMention,
        )
    }
}

internal suspend fun openHashtagLink(target: LinkTarget.Hashtag, viewModel: AppRootViewModel): ShellSheetRoute? {
    val radio = viewModel.activePartition?.currentRadioId()
    val result = resolveHashtagTap(rawName = target.name, hasRadio = radio != null) {
        val channels = radio?.let { viewModel.activeConversationListStore()?.fetchChannels(it) }.orEmpty()
        channels.map { HashtagChannelRef(id = it.id.value, name = it.name) }
    }
    return when (result) {
        is HashtagTapResult.OpenChannel -> {
            viewModel.coordinator.navigateToChannel(result.channelId)
            null
        }
        is HashtagTapResult.StageJoin -> ShellSheetRoute.JoinHashtagFromMessage(result.fullName)
        HashtagTapResult.Invalid -> null
    }
}

@Composable
internal fun DeviceMenuCoachMark(
    connectionState: RadioConnectionState,
    coachMarkStore: CoachMarkStore?,
    showsIndicator: Boolean,
    scope: CoroutineScope,
    modifier: Modifier = Modifier,
) {
    if (coachMarkStore == null || !showsIndicator) return
    if (!connectionState.isReady) return
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(coachMarkStore) {
        visible = !coachMarkStore.hasSeen(CoachMarkStore.DEVICE_MENU)
    }
    if (!visible) return
    CoachMarkBanner(
        title = stringResource(R.string.chats_tip_device_menu_title),
        message = stringResource(R.string.chats_tip_device_menu_message),
        onDismiss = {
            visible = false
            scope.launch { coachMarkStore.markSeen(CoachMarkStore.DEVICE_MENU) }
        },
        modifier = modifier,
    )
}
