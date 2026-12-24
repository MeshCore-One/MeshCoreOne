package one.meshcore.di

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import one.meshcore.chat.ChatDraftEditors
import one.meshcore.chat.DraftStore
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.notification.ActiveConversationState
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.RecordingPoster
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.settings.ActivePartitionTracker
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChannelSlotOccupantHandlerTest {
    @Test
    fun occupantChangeClearsDeliveredChannelNotificationsAndUpdatesBadge() = runTest {
        val radioId = Uuid.normalized("A0000000-0000-4000-8000-000000000091")
        val poster = RecordingPoster()
        val notificationCoordinator = NotificationCoordinator(
            poster = poster,
            activeConversation = ActiveConversationState(),
            scope = this,
            now = { 1_700_000_000.0 },
        )
        val channels = AppRuntimeChannels()
        val prefs = InMemoryPreferencesStore()
        val runtime = TestRustRuntime("channel-slot-occupant-handler-")
        try {
            val activePartition = ActivePartitionTracker(
                rustHostProvider = runtime.hostProvider,
                scope = backgroundScope,
                preferences = prefs,
                liveRadioId = { radioId },
            )
            val handler = ChannelSlotOccupantHandler(
                conversationListStore = RustConversationListStore(runtime.hostProvider),
                activePartition = activePartition,
                channels = channels,
                draftEditors = ChatDraftEditors(DraftStore.create(prefs), backgroundScope),
                navigationCoordinator = NavigationCoordinator(backgroundScope),
                notificationCoordinator = notificationCoordinator,
                listInvalidationBus = ListInvalidationBus(),
                mainDispatcher = UnconfinedTestDispatcher(testScheduler),
            )

            handler.onOccupantChanged(radioId, setOf(1, 3))
            advanceUntilIdle()

            assertEquals(listOf(radioId to 1, radioId to 3), poster.clearedChannels)
            assertEquals(listOf(0), poster.badges)
        } finally {
            runtime.close()
        }
    }
}
