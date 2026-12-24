package one.meshcore.meshseq.synth

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

internal class MeshSeqActiveDrum(val sound: Int, val gain: Float, private val sampleRate: Double, noiseOffset: Int) {
    var elapsedSamples: Int = 0
        private set
    val totalSamples: Int

    private var phaseA: Double = 0.0
    private var noiseCursor: Int = noiseOffset
    private val filter: MeshSeqBiquad?

    init {
        val bodyDuration: Double
        when (sound) {
            SOUND_KICK -> {
                bodyDuration = KICK_BODY_SECONDS
                filter = null
            }
            SOUND_SNARE -> {
                bodyDuration = SNARE_BODY_SECONDS
                filter = MeshSeqBiquad(
                    kind = MeshSeqBiquad.Kind.HIGHPASS,
                    frequency = SNARE_HP_HZ,
                    q = DEFAULT_WEB_AUDIO_HIGHPASS_Q,
                    sampleRate = sampleRate,
                )
            }
            SOUND_CLOSED_HAT -> {
                bodyDuration = CLOSED_HAT_BODY_SECONDS
                filter = MeshSeqBiquad(
                    kind = MeshSeqBiquad.Kind.HIGHPASS,
                    frequency = HAT_HP_HZ,
                    q = DEFAULT_WEB_AUDIO_HIGHPASS_Q,
                    sampleRate = sampleRate,
                )
            }
            SOUND_OPEN_HAT -> {
                bodyDuration = OPEN_HAT_BODY_SECONDS
                filter = MeshSeqBiquad(
                    kind = MeshSeqBiquad.Kind.HIGHPASS,
                    frequency = HAT_HP_HZ,
                    q = DEFAULT_WEB_AUDIO_HIGHPASS_Q,
                    sampleRate = sampleRate,
                )
            }
            SOUND_CLAP -> {
                bodyDuration = CLAP_BODY_SECONDS
                filter = MeshSeqBiquad(
                    kind = MeshSeqBiquad.Kind.BANDPASS,
                    frequency = CLAP_BP_HZ,
                    q = CLAP_BP_Q,
                    sampleRate = sampleRate,
                )
            }
            SOUND_LOW_BLOCK -> {
                bodyDuration = BLOCK_BODY_SECONDS
                filter = MeshSeqBiquad(
                    kind = MeshSeqBiquad.Kind.BANDPASS,
                    frequency = LOW_BLOCK_FREQ_HZ * BLOCK_BP_MULT,
                    q = BLOCK_BP_Q,
                    sampleRate = sampleRate,
                )
            }
            SOUND_HIGH_BLOCK -> {
                bodyDuration = BLOCK_BODY_SECONDS
                filter = MeshSeqBiquad(
                    kind = MeshSeqBiquad.Kind.BANDPASS,
                    frequency = HIGH_BLOCK_FREQ_HZ * BLOCK_BP_MULT,
                    q = BLOCK_BP_Q,
                    sampleRate = sampleRate,
                )
            }
            else -> {
                bodyDuration = CRASH_BODY_SECONDS
                filter = MeshSeqBiquad(
                    kind = MeshSeqBiquad.Kind.HIGHPASS,
                    frequency = CRASH_HP_HZ,
                    q = DEFAULT_WEB_AUDIO_HIGHPASS_Q,
                    sampleRate = sampleRate,
                )
            }
        }
        totalSamples = maxOf(1, ((bodyDuration + DEFAULT_STOP_PADDING) * sampleRate).roundToInt())
    }

    val isFinished: Boolean
        get() = elapsedSamples >= totalSamples

    val currentActivityEstimate: Float
        get() {
            val progress = elapsedSamples.toDouble() / totalSamples.toDouble()
            return gain * maxOf(0.0, 1.0 - progress).toFloat()
        }

