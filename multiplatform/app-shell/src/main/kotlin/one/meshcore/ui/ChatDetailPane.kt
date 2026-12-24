package one.meshcore.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import one.meshcore.chat.ChatConstants
import one.meshcore.chat.ChatThreadRenderState
import one.meshcore.chat.ComposerState
import one.meshcore.chat.text.LinkTarget
import one.meshcore.chat.ui.ChatThreadRoot
import one.meshcore.chat.ui.ChatThreadScreen
import one.meshcore.chat.ui.ChatThreadScreenDependencies
import one.meshcore.chat.ui.ChatThreadScreenState
import one.meshcore.chat.ui.ChatThreadScreenViewModel
import one.meshcore.chat.ui.LocalPendingChatScroll
import one.meshcore.chat.ui.PendingChatScroll
import one.meshcore.chat.ui.forConversation
import one.meshcore.chat.ui.idleChatThreadActions
import one.meshcore.navigation.ChatRoute

@Composable
fun ChatDetailPane(
    route: ChatRoute,
    pendingScroll: PendingChatScroll,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onLinkTap: (LinkTarget) -> Unit = {},
    onOpenContactChat: (String) -> Unit = {},
    onOpenContactInfo: (String) -> Unit = {},
) {
    val viewModel = assistedMetroViewModel<ChatThreadScreenViewModel, ChatThreadScreenViewModel.Factory>(
        key = "chat-detail:${route.conversationId}",
    ) { extras ->
        create(route, extras.createSavedStateHandle())
    }
    val destination by viewModel.destination.collectAsStateWithLifecycle()
    val rebindGeneration by viewModel.rebindGeneration.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel, route) {
        viewModel.updateRoute(route)
    }

    val pendingTitle = route.displayTitle?.takeIf { it.isNotBlank() }.orEmpty()
    val resolved = destination
    if (resolved == null) {
        ChatThreadScreen(
            screenState = ChatThreadScreenState(
                thread = ChatThreadRenderState.EMPTY,
                composer = ComposerState(maxBytes = ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES),
                title = pendingTitle,
                isReady = false,
                isEncrypted = false,
            ),
            actions = idleChatThreadActions(onBack),
            modifier = modifier,
            dependencies = ChatThreadScreenDependencies(onLinkTap = onLinkTap),
        )
        return
    }

    val conversationScroll = remember(pendingScroll, route.conversationId) {
        pendingScroll.forConversation(route.conversationId)
    }
    CompositionLocalProvider(LocalPendingChatScroll provides conversationScroll) {
        key(resolved.conversationID, rebindGeneration) {
            ChatThreadRoot(
                viewModel = viewModel,
                conversationID = resolved.conversationID,
                title = resolved.title.ifBlank { pendingTitle },
                onBack = onBack,
                modifier = modifier,
                onLinkTap = onLinkTap,
                channel = resolved.channel,
                contact = resolved.contact,
                onOpenContactChat = onOpenContactChat,
                onOpenContactInfo = onOpenContactInfo,
            )
        }
    }
}
