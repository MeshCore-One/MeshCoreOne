package one.meshcore.meshseq.synth

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

internal object MeshSeqWaveTableBank {
    const val TABLE_SIZE = 2048
    private const val WEB_AUDIO_SAW_PHASE_OFFSET = 0.5
    private const val HALF = 0.5
    private const val TRI_SLOPE = 4.0
    private const val TRI_OFFSET = 3.0
    private const val SAW_SCALE = 2.0
    private const val MAX_POLYBLEP_DT = 0.5

    val harmonicTables: Map<Int, FloatArray> by lazy {
        val result = HashMap<Int, FloatArray>()
        val twoPiOverN = 2.0f * PI.toFloat() / TABLE_SIZE.toFloat()
        for ((index, recipe) in MeshSeqInstrumentTables.recipes.withIndex()) {
            val waveform = recipe.waveform as? MeshSeqWaveform.Harmonics ?: continue
            val table = FloatArray(TABLE_SIZE + 1)
            var peak = 0f
            for (sampleIndex in 0 until TABLE_SIZE) {
                val baseAngle = sampleIndex.toFloat() * twoPiOverN
                var sum = 0f
                for ((harmonicOffset, amplitude) in waveform.amplitudes.withIndex()) {
                    if (amplitude != 0f) {
                        sum += amplitude * sin((harmonicOffset + 1).toFloat() * baseAngle)
                    }
                }
                table[sampleIndex] = sum
                peak = maxOf(peak, abs(sum))
            }
            if (peak > 0f) {
                val scale = 1f / peak
                for (sampleIndex in 0 until TABLE_SIZE) {
                    table[sampleIndex] *= scale
                }
            }
            table[TABLE_SIZE] = table[0]
            result[index] = table
        }
        result
    }

    fun oscillatorSample(
        phase: Double,
        phaseIncrement: Double,
        waveform: MeshSeqWaveform,
        harmonicTable: FloatArray?,
    ): Float = when (waveform) {
        is MeshSeqWaveform.Sine -> sin(2.0 * PI * phase).toFloat()
        is MeshSeqWaveform.Triangle -> {
            val t = if (phase < HALF) (TRI_SLOPE * phase - 1.0) else (TRI_OFFSET - TRI_SLOPE * phase)
            t.toFloat()
        }
        is MeshSeqWaveform.Sawtooth -> {
            val shifted = phase + WEB_AUDIO_SAW_PHASE_OFFSET
            val wrapped = if (shifted >= 1.0) shifted - 1.0 else shifted
            var sample = SAW_SCALE * wrapped - 1.0
            sample -= polyBLEP(phase = wrapped, dt = phaseIncrement)
            sample.toFloat()
        }
        is MeshSeqWaveform.Square -> {
            var sample = if (phase < HALF) 1.0 else -1.0
            sample += polyBLEP(phase = phase, dt = phaseIncrement)
            val shifted = phase + HALF
            val halfPhase = if (shifted >= 1.0) shifted - 1.0 else shifted
            sample -= polyBLEP(phase = halfPhase, dt = phaseIncrement)
            sample.toFloat()
        }
        is MeshSeqWaveform.Harmonics -> {
            if (harmonicTable == null) {
                sin(2.0 * PI * phase).toFloat()
            } else {
                val scaled = phase * TABLE_SIZE.toDouble()
                val idx = scaled.toInt()
                val frac = (scaled - idx.toDouble()).toFloat()
                val clamped = idx and (TABLE_SIZE - 1)
                harmonicTable[clamped] + (harmonicTable[clamped + 1] - harmonicTable[clamped]) * frac
            }
        }
    }

    private fun polyBLEP(phase: Double, dt: Double): Double {
        if (dt <= 0.0 || dt >= MAX_POLYBLEP_DT) return 0.0
        if (phase < dt) {
            val x = phase / dt
            return x + x - x * x - 1.0
        }
        if (phase > 1.0 - dt) {
            val x = (phase - 1.0) / dt
            return x * x + x + x + 1.0
        }
        return 0.0
    }
}

class MeshSeqNoiseTable(sampleRate: Double, deterministic: Boolean) {
    private data class CacheKey(val length: Int, val deterministic: Boolean)

    val samples: FloatArray

    init {
        val durationFactor = if (deterministic) DETERMINISTIC_SECONDS else NON_DETERMINISTIC_SECONDS
        val length = maxOf(1, (sampleRate * durationFactor).roundToInt())
        val key = CacheKey(length = length, deterministic = deterministic)
        val cached = cache[key]
        if (cached != null) {
            samples = cached
        } else {
            val buffer = FloatArray(length)
            var seed = if (deterministic) DETERMINISTIC_SEED else NON_DETERMINISTIC_SEED
            for (i in 0 until length) {
                seed = (seed * LCG_MULTIPLIER + LCG_INCREMENT) and LCG_MASK
                buffer[i] = (seed.toDouble() / LCG_HALF_RANGE - 1.0).toFloat()
            }
            samples = cache.putIfAbsent(key, buffer) ?: buffer
        }
    }

