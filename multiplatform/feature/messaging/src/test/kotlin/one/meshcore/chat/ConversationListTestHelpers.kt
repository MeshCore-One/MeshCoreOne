package one.meshcore.chat

import one.meshcore.chat.ui.ConversationListScreenViewModel
import one.meshcore.testing.chat.ChatFixtures

fun conversationListViewModel(
    store: FakeConversationListStore,
    hooks: ConversationListTestHooks = ConversationListTestHooks(),
    errorMessages: () -> ChatErrorMessages = { ChatErrorMessages.developerEnglish() },
): ConversationListScreenViewModel = ConversationListScreenViewModel(
    store = { store },
    channelService = hooks.channelService,
    radioId = { ChatFixtures.RADIO },
    clearChannelNotifications = hooks.clearChannelNotifications,
    updateBadge = hooks.updateBadge,
    clearDeliveredNotifications = hooks.clearDeliveredNotifications,
    errorMessages = errorMessages,
    isReaction = hooks.isReaction,
    isReadyOverride = { hooks.isReady },
)
