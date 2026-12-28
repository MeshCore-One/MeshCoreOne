package one.meshcore.ui.meshseq

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.meshseq.MeshSeqPlaybackScope
import one.meshcore.meshseq.MeshSeqPlaybackTarget
import one.meshcore.meshseq.MeshSeqSynth
import one.meshcore.model.Uuid
import uniffi.mc1_ffi.FfiCancelToken
import java.util.concurrent.atomic.AtomicLong

private const val DEFAULT_SAMPLE_RATE = MeshSeqSynth.DEFAULT_SAMPLE_RATE
private const val AUDIO_BUFFER_FRAMES = 4_096
private const val RENDER_CHUNK_FRAMES = 1_024
private const val FULL_VOLUME = 1.0f
private const val DUCK_VOLUME = 0.2f
private const val MAX_CACHED_PLANS = 12
private const val PLAN_CACHE_LOAD_FACTOR = 0.75f
private const val NANOS_PER_SECOND = 1_000_000_000.0
private const val DEFAULT_PLAYBACK_FAILED_MESSAGE = "Unable to play sequence."

@Immutable
data class MeshSeqPlaybackState(
    val activeTarget: MeshSeqPlaybackTarget? = null,
    val isPlaying: Boolean = false,
    val isPreparing: Boolean = false,
    val durationSeconds: Double = 0.0,
    val pausedOffsetsSeconds: Map<MeshSeqPlaybackTarget, Double> = emptyMap(),
    val loopOverrides: Map<MeshSeqPlaybackTarget, Boolean> = emptyMap(),
    val playbackStartOffsetSeconds: Double = 0.0,
    val playbackAnchorWallNanos: Long? = null,
    val isActiveLooping: Boolean = false,
    val errorMessage: String? = null,
) {
    fun isLooping(target: MeshSeqPlaybackTarget, defaultLoop: Boolean): Boolean = loopOverrides[target] ?: defaultLoop

    fun isPlaying(target: MeshSeqPlaybackTarget): Boolean = isPlaying && activeTarget == target

    fun boundedElapsedSeconds(elapsed: Double, loop: Boolean): Double {
        if (durationSeconds <= 0.0 || elapsed <= 0.0) return 0.0
        return if (loop) elapsed % durationSeconds else minOf(elapsed, durationSeconds)
    }

    fun elapsedSeconds(target: MeshSeqPlaybackTarget, nowNanos: Long): Double {
        if (durationSeconds <= 0.0) return 0.0
        if (activeTarget == target && isPlaying) {
            val anchor = playbackAnchorWallNanos ?: return playbackStartOffsetSeconds
            val deltaSeconds = maxOf(0L, nowNanos - anchor).toDouble() / NANOS_PER_SECOND
            return playbackStartOffsetSeconds + deltaSeconds
        }
        return pausedOffsetsSeconds[target] ?: 0.0
    }

    fun progressFraction(target: MeshSeqPlaybackTarget, nowNanos: Long): Float {
        if (durationSeconds <= 0.0) return 0f
        if (activeTarget != target && target !in pausedOffsetsSeconds) return 0f
        val elapsed = elapsedSeconds(target, nowNanos)
        val loop = activeTarget == target && isActiveLooping
        val bounded = boundedElapsedSeconds(elapsed, loop)
        return (bounded / durationSeconds).toFloat().coerceIn(0f, 1f)
    }
}