    private companion object {
        private const val DETERMINISTIC_SECONDS = 2.0
        private const val NON_DETERMINISTIC_SECONDS = 1.0
        private const val DETERMINISTIC_SEED = 12345L
        private const val NON_DETERMINISTIC_SEED = 67891L
        private const val LCG_MULTIPLIER = 1_103_515_245L
        private const val LCG_INCREMENT = 12345L
        private const val LCG_MASK = 0x7FFF_FFFFL
        private const val LCG_HALF_RANGE = 0x3FFF_FFFF.toDouble()
        private val cache = ConcurrentHashMap<CacheKey, FloatArray>()
    }
}

internal class MeshSeqBiquad(kind: Kind, frequency: Double, q: Double, sampleRate: Double) {
    enum class Kind {
        LOWPASS,
        BANDPASS,
        HIGHPASS,
    }

    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    init {
        configure(kind = kind, frequency = frequency, q = q, sampleRate = sampleRate)
    }

    fun configure(kind: Kind, frequency: Double, q: Double, sampleRate: Double) {
        val minFreq = MINIMUM_FREQUENCY
        val maxFreq = maxOf(minFreq, sampleRate * NYQUIST_FRACTION)
        val clampedFreq = frequency.coerceIn(minFreq, maxFreq)
        val w0 = 2.0 * PI * clampedFreq / sampleRate
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val alpha = when (kind) {
            Kind.LOWPASS, Kind.HIGHPASS -> {
                val clampedQ = q.coerceIn(MINIMUM_DECIBEL_Q, MAXIMUM_DECIBEL_Q)
                sinW0 / (2.0 * DECIBEL_BASE.pow(clampedQ / DECIBEL_Q_DIVISOR))
            }
            Kind.BANDPASS -> sinW0 / (2.0 * maxOf(q, MINIMUM_LINEAR_Q))
        }
        val a0 = 1.0 + alpha

        when (kind) {
            Kind.LOWPASS -> {
                b0 = ((1.0 - cosW0) * HALF) / a0
                b1 = (1.0 - cosW0) / a0
                b2 = b0
            }
            Kind.HIGHPASS -> {
                b0 = ((1.0 + cosW0) * HALF) / a0
                b1 = -(1.0 + cosW0) / a0
                b2 = b0
            }
            Kind.BANDPASS -> {
                b0 = alpha / a0
                b1 = 0.0
                b2 = -alpha / a0
            }
        }
        a1 = (-COS_SCALE * cosW0) / a0
        a2 = (1.0 - alpha) / a0
    }

    fun process(input: Float): Float {
        val x = input.toDouble()
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1
        x1 = x
        y2 = y1
        y1 = if (y.isFinite()) y else 0.0
        return y1.toFloat()
    }

    private companion object {
        const val MINIMUM_FREQUENCY = 20.0
        const val COS_SCALE = 2.0
        const val NYQUIST_FRACTION = 0.45
        const val MINIMUM_DECIBEL_Q = -40.0
        const val MAXIMUM_DECIBEL_Q = 40.0
        const val MINIMUM_LINEAR_Q = 0.05
        const val DECIBEL_Q_DIVISOR = 20.0
        const val DECIBEL_BASE = 10.0
        const val HALF = 0.5
    }
}

internal object MeshSeqAudioCurves {
    fun expTargetCoeff(timeConstant: Double, sampleRate: Double): Double {
        if (timeConstant <= 0.0 || sampleRate <= 0.0) return 1.0
        return 1.0 - exp(-1.0 / (timeConstant * sampleRate))
    }

    fun softClip(sample: Float): Float {
        val clamped = sample.coerceIn(
            -MeshSeqSynthConstants.SOFT_CLIP_MAX_INPUT,
            MeshSeqSynthConstants.SOFT_CLIP_MAX_INPUT,
        )
        val mag = abs(clamped)
        if (mag <= MeshSeqSynthConstants.SOFT_CLIP_THRESHOLD) {
            return clamped
        }
        val sign = if (clamped < 0f) -1f else 1f
        val shaped = MeshSeqSynthConstants.SOFT_CLIP_THRESHOLD +
            MeshSeqSynthConstants.SOFT_CLIP_RANGE *
            tanh((mag - MeshSeqSynthConstants.SOFT_CLIP_THRESHOLD) / MeshSeqSynthConstants.SOFT_CLIP_RANGE)
        return sign * shaped
    }
}
