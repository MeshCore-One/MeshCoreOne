package one.meshcore.di

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import one.meshcore.channel.ChannelSecret
import one.meshcore.chat.ChatConversationID
import one.meshcore.meshseq.MeshSeqPlaybackScope
import one.meshcore.meshseq.MeshSeqPlaybackTarget
import one.meshcore.model.Uuid
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.ChannelRef
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.navigateToChannel
import one.meshcore.navigation.popToRoot
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.testing.testDeviceDto
import one.meshcore.ui.meshseq.MeshSeqAudioEnvironment
import one.meshcore.ui.meshseq.MeshSeqAudioFocusEvent
import one.meshcore.ui.meshseq.MeshSeqAudioFocusHandle
import one.meshcore.ui.meshseq.MeshSeqAudioSession
import one.meshcore.ui.meshseq.MeshSeqPlaybackController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class ChannelSlotOccupantHandlerTest {
    private val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""

    private class BlockingAudioEnv : MeshSeqAudioEnvironment {
        val started = CountDownLatch(1)
        val released = CountDownLatch(1)

        override fun createAudioSession(sampleRate: Int, bufferFrames: Int): MeshSeqAudioSession =
            object : MeshSeqAudioSession {
                override val sampleRate: Int = sampleRate
                override val playedFrames: Long = 0L

                override fun setVolume(gain: Float) = Unit

                override fun writeBlocking(samples: FloatArray, count: Int): Int {
                    started.countDown()
                    released.await(5, TimeUnit.SECONDS)
                    return -1
                }

                override suspend fun awaitNaturalDrain(totalWrittenFrames: Long): Boolean = false

                override fun abortForStop() {
                    released.countDown()
                }

                override fun release() {
                    released.countDown()
                }
            }

        override fun requestTransientDuckFocus(listener: (MeshSeqAudioFocusEvent) -> Unit): MeshSeqAudioFocusHandle =
            object : MeshSeqAudioFocusHandle {
                override fun release() = Unit
            }

        override fun registerBecomingNoisyReceiver(onBecomingNoisy: () -> Unit): () -> Unit = {}
    }

    @Test
    fun occupantChangeStopsSlotScopedAudioAndDismissesReassignedOpenChatOnly() = runTest {
        val radioId = Uuid.normalized("A0000000-0000-4000-8000-000000000091")
        val pk = ByteArray(32) { 0x51 }
        val link = TestMeshLink(
            publicKey = pk,
            initialChannels = mapOf(
                0 to ("Public" to TestMeshLink.PUBLIC_CHANNEL_SECRET),
                1 to ("#ops" to ChannelSecret.hashtagChannelSecret("ops")),
                2 to ("#weather" to ChannelSecret.hashtagChannelSecret("weather")),
            ),
        )
        val runtime = TestRustRuntime("channel-slot-occupant-handler-")
        val audioScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val audioEnv = BlockingAudioEnv()
        val playback = MeshSeqPlaybackController(
            scope = audioScope,
            environment = audioEnv,
            computeDispatcher = Dispatchers.Default,
        )
        try {
            runtime.seedBackup(devices = listOf(testDeviceDto(radioID = radioId, publicKey = pk)))
            runtime.connectLink(link)
            val store = RustConversationListStore(runtime.hostProvider)
            val channels = store.fetchChannels(radioId)
            val slotOneChannelId = checkNotNull(channels.firstOrNull { it.slotIndex == 1 }).id
            val slotTwoChannelId = checkNotNull(channels.firstOrNull { it.slotIndex == 2 }).id

            val nav = NavigationCoordinator(backgroundScope)
            val handler = ChannelSlotOccupantHandler(
                conversationListStore = store,
                navigationCoordinator = nav,
                meshSeqPlayback = playback,
                listInvalidationBus = ListInvalidationBus(),
                mainDispatcher = UnconfinedTestDispatcher(testScheduler),
            )

            nav.navigateToChannel(slotTwoChannelId)
            handler.onOccupantChanged(radioId, setOf(1))
            advanceUntilIdle()
            assertEquals(
                ChatRoute.Channel(ChannelRef.ById(slotTwoChannelId)),
                nav.chatsSelectedRoute.value,
            )

            nav.popToRoot(AppTab.CHATS)
            nav.navigateToChannel(slotOneChannelId)
            playback.play(
                target = MeshSeqPlaybackTarget.Draft(
                    scope = MeshSeqPlaybackScope.Chat(ChatConversationID.channel(radioId, slotOneChannelId)),
                ),
                canonicalText = ringtone,
                loop = true,
            )
            assertTrue(audioEnv.started.await(2, TimeUnit.SECONDS))
            assertTrue(playback.state.value.isPlaying)

            handler.onOccupantChanged(radioId, setOf(1))
            advanceUntilIdle()

            assertNull(nav.chatsSelectedRoute.value)
            assertFalse(playback.state.value.isPlaying)
            assertNull(playback.state.value.activeTarget)
        } finally {
            playback.stop()
            audioScope.cancel()
            runtime.close()
        }
    }
}
