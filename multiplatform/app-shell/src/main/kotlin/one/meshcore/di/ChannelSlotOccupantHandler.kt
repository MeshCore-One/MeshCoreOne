package one.meshcore.di

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import one.meshcore.channel.ChannelSlotOccupantChanged
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.shouldCloseOpenChannelChat
import one.meshcore.meshseq.MeshSeqPlaybackScope
import one.meshcore.model.Uuid
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.clearChatRouteIfMatching
import one.meshcore.ui.meshseq.MeshSeqPlaybackController

@Inject
@SingleIn(AppScope::class)
class ChannelSlotOccupantHandler(
    private val conversationListStore: ConversationListStore,
    private val navigationCoordinator: NavigationCoordinator,
    private val meshSeqPlayback: MeshSeqPlaybackController,
    private val listInvalidationBus: ListInvalidationBus,
    @param:MainDispatcher private val mainDispatcher: CoroutineDispatcher,
) : ChannelSlotOccupantChanged {
    override suspend fun onOccupantChanged(radioID: Uuid, slots: Set<Int>) {
        if (slots.isEmpty()) return
        val selected = withContext(mainDispatcher) { navigationCoordinator.chatsSelectedRoute.value }
        val activeChatScope = meshSeqPlayback.state.value.activeTarget?.scope as? MeshSeqPlaybackScope.Chat
        val playingChannelId = activeChatScope?.conversationID
            ?.takeIf { it.radioID == radioID }
            ?.conversation
            ?.let { it as? ChatConversationID.ConversationKey.Channel }
            ?.channelID
        if (playingChannelId != null) {
            val playingChannel = conversationListStore.fetchChannelById(playingChannelId)
            if (playingChannel == null || playingChannel.slotIndex in slots) {
                meshSeqPlayback.stopIfScopeMatches(activeChatScope)
            }
        }
        val matchesClosed = shouldCloseOpenChannelChat(selected, radioID, slots) { channelId ->
            conversationListStore.fetchChannelById(channelId)
        }
        if (matchesClosed) {
            (selected as? ChatRoute.Channel)?.channel?.idOrNull?.let { channelId ->
                meshSeqPlayback.stopIfScopeMatches(
                    MeshSeqPlaybackScope.Chat(ChatConversationID.channel(radioID, channelId)),
                )
            }
            withContext(mainDispatcher) {
                navigationCoordinator.clearChatRouteIfMatching { it == selected }
            }
        }
        listInvalidationBus.notifyChanged()
    }
}