    fun nextSample(noise: FloatArray): Float {
        if (isFinished) return 0f
        val t = elapsedSamples.toDouble() / sampleRate
        elapsedSamples += 1

        val raw = when (sound) {
            SOUND_KICK -> renderKick(t)
            SOUND_SNARE -> renderSnare(t, nextNoiseSample(noise))
            SOUND_CLOSED_HAT -> renderHat(t, decay = CLOSED_HAT_BODY_SECONDS, noise = nextNoiseSample(noise))
            SOUND_OPEN_HAT -> renderHat(t, decay = OPEN_HAT_BODY_SECONDS, noise = nextNoiseSample(noise))
            SOUND_CLAP -> renderClap(t, nextNoiseSample(noise))
            SOUND_LOW_BLOCK -> renderBlock(t, baseFreq = LOW_BLOCK_FREQ_HZ)
            SOUND_HIGH_BLOCK -> renderBlock(t, baseFreq = HIGH_BLOCK_FREQ_HZ)
            else -> renderCrash(t, nextNoiseSample(noise))
        }
        return raw.toFloat() * gain
    }

    private fun nextNoiseSample(noise: FloatArray): Float {
        if (noise.isEmpty()) return 0f
        val idx = noiseCursor % noise.size
        noiseCursor += 1
        return noise[idx]
    }

    private fun renderKick(t: Double): Double {
        val freq = expRamp(from = KICK_START_HZ, to = KICK_END_HZ, time = t, duration = KICK_PITCH_DECAY)
        phaseA = (phaseA + freq / sampleRate) % 1.0
        val osc = sin(2.0 * PI * phaseA)
        return osc * attackDecayEnvelope(time = t, attack = FAST_ATTACK, peak = KICK_PEAK, decay = KICK_DECAY)
    }

    private fun renderSnare(t: Double, noise: Float): Double {
        val filtered = (filter?.process(noise) ?: noise).toDouble()
        val noisePart = filtered * attackDecayEnvelope(
            time = t,
            attack = FAST_ATTACK,
            peak = SNARE_NOISE_PEAK,
            decay = SNARE_NOISE_DECAY,
        )

        val toneFreq = expRamp(
            from = SNARE_TONE_START_HZ,
            to = SNARE_TONE_END_HZ,
            time = t,
            duration = SNARE_PITCH_DECAY,
        )
        phaseA = (phaseA + toneFreq / sampleRate) % 1.0
        val tri = if (phaseA < HALF) (TRI_SLOPE * phaseA - 1.0) else (TRI_OFFSET - TRI_SLOPE * phaseA)
        val tonePart = tri * attackDecayEnvelope(
            time = t,
            attack = FAST_ATTACK,
            peak = SNARE_TONE_PEAK,
            decay = SNARE_TONE_DECAY,
        )
        return noisePart + tonePart
    }

    private fun renderHat(t: Double, decay: Double, noise: Float): Double {
        val filtered = (filter?.process(noise) ?: noise).toDouble()
        return filtered * attackDecayEnvelope(time = t, attack = FAST_ATTACK, peak = HAT_PEAK, decay = decay)
    }

    private fun renderClap(t: Double, noise: Float): Double {
        val filtered = (filter?.process(noise) ?: noise).toDouble()
        val env = when {
            t < CLAP_TAP_1 -> expRamp(from = CLAP_TAP_START, to = CLAP_TAP_END, time = t, duration = CLAP_TAP_DECAY)
            t < CLAP_TAP_2 -> expRamp(
                from = CLAP_TAP_START,
                to = CLAP_TAP_END,
                time = t - CLAP_TAP_1,
                duration = CLAP_TAP_DECAY,
            )
            t < CLAP_TAP_3 -> expRamp(
                from = CLAP_TAP_START,
                to = CLAP_TAP_END,
                time = t - CLAP_TAP_2,
                duration = CLAP_TAP_DECAY,
            )
            t < CLAP_TAIL_END -> expRamp(
                from = CLAP_TAIL_START,
                to = ENV_FLOOR,
                time = t - CLAP_TAP_3,
                duration = CLAP_TAIL_END - CLAP_TAP_3,
            )
            else -> 0.0
        }
        return filtered * env
    }

    private fun renderBlock(t: Double, baseFreq: Double): Double {
        val freq = expRamp(from = baseFreq * BLOCK_PITCH_MULT, to = baseFreq, time = t, duration = BLOCK_PITCH_DECAY)
        val dt = freq / sampleRate
        phaseA = (phaseA + dt) % 1.0
        val sq = MeshSeqWaveTableBank.oscillatorSample(
            phase = phaseA,
            phaseIncrement = dt,
            waveform = MeshSeqWaveform.Square,
            harmonicTable = null,
        )
        val filtered = (filter?.process(sq) ?: sq).toDouble()
        return filtered * attackDecayEnvelope(time = t, attack = FAST_ATTACK, peak = BLOCK_PEAK, decay = BLOCK_DECAY)
    }

