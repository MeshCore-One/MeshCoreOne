package one.meshcore.ui.meshseq

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import one.meshcore.chat.ChatConversationID
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.meshseq.MeshSeqContent
import one.meshcore.meshseq.MeshSeqPlaybackScope
import one.meshcore.meshseq.MeshSeqPlaybackTarget
import one.meshcore.model.Uuid
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class MeshSeqPlaybackControllerTest {
    private val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
    private val radioId = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
    private val msgId1 = Uuid.normalized("11111111-1111-1111-1111-111111111111")
    private val msgId2 = Uuid.normalized("22222222-2222-2222-2222-222222222222")
    private val channelId = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
    private val chatScope = MeshSeqPlaybackScope.Chat(ChatConversationID.channel(radioId, channelId))
    private val target1 = MeshSeqPlaybackTarget.Message(id = msgId1, scope = chatScope)
    private val target2 = MeshSeqPlaybackTarget.Message(id = msgId2, scope = chatScope)
    private val draftTarget = MeshSeqPlaybackTarget.Draft(scope = chatScope)

    private class FakeSession(override val sampleRate: Int, private val onFirstWrite: () -> Unit = {}) :
        MeshSeqAudioSession {
        @Volatile
        var framesWritten: Long = 0L

        @Volatile
        var lastVolume: Float = 1.0f

        @Volatile
        var stopped: Boolean = false

        @Volatile
        var released: Boolean = false

        @Volatile
        var drainedNaturally: Boolean = false

        @Volatile
        var drainedFramesTarget: Long = 0L

        @Volatile
        var stopCount: Int = 0

        @Volatile
        var releaseCount: Int = 0

        @Volatile
        var blockOnWrite: Boolean = false

        @Volatile
        var blockWriteUntilReleasedLatch: CountDownLatch? = null

        val firstWriteReached = CountDownLatch(1)
        val stopLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)

        @Volatile
        var volumeLatch = CountDownLatch(1)

        override val playedFrames: Long
            get() = framesWritten

        fun armVolumeLatch() {
            volumeLatch = CountDownLatch(1)
        }

        override fun setVolume(gain: Float) {
            lastVolume = gain
            volumeLatch.countDown()
        }

        override fun writeBlocking(samples: FloatArray, count: Int): Int {
            firstWriteReached.countDown()
            onFirstWrite()
            val manualLatch = blockWriteUntilReleasedLatch
            if (manualLatch != null) {
                manualLatch.await(5, TimeUnit.SECONDS)
                return -1
            }
            if (stopped) return -1
            if (blockOnWrite) {
                stopLatch.await(5, TimeUnit.SECONDS)
                return -1
            }
            framesWritten += count
            return count
        }

        override suspend fun awaitNaturalDrain(totalWrittenFrames: Long): Boolean {
            if (stopped || released) return false
            drainedFramesTarget = totalWrittenFrames
            drainedNaturally = true
            return true
        }

        override fun abortForStop() {
            if (stopped) return
            stopped = true
            stopCount += 1
            stopLatch.countDown()
        }

        override fun release() {
            if (released) return
            released = true
            releaseCount += 1
            releaseLatch.countDown()
        }
    }

    private class FakeFocusHandle : MeshSeqAudioFocusHandle {
        var releaseCount: Int = 0

        override fun release() {
            releaseCount += 1
        }
    }

    private class FakeEnvironment : MeshSeqAudioEnvironment {
        val sessions = mutableListOf<FakeSession>()
        val focusHandles = mutableListOf<FakeFocusHandle>()

        @Volatile
        var activeNoisyCallbacks = 0

        @Volatile
        var noisyUnregisterCalls = 0

        @Volatile
        var grantFocus = true

        @Volatile
        var nowNanos = 1_000_000_000L

        @Volatile
        var blockWritesInSession = false

        @Volatile
        var firstWriteReached = CountDownLatch(1)

        private var focusListener: ((MeshSeqAudioFocusEvent) -> Unit)? = null
        private var noisyCallback: (() -> Unit)? = null

        fun armWriteLatch() {
            firstWriteReached = CountDownLatch(1)
        }

        override fun createAudioSession(sampleRate: Int, bufferFrames: Int): MeshSeqAudioSession {
            val latch = firstWriteReached
            val session = FakeSession(sampleRate) { latch.countDown() }.apply {
                blockOnWrite = blockWritesInSession
            }
            sessions += session
            return session
        }

        override fun requestTransientDuckFocus(listener: (MeshSeqAudioFocusEvent) -> Unit): MeshSeqAudioFocusHandle? {
            if (!grantFocus) return null
            focusListener = listener
            val handle = FakeFocusHandle()
            focusHandles += handle
            return handle
        }

        override fun registerBecomingNoisyReceiver(onBecomingNoisy: () -> Unit): () -> Unit {
            noisyCallback = onBecomingNoisy
            activeNoisyCallbacks += 1
            var released = false
            return {
                if (!released) {
                    released = true
                    activeNoisyCallbacks -= 1
                    noisyUnregisterCalls += 1
                    noisyCallback = null
                }
            }
        }

        override fun currentTimeNanos(): Long = nowNanos

        fun dispatchFocus(event: MeshSeqAudioFocusEvent) {
            focusListener?.invoke(event)
        }

        fun dispatchBecomingNoisy() {
            noisyCallback?.invoke()
        }
    }

    private fun TestScope.controller(
        env: FakeEnvironment,
        scope: CoroutineScope = this,
        dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ): MeshSeqPlaybackController = MeshSeqPlaybackController(
        scope = scope,
        environment = env,
        computeDispatcher = dispatcher,
        playbackFailedMessage = { "Playback failed" },
    )

    private fun withWorkerController(env: FakeEnvironment, block: (MeshSeqPlaybackController) -> Unit) {
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val ctrl = MeshSeqPlaybackController(
            scope = workerScope,
            environment = env,
            computeDispatcher = Dispatchers.Default,
            playbackFailedMessage = { "Playback failed" },
        )
        try {
            block(ctrl)
        } finally {
            ctrl.stop()
            workerScope.cancel()
        }
    }

    @Test
    fun `play pause resume and switch song manage audio resources cleanly`() {
        val env = FakeEnvironment().apply { blockWritesInSession = true }
        withWorkerController(env) { ctrl ->
            ctrl.play(target = target1, canonicalText = ringtone, loop = false)
            assertTrue(env.firstWriteReached.await(2, TimeUnit.SECONDS))
            assertTrue(ctrl.state.value.isPlaying(target1))
            assertEquals(1, env.focusHandles.size)
            assertEquals(1, env.activeNoisyCallbacks)

            env.nowNanos += 500_000_000L
            ctrl.pause()
            assertFalse(ctrl.state.value.isPlaying)
            assertTrue(env.sessions[0].stopped)
            assertEquals(1, env.focusHandles[0].releaseCount)
            assertEquals(0, env.activeNoisyCallbacks)
            val savedOffset = ctrl.state.value.pausedOffsetsSeconds[target1]
            assertNotNull(savedOffset)
            assertTrue(savedOffset > 0.4)

            env.armWriteLatch()
            ctrl.play(target = target2, canonicalText = ringtone, loop = true)
            assertTrue(env.firstWriteReached.await(2, TimeUnit.SECONDS))
            assertTrue(ctrl.state.value.isPlaying(target2))
            assertEquals(target2, ctrl.state.value.activeTarget)
            assertEquals(1, env.activeNoisyCallbacks)

            ctrl.stop()
            assertNull(ctrl.state.value.activeTarget)
            assertTrue(env.sessions[1].stopped)
            assertEquals(1, env.focusHandles[1].releaseCount)
            assertEquals(0, env.activeNoisyCallbacks)
        }
    }

    @Test
    fun `audio focus duck loss and becoming noisy adjust volume or pause without double unregister`() {
        val env = FakeEnvironment().apply { blockWritesInSession = true }
        withWorkerController(env) { ctrl ->
            ctrl.play(target = target1, canonicalText = ringtone, loop = true)
            assertTrue(env.firstWriteReached.await(2, TimeUnit.SECONDS))
            assertTrue(ctrl.state.value.isPlaying(target1))

            env.sessions[0].armVolumeLatch()
            env.dispatchFocus(MeshSeqAudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
            assertTrue(env.sessions[0].volumeLatch.await(2, TimeUnit.SECONDS))
            assertEquals(0.2f, env.sessions[0].lastVolume)
            assertTrue(ctrl.state.value.isPlaying)

            env.sessions[0].armVolumeLatch()
            env.dispatchFocus(MeshSeqAudioFocusEvent.GAIN)
            assertTrue(env.sessions[0].volumeLatch.await(2, TimeUnit.SECONDS))
            assertEquals(1.0f, env.sessions[0].lastVolume)
            assertTrue(ctrl.state.value.isPlaying)

            env.dispatchBecomingNoisy()
            runBlocking {
                withTimeout(2_000L) {
                    ctrl.state.first { !it.isPlaying }
                }
            }
            assertFalse(ctrl.state.value.isPlaying)
            assertTrue(env.sessions[0].stopped)
            assertEquals(1, env.focusHandles[0].releaseCount)
            assertEquals(0, env.activeNoisyCallbacks)
            assertEquals(1, env.noisyUnregisterCalls)

            ctrl.stop()
            assertEquals(1, env.noisyUnregisterCalls)
        }
    }

    @Test
    fun `focus loss pauses active playback and cleans up`() {
        val env = FakeEnvironment().apply { blockWritesInSession = true }
        withWorkerController(env) { ctrl ->
            ctrl.play(target = target1, canonicalText = ringtone, loop = false)
            assertTrue(env.firstWriteReached.await(2, TimeUnit.SECONDS))
            assertTrue(ctrl.state.value.isPlaying(target1))

            env.dispatchFocus(MeshSeqAudioFocusEvent.LOSS)
            runBlocking {
                withTimeout(2_000L) {
                    ctrl.state.first { !it.isPlaying }
                }
            }
            assertFalse(ctrl.state.value.isPlaying)
            assertTrue(env.sessions[0].stopped)
            assertEquals(1, env.focusHandles[0].releaseCount)
            assertEquals(0, env.activeNoisyCallbacks)
        }
    }

    @Test
    fun `stop during prepare cancels before opening audio session`() = runTest {
        val env = FakeEnvironment()
        val ctrl = controller(env)

        ctrl.play(target = target1, canonicalText = ringtone, loop = false)
        assertTrue(ctrl.state.value.isPreparing)
        ctrl.stop()
        advanceUntilIdle()

        assertNull(ctrl.state.value.activeTarget)
        assertFalse(ctrl.state.value.isPlaying)
        assertFalse(ctrl.state.value.isPreparing)
        assertTrue(env.sessions.isEmpty())
        assertTrue(env.focusHandles.isEmpty())
    }

    @Test
    fun `natural completion and scope or target stops clean up state`() {
        val env = FakeEnvironment().apply { blockWritesInSession = false }
        runTest {
            val ctrl = controller(env)

            ctrl.play(target = target1, canonicalText = ringtone, loop = false)
            advanceUntilIdle()

            assertNull(ctrl.state.value.activeTarget)
            assertFalse(ctrl.state.value.isPlaying)
            assertEquals(1, env.sessions.size)
            assertTrue(env.sessions[0].framesWritten > 0)
            assertTrue(env.sessions[0].drainedNaturally)
            assertEquals(env.sessions[0].framesWritten, env.sessions[0].drainedFramesTarget)
            assertFalse(env.sessions[0].stopped)
            assertTrue(env.sessions[0].releaseLatch.await(2, TimeUnit.SECONDS))
            assertEquals(1, env.sessions[0].releaseCount)
            assertEquals(1, env.focusHandles[0].releaseCount)
            assertEquals(0, env.activeNoisyCallbacks)
        }

        env.blockWritesInSession = true
        env.armWriteLatch()
        withWorkerController(env) { blockingCtrl ->
            blockingCtrl.play(target = draftTarget, canonicalText = ringtone, loop = true)
            assertTrue(env.firstWriteReached.await(2, TimeUnit.SECONDS))
            assertTrue(blockingCtrl.state.value.isPlaying(draftTarget))
            blockingCtrl.stopIfScopeMatches(MeshSeqPlaybackScope.Room(msgId2))
            assertTrue(blockingCtrl.state.value.isPlaying)
            blockingCtrl.stopIfTargetMatches(draftTarget)
            assertNull(blockingCtrl.state.value.activeTarget)
            assertTrue(env.sessions[1].stopped)
        }
    }

    @Test
    fun `abort waits for writeBlocking to exit before calling release and clamps non looping progress`() {
        val writeGate = CountDownLatch(1)
        val gatedEnv = FakeEnvironment()
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val controller = MeshSeqPlaybackController(
            scope = workerScope,
            environment = object : MeshSeqAudioEnvironment by gatedEnv {
                override fun createAudioSession(sampleRate: Int, bufferFrames: Int): MeshSeqAudioSession =
                    FakeSession(sampleRate) { gatedEnv.firstWriteReached.countDown() }.apply {
                        blockWriteUntilReleasedLatch = writeGate
                    }.also { gatedEnv.sessions += it }
            },
            computeDispatcher = Dispatchers.Default,
            playbackFailedMessage = { "Playback failed" },
        )
        try {
            controller.play(target = target1, canonicalText = ringtone, loop = false)
            assertTrue(gatedEnv.firstWriteReached.await(2, TimeUnit.SECONDS))
            gatedEnv.nowNanos += 10_000_000_000L
            assertEquals(1.0f, controller.progressFraction(target1))

            controller.pause()
            assertTrue(gatedEnv.sessions[0].stopped)
            assertFalse(gatedEnv.sessions[0].released)
            assertFalse(gatedEnv.sessions[0].drainedNaturally)

            writeGate.countDown()
            assertTrue(gatedEnv.sessions[0].releaseLatch.await(2, TimeUnit.SECONDS))
            assertTrue(gatedEnv.sessions[0].released)
        } finally {
            writeGate.countDown()
            controller.stop()
            workerScope.cancel()
        }
    }

    @Test
    fun `android environment registers becoming noisy receiver and guards double unregister`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val env = AndroidAudioTrackMeshSeqEnvironment(context)
        var noisyTriggered = 0

        val unregister = env.registerBecomingNoisyReceiver { noisyTriggered += 1 }
        context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY).setPackage(context.packageName))
        ShadowLooper.shadowMainLooper().idle()
        assertEquals(1, noisyTriggered)

        unregister()
        unregister()
        context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY).setPackage(context.packageName))
        ShadowLooper.shadowMainLooper().idle()
        assertEquals(1, noisyTriggered)
    }

    @Test
    fun `toggleLoop off during looping playback updates stream and drains naturally`() {
        val env = FakeEnvironment().apply { blockWritesInSession = false }
        withWorkerController(env) { ctrl ->
            ctrl.play(target = target1, canonicalText = ringtone, loop = true)
            assertTrue(env.firstWriteReached.await(2, TimeUnit.SECONDS))
            runBlocking {
                withTimeout(2_000L) {
                    ctrl.state.first { it.isPlaying(target1) && it.isActiveLooping }
                }
            }

            ctrl.toggleLoop(target = target1, canonicalText = ringtone, defaultLoop = true)
            runBlocking {
                withTimeout(5_000L) {
                    ctrl.state.first { !it.isPlaying && it.activeTarget == null }
                }
            }

            assertEquals(1, env.sessions.size)
            assertTrue(env.sessions[0].framesWritten > 0)
            assertTrue(env.sessions[0].drainedNaturally)
            assertFalse(env.sessions[0].stopped)
            assertTrue(env.sessions[0].releaseLatch.await(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `binary MeshSeq payload plays via prepare bytes without canonical text`() = runTest {
        val rawPayload = MeshSeqCodec.findSequences(ringtone).single().rawPayload
        val content = assertNotNull(MeshSeqCodec.content(rawPayload) as? MeshSeqContent.Sequence)
        val playbackBytes = assertNotNull(content.summary.playbackPayloadBytes())
        val env = FakeEnvironment().apply { blockWritesInSession = false }
        val ctrl = controller(env)

        ctrl.togglePlay(
            target = target1,
            canonicalText = "",
            defaultLoop = false,
            payloadBytes = playbackBytes,
        )
        advanceUntilIdle()

        assertNull(ctrl.state.value.errorMessage)
        assertNull(ctrl.state.value.activeTarget)
        assertFalse(ctrl.state.value.isPlaying)
        assertEquals(1, env.sessions.size)
        assertTrue(env.sessions[0].framesWritten > 0)
        assertTrue(env.sessions[0].drainedNaturally)

        ctrl.play(target = target2, payloadBytes = playbackBytes, loop = false)
        advanceUntilIdle()

        assertEquals(2, env.sessions.size)
        assertTrue(env.sessions[1].framesWritten > 0)
        assertTrue(env.sessions[1].drainedNaturally)
    }
}
