package one.meshcore.meshseq.synth

import androidx.compose.runtime.Immutable
import kotlin.math.pow

object MeshSeqSynthConstants {
    const val DEFAULT_SAMPLE_RATE = 44100.0
    const val HEADROOM_SAMPLE_RATE = 16000.0
    const val LOWPASS_CEILING_HZ = 16000.0
    const val OPENED_LOWPASS_CEILING_HZ = 18000.0
    const val LOWPASS_OFFSET_HZ = 300.0
    const val MINIMUM_CUTOFF_HZ = 20.0
    const val MAX_HEADROOM_SCAN_SECONDS = 30.0
    const val OUTPUT_GAIN = 1.4f
    const val DRUM_LEVEL = 0.5f
    val softHitGain: Float = 10.0.pow(-10.0 / 20.0).toFloat()
    const val HEADROOM_CEILING = 0.8f
    const val HEADROOM_MARGIN = 1.12f
    const val SOFT_CLIP_THRESHOLD = 0.8f
    const val SOFT_CLIP_RANGE = 0.12f
    const val SOFT_CLIP_MAX_INPUT = 2.0f
    const val MAX_ACTIVE_VOICES = 48
    const val MAX_ACTIVE_DRUMS = 16
    const val TAIL_FADE_SECONDS = 0.005
    const val MAX_TAIL_EXTENSION_SECONDS = 2.0
    const val MINIMUM_FAST_ARP_STEP_SECONDS = 0.001
    const val MAX_FAST_ARP_STEPS = 20000
    const val MILLISECONDS_PER_SECOND = 1000.0
}

@Immutable
sealed interface MeshSeqWaveform {
    data object Sine : MeshSeqWaveform

    data object Square : MeshSeqWaveform

    data object Sawtooth : MeshSeqWaveform

    data object Triangle : MeshSeqWaveform

    @Immutable
    data class Harmonics(val amplitudes: List<Float>) : MeshSeqWaveform
}

@Immutable
data class MeshSeqExtraOscillator(val ratio: Float, val level: Float, val detuneCents: Float)

@Immutable
data class MeshSeqRecipeEnvelope(
    val attack: Float = 0.005f,
    val decay: Float = 0.3f,
    val sustain: Float = 0.8f,
    val release: Float = 0.1f,
    val isReverse: Boolean = false,
)

@Immutable
data class MeshSeqRecipeFilter(
    val lowpassMultiplier: Float = 0f,
    val isBandpass: Boolean = false,
    val resonance: Float? = null,
    val envAmount: Float = 0f,
    val envTime: Float = 0.2f,
)

@Immutable
data class MeshSeqRecipePitchMod(
    val vibratoRateHz: Float = 0f,
    val vibratoDepthCents: Float = 0f,
    val vibratoDelay: Float = 0f,
    val bendSemitones: Float = 0f,
    val bendTime: Float = 0f,
)

@Immutable
data class MeshSeqRecipeNoise(
    val level: Float = 0f,
    val decay: Float = 0f,
    val filterMultiplier: Float = 0f,
    val isPitchedNoise: Boolean = false,
)

@Immutable
data class MeshSeqRecipeEffects(
    val tremoloRateHz: Float = 0f,
    val tremoloDepth: Float = 0f,
    val fmRatio: Float = 0f,
    val fmIndex: Float = 0f,
    val fmDecay: Float = 0f,
    val partialRatio: Float = 0f,
    val partialLevel: Float = 0f,
    val partialDecay: Float = 0f,
    val drive: Float = 0f,
    val echoDelay: Float = 0f,
    val echoFeedback: Float = 0f,
)

@Immutable
data class MeshSeqInstrumentRecipe(
    val waveform: MeshSeqWaveform = MeshSeqWaveform.Sawtooth,
    val extraOscillators: List<MeshSeqExtraOscillator> = emptyList(),
    val envelope: MeshSeqRecipeEnvelope = MeshSeqRecipeEnvelope(),
    val filter: MeshSeqRecipeFilter = MeshSeqRecipeFilter(),
    val pitchMod: MeshSeqRecipePitchMod = MeshSeqRecipePitchMod(),
    val noise: MeshSeqRecipeNoise = MeshSeqRecipeNoise(),
    val effects: MeshSeqRecipeEffects = MeshSeqRecipeEffects(),
) {
    val attack: Float get() = envelope.attack
    val decay: Float get() = envelope.decay
    val sustain: Float get() = envelope.sustain
    val release: Float get() = envelope.release
    val isReverse: Boolean get() = envelope.isReverse

    val lowpassMultiplier: Float get() = filter.lowpassMultiplier
    val isBandpass: Boolean get() = filter.isBandpass
    val resonance: Float? get() = filter.resonance
    val filterEnvAmount: Float get() = filter.envAmount
    val filterEnvTime: Float get() = filter.envTime

    val vibratoRateHz: Float get() = pitchMod.vibratoRateHz
    val vibratoDepthCents: Float get() = pitchMod.vibratoDepthCents
    val vibratoDelay: Float get() = pitchMod.vibratoDelay
    val bendSemitones: Float get() = pitchMod.bendSemitones
    val bendTime: Float get() = pitchMod.bendTime

    val noiseLevel: Float get() = noise.level
    val noiseDecay: Float get() = noise.decay
    val noiseFilterMultiplier: Float get() = noise.filterMultiplier
    val isPitchedNoise: Boolean get() = noise.isPitchedNoise

    val tremoloRateHz: Float get() = effects.tremoloRateHz
    val tremoloDepth: Float get() = effects.tremoloDepth
    val fmRatio: Float get() = effects.fmRatio
    val fmIndex: Float get() = effects.fmIndex
    val fmDecay: Float get() = effects.fmDecay
    val partialRatio: Float get() = effects.partialRatio
    val partialLevel: Float get() = effects.partialLevel
    val partialDecay: Float get() = effects.partialDecay
    val drive: Float get() = effects.drive
    val echoDelay: Float get() = effects.echoDelay
    val echoFeedback: Float get() = effects.echoFeedback

    val usesFadeSweep: Boolean
        get() {
            val effectiveQ = resonance ?: if (isBandpass) 1.0f else DEFAULT_LOWPASS_Q
            return filterEnvTime < FADE_SWEEP_MAX_TIME && effectiveQ <= 1.0f && filterEnvAmount > 0f
        }

    val hasVibrato: Boolean get() = vibratoRateHz > 0f && vibratoDepthCents != 0f
    val hasTremolo: Boolean get() = tremoloRateHz > 0f && tremoloDepth > 0f
    val hasBend: Boolean get() = bendSemitones != 0f && bendTime > 0f
    val hasNoiseBurst: Boolean get() = noiseLevel > 0f
    val hasFM: Boolean get() = fmRatio > 0f && fmIndex > 0f
    val hasPercussivePartial: Boolean get() = partialRatio > 0f && partialLevel > 0f
    val hasEcho: Boolean get() = echoDelay > 0f && echoFeedback > 0f

    private companion object {
        const val DEFAULT_LOWPASS_Q = 0.7f
        const val FADE_SWEEP_MAX_TIME = 0.4f
    }
}
