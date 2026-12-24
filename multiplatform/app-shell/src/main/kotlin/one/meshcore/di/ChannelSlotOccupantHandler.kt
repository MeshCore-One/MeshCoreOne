package one.meshcore.di

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import one.meshcore.channel.ChannelSlotOccupantChanged
import one.meshcore.chat.ChatDraftEditors
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.applyChannelSlotOccupantChanged
import one.meshcore.chat.shouldCloseOpenChannelChat
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.clearChatRouteIfMatching
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.clearQuickReplyChannelDrafts
import one.meshcore.notification.removeDeliveredForChannel
import one.meshcore.settings.ActivePartitionTracker

@Inject
@SingleIn(AppScope::class)
class ChannelSlotOccupantHandler(
    private val conversationListStore: ConversationListStore,
    private val activePartition: ActivePartitionTracker,
    private val channels: AppRuntimeChannels,
    private val draftEditors: ChatDraftEditors,
    private val navigationCoordinator: NavigationCoordinator,
    private val notificationCoordinator: NotificationCoordinator,
    private val listInvalidationBus: ListInvalidationBus,
    @param:MainDispatcher private val mainDispatcher: CoroutineDispatcher,
) : ChannelSlotOccupantChanged {
    override suspend fun onOccupantChanged(radioID: Uuid, slots: Set<Int>) {
        val selected = withContext(mainDispatcher) {
            applyChannelSlotOccupantChanged(
                radioID = radioID,
                indices = slots,
                draftEditors = draftEditors,
                registry = activePartition.threadCoordinatorRegistry(radioID),
                generations = channels.channelSlotGenerations,
                clearQuickReplyChannelDrafts = notificationCoordinator::clearQuickReplyChannelDrafts,
            )
            navigationCoordinator.chatsSelectedRoute.value
        }
        val matchesClosed = shouldCloseOpenChannelChat(selected, radioID, slots) { channelId ->
            conversationListStore.fetchChannels(radioID).firstOrNull { it.id == channelId }
        }
        if (matchesClosed) {
            withContext(mainDispatcher) {
                navigationCoordinator.clearChatRouteIfMatching { it == selected }
            }
        }
        if (slots.isNotEmpty()) {
            for (slot in slots) {
                notificationCoordinator.removeDeliveredForChannel(radioID, slot)
            }
            notificationCoordinator.updateBadge()
        }
        listInvalidationBus.notifyChanged()
    }
}
