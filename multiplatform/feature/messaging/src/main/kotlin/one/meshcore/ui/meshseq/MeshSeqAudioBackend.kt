package one.meshcore.ui.meshseq

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import androidx.compose.runtime.Stable
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean

enum class MeshSeqAudioFocusEvent {
    GAIN,
    LOSS,
    LOSS_TRANSIENT,
    LOSS_TRANSIENT_CAN_DUCK,
}

interface MeshSeqAudioSession {
    val sampleRate: Int
    val playedFrames: Long

    fun setVolume(gain: Float)

    fun writeBlocking(samples: FloatArray, count: Int): Int

    suspend fun awaitNaturalDrain(totalWrittenFrames: Long): Boolean

    fun abortForStop()

    fun release()
}

interface MeshSeqAudioFocusHandle {
    fun release()
}

interface MeshSeqAudioEnvironment {
    fun createAudioSession(sampleRate: Int, bufferFrames: Int): MeshSeqAudioSession

    fun requestTransientDuckFocus(listener: (MeshSeqAudioFocusEvent) -> Unit): MeshSeqAudioFocusHandle?

    fun registerBecomingNoisyReceiver(onBecomingNoisy: () -> Unit): () -> Unit

    fun currentTimeNanos(): Long = System.nanoTime()
}

@Stable
class AndroidAudioTrackMeshSeqEnvironment(context: Context) : MeshSeqAudioEnvironment {
    private val appContext = context.applicationContext
    private val audioManager: AudioManager? =
        appContext.getSystemService(AudioManager::class.java)

    override fun createAudioSession(sampleRate: Int, bufferFrames: Int): MeshSeqAudioSession =
        AndroidAudioTrackSession(sampleRate = sampleRate, bufferFrames = bufferFrames)

    override fun requestTransientDuckFocus(listener: (MeshSeqAudioFocusEvent) -> Unit): MeshSeqAudioFocusHandle? {
        val manager = audioManager ?: return null
        val attributes = buildMusicAttributes()
        val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> listener(MeshSeqAudioFocusEvent.GAIN)
                AudioManager.AUDIOFOCUS_LOSS -> listener(MeshSeqAudioFocusEvent.LOSS)
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> listener(MeshSeqAudioFocusEvent.LOSS_TRANSIENT)
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                    listener(MeshSeqAudioFocusEvent.LOSS_TRANSIENT_CAN_DUCK)
            }
        }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        val granted = manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!granted) return null
        val released = AtomicBoolean(false)
        return object : MeshSeqAudioFocusHandle {
            override fun release() {
                if (released.compareAndSet(false, true)) {
                    manager.abandonAudioFocusRequest(request)
                }
            }
        }
    }

    override fun registerBecomingNoisyReceiver(onBecomingNoisy: () -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                    onBecomingNoisy()
                }
            }
        }
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        val unregistered = AtomicBoolean(false)
        return {
            if (unregistered.compareAndSet(false, true)) {
                try {
                    appContext.unregisterReceiver(receiver)
                } catch (_: IllegalArgumentException) {
                }
            }
        }
    }
}

private class AndroidAudioTrackSession(override val sampleRate: Int, bufferFrames: Int) : MeshSeqAudioSession {
    private val stateLock = Any()
    private val releaseLock = Any()

    @Volatile
    private var aborted = false

    @Volatile
    private var released = false
    private val track: AudioTrack

    init {
        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT,
        )
        val desiredBytes = maxOf(1, bufferFrames) * Float.SIZE_BYTES
        val bufferSizeBytes = maxOf(maxOf(minBytes, desiredBytes), desiredBytes)
        val built = AudioTrack.Builder()
            .setAudioAttributes(buildMusicAttributes())
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(bufferSizeBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (built.state != AudioTrack.STATE_INITIALIZED) {
            built.release()
            throw IllegalStateException("AudioTrack failed to initialize (state=${built.state})")
        }
        track = built
        track.play()
    }

    override val playedFrames: Long
        get() = synchronized(releaseLock) {
            if (released) 0L else (track.playbackHeadPosition.toLong() and UINT32_MASK)
        }

    override fun setVolume(gain: Float) {
        synchronized(releaseLock) {
            if (!released && !aborted) {
                try {
                    track.setVolume(gain.coerceIn(0f, 1f))
                } catch (_: IllegalStateException) {
                }
            }
        }
    }

    override fun writeBlocking(samples: FloatArray, count: Int): Int {
        if (count <= 0 || aborted || released) return -1
        return try {
            track.write(samples, 0, count, AudioTrack.WRITE_BLOCKING)
        } catch (_: IllegalStateException) {
            -1
        }
    }

    override suspend fun awaitNaturalDrain(totalWrittenFrames: Long): Boolean {
        if (aborted || released) return false
        synchronized(stateLock) {
            if (aborted || released) return false
            try {
                // In MODE_STREAM, stop() without flush() drains queued tail samples to playback completion.
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.stop()
                }
            } catch (_: IllegalStateException) {
                return false
            }
        }
        if (totalWrittenFrames <= 0L) return !aborted && !released
        val safeSampleRate = maxOf(1, sampleRate).toLong()
        val remainingFrames = maxOf(0L, totalWrittenFrames - playedFrames)
        val maxWaitMs = (remainingFrames * MILLIS_PER_SECOND) / safeSampleRate + NATURAL_DRAIN_GRACE_MS
        var waitedMs = 0L
        while (waitedMs < maxWaitMs && isDrainingToTarget(totalWrittenFrames)) {
            delay(DRAIN_POLL_INTERVAL_MS)
            waitedMs += DRAIN_POLL_INTERVAL_MS
        }
        return !aborted && !released
    }

    private fun isDrainingToTarget(targetFrames: Long): Boolean = !aborted && !released && playedFrames < targetFrames

    override fun abortForStop() {
        synchronized(stateLock) {
            if (aborted) return
            aborted = true
            synchronized(releaseLock) {
                if (released) return
                try {
                    track.pause()
                    track.flush()
                    track.stop()
                } catch (_: IllegalStateException) {
                }
            }
        }
    }

    override fun release() {
        synchronized(releaseLock) {
            if (released) return
            released = true
            aborted = true
            try {
                track.release()
            } catch (_: IllegalStateException) {
            }
        }
    }

    private companion object {
        const val UINT32_MASK = 0xFFFF_FFFFL
        const val MILLIS_PER_SECOND = 1_000L
        const val DRAIN_POLL_INTERVAL_MS = 8L
        const val NATURAL_DRAIN_GRACE_MS = 80L
    }
}

private fun buildMusicAttributes(): AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
    .build()
