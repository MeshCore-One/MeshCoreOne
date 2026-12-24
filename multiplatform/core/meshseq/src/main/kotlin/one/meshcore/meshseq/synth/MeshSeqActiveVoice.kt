package one.meshcore.meshseq.synth

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

internal class MeshSeqActiveVoice(
    instrument: Int,
    pitch: Int,
    fromPitch: Int?,
    private val fastArp: MeshSeqRenderPlan.FastArp? = null,
    durationSeconds: Double,
    mixGain: Float,
    phaseOffset: Double,
    private val sampleRate: Double,
    noiseOffset: Int,
) {
    private class OscLayer(
        val ratio: Double,
        val normalizedLevel: Float,
        val detuneRatio: Double,
        var phase: Double,
        var fmPhase: Double,
    )

    val mixGain: Float
    private val instrumentIndex: Int
    private val recipe: MeshSeqInstrumentRecipe
    private val harmonicTable: FloatArray?
    private val baseFreq: Double
    private val endSample: Int
    private val stopSample: Int
    private val attackSamples: Int
    private val peakEnv: Double
    private val sustainEnv: Double
    private val decayCoeff: Double
    private val releaseCoeff: Double

    private var elapsedSamples: Int = 0
    private var envLevel: Double = 0.0
    private val layers: List<OscLayer>
    private var tremPhase: Double = 0.0
    private var vibPhase: Double = 0.0
    private var partialPhase: Double = 0.0
    private var partialEnv: Double
    private val partialCoeff: Double

    private val glideCentsStart: Double
    private val glideSamples: Int
    private var bendCentsCurrent: Double
    private val bendCoeff: Double
    private val fmCoeff: Double
    private var fmDepthRatio: Double

    private var mainFilter: MeshSeqBiquad? = null
    private var brightFilter: MeshSeqBiquad? = null
    private var fadeBrightWeight: Double = 1.0
    private val fadeSweepCoeff: Double
    private var currentSweepCutoff: Double = 0.0
    private val targetCutoff: Double
    private val sweepCoeff: Double

    private var noiseBurstFilter: MeshSeqBiquad? = null
    private var noiseBurstEnv: Double = 0.0
    private val noiseBurstCoeff: Double
    private var noiseBurstCursor: Int = noiseOffset
    private var pitchedNoiseCursor: Int = noiseOffset
    private var pitchedNoiseAccPhase: Double = 0.0

    private val echoBuffer: FloatArray
    private var echoCursor: Int = 0

    init {
        val clampedInstrument = if (instrument in 0 until MeshSeqInstrumentTables.INSTRUMENT_COUNT) {
            instrument
        } else {
            MeshSeqInstrumentTables.DEFAULT_VOICE_INDEX
        }
        val selectedRecipe = MeshSeqInstrumentTables.recipe(clampedInstrument)
        this.instrumentIndex = clampedInstrument
        this.recipe = selectedRecipe
        this.harmonicTable = if (selectedRecipe.waveform is MeshSeqWaveform.Harmonics) {
            MeshSeqWaveTableBank.harmonicTables[clampedInstrument]
        } else {
            null
        }
        this.baseFreq = CONCERT_A_HZ * 2.0.pow((pitch - MIDI_A4).toDouble() / SEMITONES_PER_OCTAVE)
        this.mixGain = mixGain * MeshSeqInstrumentTables.level(clampedInstrument)

        val duration = maxOf(MIN_DURATION_SECONDS, durationSeconds)
        val endSec = if (selectedRecipe.isReverse) {
            duration
        } else {
            maxOf(MIN_END_SECONDS, duration - minOf(MAX_RELEASE_TRIM_SECONDS, duration * RELEASE_TRIM_FRACTION))
        }
        val release = selectedRecipe.release.toDouble()
        val echoTail = if (selectedRecipe.hasEcho) selectedRecipe.echoDelay.toDouble() * ECHO_TAIL_MULTIPLIER else 0.0
        val stopSec = endSec + release * TAIL_RELEASE_MULTIPLIER + STOP_PADDING_SECONDS + echoTail

        this.endSample = maxOf(1, (endSec * sampleRate).roundToInt())
        this.stopSample = maxOf(this.endSample + 1, (stopSec * sampleRate).roundToInt())

        val attack = selectedRecipe.attack.toDouble()
        val decay = selectedRecipe.decay.toDouble()
        this.sustainEnv = selectedRecipe.sustain.toDouble()
        val topSec = minOf(attack, endSec)
        this.attackSamples = maxOf(0, (topSec * sampleRate).roundToInt())
        this.peakEnv = if (attack > 0.0) minOf(1.0, topSec / attack) else 1.0
        if (selectedRecipe.isReverse) {
            this.envLevel = REVERB_FLOOR
        } else if (attackSamples == 0) {
            this.envLevel = peakEnv
        }
        this.decayCoeff = MeshSeqAudioCurves.expTargetCoeff(decay / ENV_TIME_DIVISOR, sampleRate)
        val relConstant = if (selectedRecipe.isReverse) {
            ENV_FADE_TIME_CONSTANT
        } else {
            maxOf(MIN_RELEASE_CONSTANT, release / ENV_TIME_DIVISOR)
        }
        this.releaseCoeff = MeshSeqAudioCurves.expTargetCoeff(relConstant, sampleRate)

        this.layers = buildLayers(selectedRecipe = selectedRecipe, phaseOffset = phaseOffset)

        if (fastArp != null) {
            this.glideCentsStart = 0.0
            this.glideSamples = 0
            this.bendCentsCurrent = 0.0
            this.bendCoeff = 0.0
        } else if (fromPitch != null && fromPitch != pitch) {
            val semis = fromPitch - pitch
            this.glideCentsStart = semis.toDouble() * CENTS_PER_SEMITONE
            val gTime = minOf(
                MAX_GLIDE_SECONDS,
                GLIDE_BASE_SECONDS + GLIDE_PER_SEMITONE * abs(semis).toDouble(),
                duration * HALF,
            )
            this.glideSamples = maxOf(1, (gTime * sampleRate).roundToInt())
            this.bendCentsCurrent = 0.0
            this.bendCoeff = 0.0
        } else {
            this.glideCentsStart = 0.0
            this.glideSamples = 0
            this.bendCentsCurrent = if (selectedRecipe.hasBend) {
                selectedRecipe.bendSemitones.toDouble() * CENTS_PER_SEMITONE
            } else {
                0.0
            }
            this.bendCoeff = if (selectedRecipe.hasBend) {
                MeshSeqAudioCurves.expTargetCoeff(selectedRecipe.bendTime.toDouble() / ENV_TIME_DIVISOR, sampleRate)
            } else {
                0.0
            }
        }

        this.fmCoeff = if (selectedRecipe.hasFM) {
            MeshSeqAudioCurves.expTargetCoeff(selectedRecipe.fmDecay.toDouble() / ENV_TIME_DIVISOR, sampleRate)
        } else {
            0.0
        }
        this.fmDepthRatio = selectedRecipe.fmIndex.toDouble()

        this.partialEnv = if (selectedRecipe.hasPercussivePartial) selectedRecipe.partialLevel.toDouble() else 0.0
        this.partialCoeff = if (selectedRecipe.hasPercussivePartial) {
            MeshSeqAudioCurves.expTargetCoeff(selectedRecipe.partialDecay.toDouble() / ENV_TIME_DIVISOR, sampleRate)
        } else {
            0.0
        }

        val lowpassOffset = if (selectedRecipe.isBandpass) 0.0 else MeshSeqSynthConstants.LOWPASS_OFFSET_HZ
        val cut = minOf(
            MeshSeqSynthConstants.LOWPASS_CEILING_HZ,
            baseFreq * selectedRecipe.lowpassMultiplier.toDouble() + lowpassOffset,
        )
        this.targetCutoff = cut
        this.fadeSweepCoeff = MeshSeqAudioCurves.expTargetCoeff(
            selectedRecipe.filterEnvTime.toDouble() / ENV_TIME_DIVISOR,
            sampleRate,
        )
        this.sweepCoeff = fadeSweepCoeff

        initMainFilters(selectedRecipe = selectedRecipe, cut = cut)
        this.noiseBurstCoeff = initNoiseBurst(selectedRecipe = selectedRecipe)
        this.echoBuffer = if (selectedRecipe.hasEcho) {
            val delaySamples = maxOf(1, (selectedRecipe.echoDelay.toDouble() * sampleRate).roundToInt())
            FloatArray(delaySamples)
        } else {
            FloatArray(0)
        }
    }

    private fun buildLayers(selectedRecipe: MeshSeqInstrumentRecipe, phaseOffset: Double): List<OscLayer> {
        val totalWeight = maxOf(
            MIN_LAYER_WEIGHT,
            (1.0 + selectedRecipe.extraOscillators.sumOf { it.level.toDouble() }).toFloat(),
        )
        val initialPhase = phaseOffset % 1.0
        val builtLayers = ArrayList<OscLayer>(1 + selectedRecipe.extraOscillators.size)
        builtLayers.add(
            OscLayer(
                ratio = 1.0,
                normalizedLevel = 1.0f / totalWeight,
                detuneRatio = 1.0,
                phase = initialPhase,
                fmPhase = initialPhase,
            ),
        )
        for (extra in selectedRecipe.extraOscillators) {
            builtLayers.add(
                OscLayer(
                    ratio = extra.ratio.toDouble(),
                    normalizedLevel = extra.level / totalWeight,
                    detuneRatio = 2.0.pow(extra.detuneCents.toDouble() / CENTS_PER_OCTAVE),
                    phase = initialPhase,
                    fmPhase = initialPhase,
                ),
            )
        }
        return builtLayers
    }

    private fun initMainFilters(selectedRecipe: MeshSeqInstrumentRecipe, cut: Double) {
        if (selectedRecipe.lowpassMultiplier <= 0f) return
        val kind = if (selectedRecipe.isBandpass) MeshSeqBiquad.Kind.BANDPASS else MeshSeqBiquad.Kind.LOWPASS
        val q = (selectedRecipe.resonance ?: if (selectedRecipe.isBandpass) 1.0f else DEFAULT_LOWPASS_Q).toDouble()
        val opened = cut * (1.0 + selectedRecipe.filterEnvAmount.toDouble())
        val brightCut = minOf(
            MeshSeqSynthConstants.OPENED_LOWPASS_CEILING_HZ,
            maxOf(MeshSeqSynthConstants.MINIMUM_CUTOFF_HZ, opened),
        )
        if (selectedRecipe.filterEnvAmount != 0f && selectedRecipe.usesFadeSweep) {
            brightFilter = MeshSeqBiquad(kind = kind, frequency = brightCut, q = q, sampleRate = sampleRate)
            mainFilter = MeshSeqBiquad(kind = kind, frequency = cut, q = q, sampleRate = sampleRate)
        } else if (selectedRecipe.filterEnvAmount != 0f) {
            currentSweepCutoff = brightCut
            mainFilter = MeshSeqBiquad(kind = kind, frequency = brightCut, q = q, sampleRate = sampleRate)
        } else {
            mainFilter = MeshSeqBiquad(kind = kind, frequency = cut, q = q, sampleRate = sampleRate)
        }
    }

    private fun initNoiseBurst(selectedRecipe: MeshSeqInstrumentRecipe): Double {
        if (!selectedRecipe.hasNoiseBurst) return 0.0
        val nzFreq = minOf(MAX_NOISE_FILTER_HZ, baseFreq * selectedRecipe.noiseFilterMultiplier.toDouble())
        noiseBurstFilter = MeshSeqBiquad(
            kind = MeshSeqBiquad.Kind.BANDPASS,
            frequency = nzFreq,
            q = NOISE_BURST_Q,
            sampleRate = sampleRate,
        )
        noiseBurstEnv = selectedRecipe.noiseLevel.toDouble()
        return MeshSeqAudioCurves.expTargetCoeff(
            selectedRecipe.noiseDecay.toDouble() / ENV_TIME_DIVISOR,
            sampleRate,
        )
    }

    val isFinished: Boolean
        get() = elapsedSamples >= stopSample

    val currentActivityEstimate: Float
        get() = envLevel.toFloat() * mixGain

    fun nextSample(noise: FloatArray): Float {
        if (isFinished) return 0f
        val idx = elapsedSamples
        elapsedSamples += 1

        val pitchRatio = computePitchRatio(atSample = idx)
        var signal = synthesizeSource(pitchRatio = pitchRatio, noise = noise)

        val nzFilter = noiseBurstFilter
        if (noiseBurstEnv > ACTIVITY_EPSILON && nzFilter != null) {
            val rawNoise = if (noise.isEmpty()) {
                0f
            } else {
                val sample = noise[noiseBurstCursor % noise.size]
                noiseBurstCursor += 1
                sample
            }
            val filteredNoise = nzFilter.process(rawNoise)
            signal += filteredNoise * noiseBurstEnv.toFloat()
            val target = if (idx < endSample) recipe.noiseLevel.toDouble() * NOISE_SUSTAIN_SCALE else 0.0
            val coeff = if (idx < endSample) noiseBurstCoeff else releaseCoeff
            noiseBurstEnv += (target - noiseBurstEnv) * coeff
        }

        signal = applyFilter(signal = signal, idx = idx)

        if (recipe.drive > 0f) {
            val norm = tanh(recipe.drive)
            if (norm > ACTIVITY_EPSILON_FLOAT) {
                signal = tanh(recipe.drive * signal) / norm
            }
        }

        if (recipe.hasTremolo) {
            tremPhase = (tremPhase + recipe.tremoloRateHz.toDouble() / sampleRate) % 1.0
            val lfo = sin(2.0 * PI * tremPhase).toFloat()
            val halfDepth = recipe.tremoloDepth * HALF_FLOAT
            signal *= (1.0f - halfDepth) + halfDepth * lfo
        }

        val amp = advanceEnvelope(atSample = idx)
        var outSample = signal * amp.toFloat() * mixGain

        if (echoBuffer.isNotEmpty()) {
            val delayed = echoBuffer[echoCursor]
            val wet = delayed * recipe.echoFeedback
            outSample += wet
            echoBuffer[echoCursor] = outSample
            echoCursor = (echoCursor + 1) % echoBuffer.size
        }

        return outSample
    }

    private fun applyFilter(signal: Float, idx: Int): Float {
        val bright = brightFilter
        val main = mainFilter
        if (bright != null && main != null) {
            val brightOut = bright.process(signal)
            val darkOut = main.process(signal)
            val bw = fadeBrightWeight.toFloat()
            fadeBrightWeight += (0.0 - fadeBrightWeight) * fadeSweepCoeff
            return brightOut * bw + darkOut * (1.0f - bw)
        }
        if (main != null) {
            if (recipe.filterEnvAmount != 0f) {
                currentSweepCutoff += (targetCutoff - currentSweepCutoff) * sweepCoeff
                if ((idx and FILTER_SWEEP_UPDATE_MASK) == 0) {
                    val kind = if (recipe.isBandpass) MeshSeqBiquad.Kind.BANDPASS else MeshSeqBiquad.Kind.LOWPASS
                    val q = (recipe.resonance ?: if (recipe.isBandpass) 1.0f else DEFAULT_LOWPASS_Q).toDouble()
                    main.configure(kind = kind, frequency = currentSweepCutoff, q = q, sampleRate = sampleRate)
                }
            }
            return main.process(signal)
        }
        return signal
    }

    private fun computePitchRatio(atSample: Int): Double {
        var cents = 0.0
        if (fastArp != null && fastArp.semitoneOffsets.isNotEmpty()) {
            val elapsedSeconds = atSample.toDouble() / sampleRate
            val rawStep = floor(elapsedSeconds / fastArp.stepSeconds).toInt()
            val stepIndex = rawStep.coerceIn(0, MeshSeqSynthConstants.MAX_FAST_ARP_STEPS - 1)
            val semitones = fastArp.semitoneOffsets[stepIndex % fastArp.semitoneOffsets.size]
            cents += semitones.toDouble() * CENTS_PER_SEMITONE
        } else if (glideSamples > 0) {
            if (atSample < glideSamples) {
                cents += glideCentsStart * (1.0 - atSample.toDouble() / glideSamples.toDouble())
            }
        } else if (bendCentsCurrent != 0.0) {
            cents += bendCentsCurrent
            bendCentsCurrent += (0.0 - bendCentsCurrent) * bendCoeff
        }

        if (recipe.hasVibrato) {
            vibPhase = (vibPhase + recipe.vibratoRateHz.toDouble() / sampleRate) % 1.0
            val t = atSample.toDouble() / sampleRate
            val rampDuration = recipe.vibratoDelay.toDouble() + VIBRATO_RAMP_BASE_SECONDS
            val depthFactor = if (t < rampDuration) t / maxOf(rampDuration, MIN_DURATION_SECONDS) else 1.0
            cents += sin(2.0 * PI * vibPhase) * recipe.vibratoDepthCents.toDouble() * depthFactor
        }

        return if (cents == 0.0) 1.0 else 2.0.pow(cents / CENTS_PER_OCTAVE)
    }

    private fun synthesizeSource(pitchRatio: Double, noise: FloatArray): Float {
        if (recipe.isPitchedNoise) {
            if (noise.isEmpty()) return 0f
            val count = noise.size
            val intIdx = pitchedNoiseAccPhase.toInt() % count
            val frac = (pitchedNoiseAccPhase - floor(pitchedNoiseAccPhase)).toFloat()
            val s0 = noise[intIdx]
            val s1 = noise[(intIdx + 1) % count]
            pitchedNoiseAccPhase += pitchRatio
            return s0 + (s1 - s0) * frac
        }

        var sum = 0f
        for (layer in layers) {
            val layerFreq = baseFreq * layer.ratio * layer.detuneRatio * pitchRatio
            var instFreq = layerFreq
            if (recipe.hasFM) {
                val modFreq = baseFreq * layer.ratio * recipe.fmRatio.toDouble()
                layer.fmPhase = wrappedPhase(layer.fmPhase + modFreq / sampleRate)
                instFreq += layerFreq * fmDepthRatio * sin(2.0 * PI * layer.fmPhase)
            }
            val dt = instFreq / sampleRate
            layer.phase = wrappedPhase(layer.phase + dt)
            sum += MeshSeqWaveTableBank.oscillatorSample(
                phase = layer.phase,
                phaseIncrement = abs(dt),
                waveform = recipe.waveform,
                harmonicTable = harmonicTable,
            ) * layer.normalizedLevel
        }

        if (recipe.hasFM) {
            val fmTarget = recipe.fmIndex.toDouble() * FM_TARGET_SCALE
            fmDepthRatio += (fmTarget - fmDepthRatio) * fmCoeff
        }

        if (recipe.hasPercussivePartial && partialEnv > ACTIVITY_EPSILON) {
            val pFreq = baseFreq * recipe.partialRatio.toDouble()
            partialPhase = (partialPhase + pFreq / sampleRate) % 1.0
            sum += (sin(2.0 * PI * partialPhase) * partialEnv).toFloat()
            partialEnv += (0.0 - partialEnv) * partialCoeff
        }

        return sum
    }

    private fun wrappedPhase(phase: Double): Double {
        var wrapped = phase % 1.0
        if (wrapped < 0.0) wrapped += 1.0
        return wrapped
    }

    private fun advanceEnvelope(atSample: Int): Double {
        val current = envLevel
        if (recipe.isReverse) {
            if (atSample < endSample) {
                val ratio = (atSample + 1).toDouble() / endSample.toDouble()
                envLevel = REVERB_FLOOR.pow(1.0 - ratio)
            } else {
                envLevel += (0.0 - envLevel) * releaseCoeff
            }
            return current
        }

        if (atSample >= endSample) {
            envLevel += (0.0 - envLevel) * releaseCoeff
        } else if (atSample < attackSamples) {
            envLevel = peakEnv * (atSample + 1).toDouble() / attackSamples.toDouble()
        } else if (sustainEnv < 1.0) {
            envLevel += (sustainEnv - envLevel) * decayCoeff
        }
        return current
    }

    private companion object {
        const val REVERB_FLOOR = 0.0001
        const val ENV_FADE_TIME_CONSTANT = 0.01
        const val FILTER_SWEEP_UPDATE_MASK = 31
        const val GLIDE_BASE_SECONDS = 0.072
        const val GLIDE_PER_SEMITONE = 0.008
        const val MAX_GLIDE_SECONDS = 0.16
        const val CENTS_PER_SEMITONE = 100.0
        const val CENTS_PER_OCTAVE = 1200.0
        const val CONCERT_A_HZ = 440.0
        const val MIDI_A4 = 69
        const val SEMITONES_PER_OCTAVE = 12.0
        const val MIN_DURATION_SECONDS = 0.001
        const val MIN_END_SECONDS = 0.03
        const val MAX_RELEASE_TRIM_SECONDS = 0.02
        const val RELEASE_TRIM_FRACTION = 0.1
        const val ECHO_TAIL_MULTIPLIER = 6.0
        const val TAIL_RELEASE_MULTIPLIER = 4.0
        const val STOP_PADDING_SECONDS = 0.05
        const val ENV_TIME_DIVISOR = 3.0
        const val MIN_RELEASE_CONSTANT = 0.0005
        const val MIN_LAYER_WEIGHT = 1e-6f
        const val HALF = 0.5
        const val HALF_FLOAT = 0.5f
        const val DEFAULT_LOWPASS_Q = 0.7f
        const val MAX_NOISE_FILTER_HZ = 15000.0
        const val NOISE_BURST_Q = 0.8
        const val ACTIVITY_EPSILON = 1e-6
        const val ACTIVITY_EPSILON_FLOAT = 1e-6f
        const val NOISE_SUSTAIN_SCALE = 0.35
        const val VIBRATO_RAMP_BASE_SECONDS = 0.05
        const val FM_TARGET_SCALE = 0.15
    }
}