@Stable
class MeshSeqPlaybackController(
    private val scope: CoroutineScope,
    private val environment: MeshSeqAudioEnvironment,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val playbackFailedMessage: () -> String = { DEFAULT_PLAYBACK_FAILED_MESSAGE },
) {
    private val stateUpdates = MutableStateFlow(MeshSeqPlaybackState())
    val state: StateFlow<MeshSeqPlaybackState> = stateUpdates.asStateFlow()

    private val planCacheLock = Any()
    private val preparedPlanCache = object : LinkedHashMap<String, MeshSeqSynth.Plan>(
        MAX_CACHED_PLANS,
        PLAN_CACHE_LOAD_FACTOR,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MeshSeqSynth.Plan>?): Boolean {
            if (size > MAX_CACHED_PLANS) {
                eldest?.value?.close()
                return true
            }
            return false
        }
    }

    private val playGeneration = AtomicLong(0L)
    private var prepareJob: Job? = null
    private var renderJob: Job? = null
    private var activeAudioSession: MeshSeqAudioSession? = null
    private var focusHandle: MeshSeqAudioFocusHandle? = null
    private var noisyUnregister: (() -> Unit)? = null

    @Volatile
    private var requestedLoop: Boolean = false

    fun togglePlay(
        target: MeshSeqPlaybackTarget,
        canonicalText: String,
        defaultLoop: Boolean,
        errorMessage: String = playbackFailedMessage(),
    ) {
        val snapshot = stateUpdates.value
        if (snapshot.activeTarget == target && (snapshot.isPlaying || snapshot.isPreparing)) {
            pause()
            return
        }
        play(
            target = target,
            canonicalText = canonicalText,
            loop = snapshot.isLooping(target, defaultLoop),
            initialFraction = null,
            errorMessage = errorMessage,
        )
    }

    fun play(
        target: MeshSeqPlaybackTarget,
        canonicalText: String,
        loop: Boolean,
        initialFraction: Double? = null,
        errorMessage: String = playbackFailedMessage(),
    ) {
        val generation = playGeneration.incrementAndGet()
        prepareJob?.cancel()
        prepareJob = null
        teardownActivePlayback(abort = true)

        requestedLoop = loop
        val cachedPlan = synchronized(planCacheLock) { preparedPlanCache[canonicalText] }
        if (cachedPlan != null) {
            startPreparedPlayback(
                generation = generation,
                target = target,
                prepared = cachedPlan,
                loop = loop,
                initialFraction = initialFraction,
                errorMessage = errorMessage,
            )
            return
        }

        stateUpdates.value = stateUpdates.value.copy(
            activeTarget = target,
            isPlaying = false,
            isPreparing = true,
            errorMessage = null,
        )

        prepareJob = scope.launch {
            val prepared = preparePlanCancellable(generation = generation, canonicalText = canonicalText)
            if (!isActive || generation != playGeneration.get()) {
                prepared?.close()
                return@launch
            }

            if (prepared == null) {
                stateUpdates.value = stateUpdates.value.copy(
                    activeTarget = null,
                    isPlaying = false,
                    isPreparing = false,
                    durationSeconds = 0.0,
                    playbackStartOffsetSeconds = 0.0,
                    playbackAnchorWallNanos = null,
                    errorMessage = errorMessage,
                )
                return@launch
            }
            val replaced = synchronized(planCacheLock) { preparedPlanCache.put(canonicalText, prepared) }
            if (replaced != null && replaced !== prepared) {
                replaced.close()
            }
            startPreparedPlayback(
                generation = generation,
                target = target,
                prepared = prepared,
                loop = requestedLoop,
                initialFraction = initialFraction,
                errorMessage = errorMessage,
            )
        }
    }

    fun pause() {
        playGeneration.incrementAndGet()
        prepareJob?.cancel()
        prepareJob = null
        val snapshot = stateUpdates.value
        val active = snapshot.activeTarget
        val pausedOffset = if (active != null && snapshot.isPlaying && snapshot.durationSeconds > 0.0) {
            snapshot.boundedElapsedSeconds(
                elapsed = snapshot.elapsedSeconds(active, environment.currentTimeNanos()),
                loop = snapshot.isActiveLooping,
            )
        } else {
            active?.let { snapshot.pausedOffsetsSeconds[it] } ?: 0.0
        }
        teardownActivePlayback(abort = true)
        val updatedPaused = if (active != null && snapshot.durationSeconds > 0.0) {
            snapshot.pausedOffsetsSeconds + (active to pausedOffset)
        } else {
            snapshot.pausedOffsetsSeconds
        }
        stateUpdates.value = snapshot.copy(
            isPlaying = false,
            isPreparing = false,
            pausedOffsetsSeconds = updatedPaused,
            playbackStartOffsetSeconds = pausedOffset,
            playbackAnchorWallNanos = null,
            isActiveLooping = false,
        )
    }

    fun stop() {
        playGeneration.incrementAndGet()
        prepareJob?.cancel()
        prepareJob = null
        teardownActivePlayback(abort = true)
        stateUpdates.value = stateUpdates.value.copy(
            activeTarget = null,
            isPlaying = false,
            isPreparing = false,
            durationSeconds = 0.0,
            pausedOffsetsSeconds = emptyMap(),
            playbackStartOffsetSeconds = 0.0,
            playbackAnchorWallNanos = null,
            isActiveLooping = false,
            errorMessage = null,
        )
    }

    fun toggleLoop(target: MeshSeqPlaybackTarget, canonicalText: String, defaultLoop: Boolean) {
        val snapshot = stateUpdates.value
        val nextLoop = !snapshot.isLooping(target, defaultLoop)
        val updatedOverrides = snapshot.loopOverrides + (target to nextLoop)
        val isActiveTarget = snapshot.activeTarget == target
        stateUpdates.value = snapshot.copy(
            loopOverrides = updatedOverrides,
            isActiveLooping = if (isActiveTarget) nextLoop else snapshot.isActiveLooping,
        )
        if (isActiveTarget && (snapshot.isPlaying || snapshot.isPreparing)) {
            requestedLoop = nextLoop
        }
        val isActivePlaying = isActiveTarget && snapshot.isPlaying
        if (isActivePlaying && !nextLoop && snapshot.durationSeconds <= 0.0) {
            play(target = target, canonicalText = canonicalText, loop = nextLoop)
        }
    }

    fun seek(
        fraction: Double,
        target: MeshSeqPlaybackTarget,
        canonicalText: String,
        defaultLoop: Boolean,
        errorMessage: String = playbackFailedMessage(),
    ) {
        val clamped = fraction.coerceIn(0.0, 1.0)
        val snapshot = stateUpdates.value
        play(
            target = target,
            canonicalText = canonicalText,
            loop = snapshot.isLooping(target, defaultLoop),
            initialFraction = clamped,
            errorMessage = errorMessage,
        )
    }

    fun clearError() {
        if (stateUpdates.value.errorMessage != null) {
            stateUpdates.value = stateUpdates.value.copy(errorMessage = null)
        }
    }

    fun clearPlanCache() {
        synchronized(planCacheLock) {
            for (plan in preparedPlanCache.values) {
                plan.close()
            }
            preparedPlanCache.clear()
        }
    }

    fun stopIfScopeMatches(scope: MeshSeqPlaybackScope) {
        val active = stateUpdates.value.activeTarget ?: return
        if (active.scope == scope) stop()
    }

    fun stopIfMessageMatches(messageID: Uuid) {
        val active = stateUpdates.value.activeTarget as? MeshSeqPlaybackTarget.Message ?: return
        if (active.messageID == messageID) stop()
    }

    fun stopIfTargetMatches(target: MeshSeqPlaybackTarget) {
        if (stateUpdates.value.activeTarget == target) stop()
    }

    fun progressFraction(target: MeshSeqPlaybackTarget): Float =
        stateUpdates.value.progressFraction(target, environment.currentTimeNanos())

    private suspend fun preparePlanCancellable(generation: Long, canonicalText: String): MeshSeqSynth.Plan? {
        val cancelToken = FfiCancelToken()
        val tokenLock = Any()
        var finished = false
        var producedPlan: MeshSeqSynth.Plan? = null
        try {
            val plan = coroutineScope {
                val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        synchronized(tokenLock) {
                            if (!finished) cancelToken.cancel()
                        }
                    }
                }
                try {
                    withContext(computeDispatcher) {
                        if (!isActive || generation != playGeneration.get()) {
                            synchronized(tokenLock) {
                                if (!finished) cancelToken.cancel()
                            }
                            return@withContext null
                        }
                        MeshSeqSynth.prepare(canonicalText = canonicalText, cancel = cancelToken).also {
                            producedPlan = it
                        }
                    }
                } finally {
                    synchronized(tokenLock) { finished = true }
                    watcher.cancel()
                }
            }
            producedPlan = null
            return plan
        } catch (cancelled: CancellationException) {
            producedPlan?.close()
            producedPlan = null
            throw cancelled
        } finally {
            synchronized(tokenLock) {
                finished = true
                cancelToken.close()
            }
        }
    }

    private fun startPreparedPlayback(
        generation: Long,
        target: MeshSeqPlaybackTarget,
        prepared: MeshSeqSynth.Plan,
        loop: Boolean,
        initialFraction: Double?,
        errorMessage: String,
    ) {
        val planInfo = synchronized(planCacheLock) {
            if (generation != playGeneration.get()) {
                null
            } else {
                prepared.isPlayable to prepared.passDurationSeconds
            }
        } ?: return
        val (isPlayable, duration) = planInfo
        if (!isPlayable || duration <= 0.0) {
            stateUpdates.value = stateUpdates.value.copy(
                activeTarget = null,
                isPlaying = false,
                isPreparing = false,
                durationSeconds = 0.0,
                playbackStartOffsetSeconds = 0.0,
                playbackAnchorWallNanos = null,
                errorMessage = errorMessage,
            )
            return
        }

        val startOffset = when {
            initialFraction != null -> (initialFraction.coerceIn(0.0, 1.0) * duration)
            else -> {
                val saved = stateUpdates.value.pausedOffsetsSeconds[target] ?: 0.0
                if (saved in 0.0..<duration) saved else 0.0
            }
        }

        val focus = environment.requestTransientDuckFocus { event ->
            scope.launch { handleFocusEvent(generation, event) }
        }
        if (focus == null) {
            stateUpdates.value = stateUpdates.value.copy(
                activeTarget = null,
                isPlaying = false,
                isPreparing = false,
                durationSeconds = 0.0,
                playbackStartOffsetSeconds = 0.0,
                playbackAnchorWallNanos = null,
                errorMessage = errorMessage,
            )
            return
        }

        val session = try {
            environment.createAudioSession(sampleRate = DEFAULT_SAMPLE_RATE, bufferFrames = AUDIO_BUFFER_FRAMES)
        } catch (_: IllegalStateException) {
            focus.release()
            stateUpdates.value = stateUpdates.value.copy(
                activeTarget = null,
                isPlaying = false,
                isPreparing = false,
                durationSeconds = 0.0,
                playbackStartOffsetSeconds = 0.0,
                playbackAnchorWallNanos = null,
                errorMessage = errorMessage,
            )
            return
        }

        val stream = synchronized(planCacheLock) {
            if (generation != playGeneration.get()) {
                null
            } else {
                prepared.createStream(
                    sampleRate = DEFAULT_SAMPLE_RATE.toDouble(),
                    looping = loop,
                    startTimeSeconds = startOffset,
                    maxOutputSeconds = null,
                )
            }
        }
        if (stream == null) {
            session.release()
            focus.release()
            return
        }

        val unregisterNoisy = environment.registerBecomingNoisyReceiver {
            scope.launch {
                if (generation == playGeneration.get() && stateUpdates.value.isPlaying) {
                    pause()
                }
            }
        }

        focusHandle = focus
        activeAudioSession = session
        noisyUnregister = unregisterNoisy

        val nowNanos = environment.currentTimeNanos()
        stateUpdates.value = stateUpdates.value.copy(
            activeTarget = target,
            isPlaying = true,
            isPreparing = false,
            durationSeconds = duration,
            pausedOffsetsSeconds = stateUpdates.value.pausedOffsetsSeconds - target,
            playbackStartOffsetSeconds = startOffset,
            playbackAnchorWallNanos = nowNanos,
            isActiveLooping = loop,
            errorMessage = null,
        )

        val job = scope.launch {
            val completedNormally = try {
                withContext(computeDispatcher) {
                    streamAudioChunks(generation, session, stream)
                }
            } finally {
                stream.close()
            }
            if (completedNormally && generation == playGeneration.get() && isActive) {
                finishPlaybackNaturally(target)
            }
        }
        job.invokeOnCompletion { stream.close() }
        renderJob = job
    }

    private suspend fun streamAudioChunks(
        generation: Long,
        session: MeshSeqAudioSession,
        stream: MeshSeqSynth.Stream,
    ): Boolean {
        val chunk = FloatArray(RENDER_CHUNK_FRAMES)
        var totalFramesWritten = 0L
        try {
            while (!stream.isFinished && generation == playGeneration.get()) {
                val frames = stream.renderChunkInto(
                    destination = chunk,
                    frameCount = RENDER_CHUNK_FRAMES,
                    looping = requestedLoop,
                )
                if (frames <= 0) break
                if (generation != playGeneration.get()) return false
                val written = session.writeBlocking(chunk, frames)
                if (written < 0) return false
                totalFramesWritten += written
            }
            if (!stream.isFinished || generation != playGeneration.get()) return false
            return session.awaitNaturalDrain(totalFramesWritten) && generation == playGeneration.get()
        } finally {
            stream.close()
        }
    }

    private fun finishPlaybackNaturally(target: MeshSeqPlaybackTarget) {
        teardownActivePlayback(abort = false)
        val snapshot = stateUpdates.value
        stateUpdates.value = snapshot.copy(
            activeTarget = null,
            isPlaying = false,
            isPreparing = false,
            durationSeconds = 0.0,
            pausedOffsetsSeconds = snapshot.pausedOffsetsSeconds - target,
            playbackStartOffsetSeconds = 0.0,
            playbackAnchorWallNanos = null,
            isActiveLooping = false,
        )
    }

    private fun handleFocusEvent(generation: Long, event: MeshSeqAudioFocusEvent) {
        if (generation != playGeneration.get() || !stateUpdates.value.isPlaying) return
        when (event) {
            MeshSeqAudioFocusEvent.GAIN -> activeAudioSession?.setVolume(FULL_VOLUME)
            MeshSeqAudioFocusEvent.LOSS,
            MeshSeqAudioFocusEvent.LOSS_TRANSIENT,
            -> pause()
            MeshSeqAudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK -> activeAudioSession?.setVolume(DUCK_VOLUME)
        }
    }

    private fun teardownActivePlayback(abort: Boolean) {
        val session = activeAudioSession
        activeAudioSession = null
        if (abort) {
            // Unblock WRITE_BLOCKING / drain before cancelling and releasing the AudioTrack.
            session?.abortForStop()
        }

        val activeRender = renderJob
        renderJob = null
        if (abort) {
            activeRender?.cancel()
        }
        if (session != null) {
            if (activeRender != null && !activeRender.isCompleted) {
                activeRender.invokeOnCompletion { session.release() }
            } else {
                session.release()
            }
        }

        val unregister = noisyUnregister
        noisyUnregister = null
        unregister?.invoke()

        val focus = focusHandle
        focusHandle = null
        focus?.release()
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ: Int = DEFAULT_SAMPLE_RATE
    }
}

val LocalMeshSeqPlayback = staticCompositionLocalOf<MeshSeqPlaybackController?> { null }