    private fun renderCrash(t: Double, noise: Float): Double {
        val filtered = (filter?.process(noise) ?: noise).toDouble()
        return filtered * attackDecayEnvelope(
            time = t,
            attack = CRASH_ATTACK,
            peak = CRASH_PEAK,
            decay = CRASH_BODY_SECONDS,
        )
    }

    private companion object {
        const val SOUND_KICK = 0
        const val SOUND_SNARE = 1
        const val SOUND_CLOSED_HAT = 2
        const val SOUND_OPEN_HAT = 3
        const val SOUND_CLAP = 4
        const val SOUND_LOW_BLOCK = 5
        const val SOUND_HIGH_BLOCK = 6

        const val ENV_FLOOR = 0.0001
        const val DEFAULT_STOP_PADDING = 0.05
        const val DEFAULT_WEB_AUDIO_HIGHPASS_Q = 1.0
        const val FAST_ATTACK = 0.001
        const val HALF = 0.5
        const val TRI_SLOPE = 4.0
        const val TRI_OFFSET = 3.0

        const val KICK_BODY_SECONDS = 0.31
        const val KICK_START_HZ = 150.0
        const val KICK_END_HZ = 45.0
        const val KICK_PITCH_DECAY = 0.12
        const val KICK_PEAK = 0.9
        const val KICK_DECAY = 0.3

        const val SNARE_BODY_SECONDS = 0.17
        const val SNARE_HP_HZ = 1200.0
        const val SNARE_NOISE_PEAK = 0.42
        const val SNARE_NOISE_DECAY = 0.16
        const val SNARE_TONE_START_HZ = 220.0
        const val SNARE_TONE_END_HZ = 160.0
        const val SNARE_PITCH_DECAY = 0.05
        const val SNARE_TONE_PEAK = 0.32
        const val SNARE_TONE_DECAY = 0.07

        const val CLOSED_HAT_BODY_SECONDS = 0.045
        const val OPEN_HAT_BODY_SECONDS = 0.3
        const val HAT_HP_HZ = 7000.0
        const val HAT_PEAK = 0.26

        const val CLAP_BODY_SECONDS = 0.21
        const val CLAP_BP_HZ = 1400.0
        const val CLAP_BP_Q = 1.2
        const val CLAP_TAP_1 = 0.011
        const val CLAP_TAP_2 = 0.022
        const val CLAP_TAP_3 = 0.031
        const val CLAP_TAIL_END = 0.2
        const val CLAP_TAP_START = 0.5
        const val CLAP_TAP_END = 0.06
        const val CLAP_TAP_DECAY = 0.009
        const val CLAP_TAIL_START = 0.4

        const val BLOCK_BODY_SECONDS = 0.08
        const val LOW_BLOCK_FREQ_HZ = 392.0
        const val HIGH_BLOCK_FREQ_HZ = 587.0
        const val BLOCK_BP_MULT = 1.5
        const val BLOCK_BP_Q = 1.4
        const val BLOCK_PITCH_MULT = 1.06
        const val BLOCK_PITCH_DECAY = 0.012
        const val BLOCK_PEAK = 0.55
        const val BLOCK_DECAY = 0.07

        const val CRASH_BODY_SECONDS = 1.1
        const val CRASH_HP_HZ = 4500.0
        const val CRASH_ATTACK = 0.003
        const val CRASH_PEAK = 0.28

        fun attackDecayEnvelope(time: Double, attack: Double, peak: Double, decay: Double): Double {
            if (time < attack) {
                return expRamp(from = ENV_FLOOR, to = peak, time = time, duration = attack)
            }
            val decayTime = time - attack
            if (decayTime >= decay) return 0.0
            return expRamp(from = peak, to = ENV_FLOOR, time = decayTime, duration = decay)
        }

        fun expRamp(from: Double, to: Double, time: Double, duration: Double): Double {
            if (duration <= 0.0) return to
            val ratio = (time / duration).coerceIn(0.0, 1.0)
            return from * (to / from).pow(ratio)
        }
    }
}
