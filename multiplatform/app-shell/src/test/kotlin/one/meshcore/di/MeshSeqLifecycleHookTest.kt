package one.meshcore.di

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import one.meshcore.app.AppLifecycleController
import one.meshcore.app.AutoReconnectDecision
import one.meshcore.app.onEnterBackground
import one.meshcore.chat.ChatConversationID
import one.meshcore.connection.RadioConnectionState
import one.meshcore.meshseq.MeshSeqPlaybackScope
import one.meshcore.meshseq.MeshSeqPlaybackTarget
import one.meshcore.model.Uuid
import one.meshcore.ui.meshseq.MeshSeqAudioEnvironment
import one.meshcore.ui.meshseq.MeshSeqAudioFocusEvent
import one.meshcore.ui.meshseq.MeshSeqAudioFocusHandle
import one.meshcore.ui.meshseq.MeshSeqAudioSession
import one.meshcore.ui.meshseq.MeshSeqPlaybackController
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class MeshSeqLifecycleHookTest {
    private val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
    private val radioId = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
    private val channelId = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
    private val target = MeshSeqPlaybackTarget.Draft(
        scope = MeshSeqPlaybackScope.Chat(ChatConversationID.channel(radioId, channelId)),
    )

    private class BlockingEnvironment : MeshSeqAudioEnvironment {
        @Volatile
        var sessionStopped = false

        val firstWriteReached = CountDownLatch(1)
        val stopLatch = CountDownLatch(1)

        override fun createAudioSession(sampleRate: Int, bufferFrames: Int): MeshSeqAudioSession =
            object : MeshSeqAudioSession {
                override val sampleRate: Int = sampleRate
                override val playedFrames: Long = 0L

                override fun setVolume(gain: Float) = Unit

                override fun writeBlocking(samples: FloatArray, count: Int): Int {
                    firstWriteReached.countDown()
                    stopLatch.await(5, TimeUnit.SECONDS)
                    return -1
                }

                override suspend fun awaitNaturalDrain(totalWrittenFrames: Long): Boolean = !sessionStopped

                override fun abortForStop() {
                    sessionStopped = true
                    stopLatch.countDown()
                }

                override fun release() {
                    sessionStopped = true
                    stopLatch.countDown()
                }
            }

        override fun requestTransientDuckFocus(listener: (MeshSeqAudioFocusEvent) -> Unit): MeshSeqAudioFocusHandle =
            object : MeshSeqAudioFocusHandle {
                override fun release() = Unit
            }

        override fun registerBecomingNoisyReceiver(onBecomingNoisy: () -> Unit): () -> Unit = {}
    }

    @Test
    fun `backgrounding stops active meshseq playback`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(context.packageName.isNotEmpty())
        val env = BlockingEnvironment()
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val playback = MeshSeqPlaybackController(
            scope = workerScope,
            environment = env,
            computeDispatcher = Dispatchers.Default,
        )
        val lifecycle = AppLifecycleController(
            scope = workerScope,
            onActivate = { AutoReconnectDecision.NOTHING_TO_RECONNECT },
            onForeground = {},
            onBackground = { playback.stop() },
        )

        try {
            playback.play(target = target, canonicalText = ringtone, loop = true)
            assertTrue(env.firstWriteReached.await(2, TimeUnit.SECONDS))
            assertTrue(playback.state.value.isPlaying)

            lifecycle.onEnterBackground()
            assertFalse(playback.state.value.isPlaying)
            assertNull(playback.state.value.activeTarget)
            assertTrue(env.sessionStopped)
        } finally {
            playback.stop()
            workerScope.cancel()
        }
    }

    @Test
    fun `disconnect transition stops active meshseq playback while allowing offline start`() {
        val env = BlockingEnvironment()
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val playback = MeshSeqPlaybackController(
            scope = workerScope,
            environment = env,
            computeDispatcher = Dispatchers.Default,
        )
        val connectionState = MutableStateFlow<RadioConnectionState>(RadioConnectionState.Disconnected.Idle)
        val readyObserved = CountDownLatch(1)
        var hadLink = false
        val collector = workerScope.launch {
            connectionState.collect { state ->
                if (state !is RadioConnectionState.Disconnected) {
                    hadLink = true
                    readyObserved.countDown()
                } else if (hadLink) {
                    hadLink = false
                    playback.stop()
                }
            }
        }

        try {
            playback.play(target = target, canonicalText = ringtone, loop = true)
            assertTrue(env.firstWriteReached.await(2, TimeUnit.SECONDS))
            assertTrue(playback.state.value.isPlaying)

            connectionState.value = RadioConnectionState.Ready(handle = radioId.value)
            assertTrue(readyObserved.await(2, TimeUnit.SECONDS))
            connectionState.value = RadioConnectionState.Disconnected.Idle
            runBlocking {
                withTimeout(2_000L) {
                    playback.state.first { !it.isPlaying && it.activeTarget == null }
                }
            }
            assertFalse(playback.state.value.isPlaying)
            assertNull(playback.state.value.activeTarget)
            assertTrue(env.sessionStopped)
        } finally {
            collector.cancel()
            playback.stop()
            workerScope.cancel()
        }
    }
}
