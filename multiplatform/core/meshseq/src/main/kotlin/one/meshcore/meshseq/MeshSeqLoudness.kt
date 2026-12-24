package one.meshcore.meshseq

import one.meshcore.meshseq.synth.MeshSeqActiveDrum
import one.meshcore.meshseq.synth.MeshSeqInstrumentRecipe
import one.meshcore.meshseq.synth.MeshSeqInstrumentTables
import one.meshcore.meshseq.synth.MeshSeqNoiseTable
import one.meshcore.meshseq.synth.MeshSeqSynthConstants
import one.meshcore.meshseq.synth.MeshSeqWaveform
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal class MeshSeqAWeightFilter private constructor(private val sampleRate: Double, private val gain: Double) {
    private class Section(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double,
    ) {
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        fun process(sample: Double): Double {
            val output = b0 * sample + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = sample
            y2 = y1
            y1 = output
            return output
        }
    }

    private val stageA: Section
    private val stageB: Section
    private val stageC: Section

    init {
        val bilinearK = 2.0 * sampleRate
        val twoPi = 2.0 * PI
        val poleLow = twoPi * POLE_LOW_HZ
        val poleMidLow = twoPi * POLE_MID_LOW_HZ
        val poleMidHigh = twoPi * POLE_MID_HIGH_HZ
        val poleHigh = twoPi * POLE_HIGH_HZ
        stageA = section(
            n2 = 1.0,
            n1 = 0.0,
            n0 = 0.0,
            d2 = 1.0,
            d1 = 2.0 * poleLow,
            d0 = poleLow * poleLow,
            bilinearK = bilinearK,
        )
        stageB = section(
            n2 = 1.0,
            n1 = 0.0,
            n0 = 0.0,
            d2 = 1.0,
            d1 = poleMidLow + poleHigh,
            d0 = poleMidLow * poleHigh,
            bilinearK = bilinearK,
        )
        stageC = section(
            n2 = 0.0,
            n1 = 0.0,
            n0 = 1.0,
            d2 = 1.0,
            d1 = poleMidHigh + poleHigh,
            d0 = poleMidHigh * poleHigh,
            bilinearK = bilinearK,
        )
    }

    fun freshCopy(): MeshSeqAWeightFilter = MeshSeqAWeightFilter(sampleRate = sampleRate, gain = gain)

    fun process(sample: Double): Double {
        val first = stageA.process(sample)
        val second = stageB.process(first)
        return gain * stageC.process(second)
    }

    companion object {
        private const val POLE_LOW_HZ = 20.598997
        private const val POLE_MID_LOW_HZ = 107.65265
        private const val POLE_MID_HIGH_HZ = 737.86223
        private const val POLE_HIGH_HZ = 12194.217
        private const val POLE_OFFSET_DB = 2.0
        private const val DECIBEL_SCALE = 20.0
        private const val DECIBEL_BASE = 10.0

        private const val CALIBRATION_FREQUENCY_HZ = 1000.0
        private const val CALIBRATION_DURATION_SECONDS = 0.1

        fun amplitudeGain(frequencyHz: Double): Double {
            if (frequencyHz <= 0.0 || !frequencyHz.isFinite()) return 0.0
            val frequencySquared = frequencyHz * frequencyHz
            val highSquared = POLE_HIGH_HZ * POLE_HIGH_HZ
            val numerator = highSquared * frequencySquared * frequencySquared
            val denominator = (frequencySquared + POLE_LOW_HZ * POLE_LOW_HZ) *
                sqrt(
                    (frequencySquared + POLE_MID_LOW_HZ * POLE_MID_LOW_HZ) *
                        (frequencySquared + POLE_MID_HIGH_HZ * POLE_MID_HIGH_HZ),
                ) *
                (frequencySquared + highSquared)
            if (denominator <= 0.0 || numerator <= 0.0) return 0.0
            val decibels = DECIBEL_SCALE * log10(numerator / denominator) + POLE_OFFSET_DB
            return DECIBEL_BASE.pow(decibels / DECIBEL_SCALE)
        }

        fun calibrated(sampleRate: Double): MeshSeqAWeightFilter {
            val probe = MeshSeqAWeightFilter(sampleRate = sampleRate, gain = 1.0)
            val count = maxOf(2, (CALIBRATION_DURATION_SECONDS * sampleRate).roundToInt())
            val angularStep = 2.0 * PI * CALIBRATION_FREQUENCY_HZ / sampleRate
            var sumSquares = 0.0
            val measureStart = count / 2
            for (index in 0 until count) {
                val output = probe.process(sin(angularStep * index.toDouble()))
                if (index >= measureStart) {
                    sumSquares += output * output
                }
            }
            val measuredCount = count - measureStart
            val measuredRMS = if (measuredCount > 0) sqrt(sumSquares / measuredCount.toDouble()) else 0.0
            val targetRMS = amplitudeGain(CALIBRATION_FREQUENCY_HZ) / sqrt(2.0)
            val gain = if (measuredRMS > 0.0) targetRMS / measuredRMS else 0.0
            return MeshSeqAWeightFilter(sampleRate = sampleRate, gain = gain)
        }

        private fun section(
            n2: Double,
            n1: Double,
            n0: Double,
            d2: Double,
            d1: Double,
            d0: Double,
            bilinearK: Double,
        ): Section {
            val kSquared = bilinearK * bilinearK
            val numerator0 = n2 * kSquared + n1 * bilinearK + n0
            val numerator1 = -2.0 * n2 * kSquared + 2.0 * n0
            val numerator2 = n2 * kSquared - n1 * bilinearK + n0
            val denominator0 = d2 * kSquared + d1 * bilinearK + d0
            val denominator1 = -2.0 * d2 * kSquared + 2.0 * d0
            val denominator2 = d2 * kSquared - d1 * bilinearK + d0
            val scale = if (denominator0 == 0.0) 0.0 else 1.0 / denominator0
            return Section(
                b0 = numerator0 * scale,
                b1 = numerator1 * scale,
                b2 = numerator2 * scale,
                a1 = denominator1 * scale,
                a2 = denominator2 * scale,
            )
        }
    }
}

internal object MeshSeqWaveformLoudness {
    private const val CONCERT_A_HZ = 440.0
    private const val MIDI_A4 = 69
    private const val SEMITONES_PER_OCTAVE = 12.0
    private const val MINIMUM_REFERENCE_WEIGHT = 0.000001
    private const val NYQUIST_FRACTION = 0.45
    private const val MAXIMUM_HARMONIC = 8192
    private const val DRUM_MEASURE_WINDOW_SECONDS = 0.05

    private class PowerAccumulator(var weighted: Double = 0.0, var unweighted: Double = 0.0)

    private val referenceWeights: DoubleArray by lazy {
        DoubleArray(MeshSeqInstrumentTables.INSTRUMENT_COUNT) { index ->
            spectralRatio(
                recipe = MeshSeqInstrumentTables.recipe(index),
                pitch = MIDI_A4,
                attack = false,
            )
        }
    }

    private val measuredAmplitudes: DoubleArray by lazy { measureDrumAmplitudes() }

    fun amplitudeWeight(instrument: Int, pitch: Int, attack: Boolean): Double {
        val index = if (instrument in 0 until MeshSeqInstrumentTables.INSTRUMENT_COUNT) {
            instrument
        } else {
            MeshSeqInstrumentTables.DEFAULT_VOICE_INDEX
        }
        val raw = spectralRatio(recipe = MeshSeqInstrumentTables.recipe(index), pitch = pitch, attack = attack)
        val reference = referenceWeights[index]
        return if (reference > MINIMUM_REFERENCE_WEIGHT) raw / reference else raw
    }

    fun drumAmplitude(sound: Int): Double = if (sound in measuredAmplitudes.indices) {
        measuredAmplitudes[sound]
    } else {
        measuredAmplitudes[measuredAmplitudes.lastIndex]
    }

    private fun spectralRatio(recipe: MeshSeqInstrumentRecipe, pitch: Int, attack: Boolean): Double {
        val fundamentalHz = CONCERT_A_HZ * 2.0.pow((pitch - MIDI_A4).toDouble() / SEMITONES_PER_OCTAVE)
        if (fundamentalHz <= 0.0 || !fundamentalHz.isFinite()) return 0.0
        if (recipe.isPitchedNoise) {
            return pitchedNoiseAmplitude(fundamentalHz = fundamentalHz, recipe = recipe, attack = attack)
        }

        val cutoff = cutoffHz(fundamentalHz = fundamentalHz, recipe = recipe, attack = attack)
        val totalLevel = 1.0 + recipe.extraOscillators.sumOf { it.level.toDouble() }
        if (totalLevel <= 0.0) return 0.0

        val acc = PowerAccumulator()
        addWaveform(
            waveform = recipe.waveform,
            fundamentalHz = fundamentalHz,
            level = 1.0 / totalLevel,
            cutoffHz = cutoff,
            bandpass = recipe.isBandpass,
            acc = acc,
        )
        for (extra in recipe.extraOscillators) {
            if (extra.level <= 0f) continue
            addWaveform(
                waveform = recipe.waveform,
                fundamentalHz = fundamentalHz * extra.ratio.toDouble(),
                level = extra.level.toDouble() / totalLevel,
                cutoffHz = cutoff,
                bandpass = recipe.isBandpass,
                acc = acc,
            )
        }
        if (acc.unweighted <= 0.0) return 0.0
        return sqrt(acc.weighted / acc.unweighted)
    }

    private fun pitchedNoiseAmplitude(
        fundamentalHz: Double,
        recipe: MeshSeqInstrumentRecipe,
        attack: Boolean,
    ): Double {
        val centerHz = cutoffHz(fundamentalHz = fundamentalHz, recipe = recipe, attack = attack) ?: fundamentalHz
        return MeshSeqAWeightFilter.amplitudeGain(centerHz)
    }

    private fun cutoffHz(fundamentalHz: Double, recipe: MeshSeqInstrumentRecipe, attack: Boolean): Double? {
        if (recipe.lowpassMultiplier <= 0f) return null
        val offset = if (recipe.isBandpass) 0.0 else MeshSeqSynthConstants.LOWPASS_OFFSET_HZ
        val cut = minOf(
            MeshSeqSynthConstants.LOWPASS_CEILING_HZ,
            fundamentalHz * recipe.lowpassMultiplier.toDouble() + offset,
        )
        if (!attack || recipe.filterEnvAmount == 0f) return cut
        val opened = cut * (1.0 + recipe.filterEnvAmount.toDouble())
        return minOf(
            MeshSeqSynthConstants.OPENED_LOWPASS_CEILING_HZ,
            maxOf(MeshSeqSynthConstants.MINIMUM_CUTOFF_HZ, opened),
        )
    }

    private fun addWaveform(
        waveform: MeshSeqWaveform,
        fundamentalHz: Double,
        level: Double,
        cutoffHz: Double?,
        bandpass: Boolean,
        acc: PowerAccumulator,
    ) {
        if (level <= 0.0 || fundamentalHz <= 0.0 || !fundamentalHz.isFinite()) return
        val nyquistHz = MeshSeqSynthConstants.DEFAULT_SAMPLE_RATE * NYQUIST_FRACTION
        when (waveform) {
            is MeshSeqWaveform.Sine -> addPartial(
                frequencyHz = fundamentalHz,
                amplitude = level,
                cutoffHz = cutoffHz,
                bandpass = bandpass,
                nyquistHz = nyquistHz,
                acc = acc,
            )
            is MeshSeqWaveform.Sawtooth -> addHarmonicSeries(
                fundamentalHz = fundamentalHz,
                level = level,
                oddOnly = false,
                inverseSquare = false,
                cutoffHz = cutoffHz,
                bandpass = bandpass,
                nyquistHz = nyquistHz,
                acc = acc,
            )
            is MeshSeqWaveform.Square -> addHarmonicSeries(
                fundamentalHz = fundamentalHz,
                level = level,
                oddOnly = true,
                inverseSquare = false,
                cutoffHz = cutoffHz,
                bandpass = bandpass,
                nyquistHz = nyquistHz,
                acc = acc,
            )
            is MeshSeqWaveform.Triangle -> addHarmonicSeries(
                fundamentalHz = fundamentalHz,
                level = level,
                oddOnly = true,
                inverseSquare = true,
                cutoffHz = cutoffHz,
                bandpass = bandpass,
                nyquistHz = nyquistHz,
                acc = acc,
            )
            is MeshSeqWaveform.Harmonics -> {
                val limit = minOf(waveform.amplitudes.size, MAXIMUM_HARMONIC)
                for (offset in 0 until limit) {
                    val amplitude = waveform.amplitudes[offset]
                    if (amplitude > 0f) {
                        addPartial(
                            frequencyHz = fundamentalHz * (offset + 1).toDouble(),
                            amplitude = level * amplitude.toDouble(),
                            cutoffHz = cutoffHz,
                            bandpass = bandpass,
                            nyquistHz = nyquistHz,
                            acc = acc,
                        )
                    }
                }
            }
        }
    }

    private fun addHarmonicSeries(
        fundamentalHz: Double,
        level: Double,
        oddOnly: Boolean,
        inverseSquare: Boolean,
        cutoffHz: Double?,
        bandpass: Boolean,
        nyquistHz: Double,
        acc: PowerAccumulator,
    ) {
        val step = if (oddOnly) 2 else 1
        var harmonic = 1
        while (harmonic <= MAXIMUM_HARMONIC) {
            val frequencyHz = fundamentalHz * harmonic.toDouble()
            if (frequencyHz >= nyquistHz) break
            val harmonicScale = if (inverseSquare) {
                (harmonic * harmonic).toDouble()
            } else {
                harmonic.toDouble()
            }
            addPartial(
                frequencyHz = frequencyHz,
                amplitude = level / harmonicScale,
                cutoffHz = cutoffHz,
                bandpass = bandpass,
                nyquistHz = nyquistHz,
                acc = acc,
            )
            harmonic += step
        }
    }

    private fun addPartial(
        frequencyHz: Double,
        amplitude: Double,
        cutoffHz: Double?,
        bandpass: Boolean,
        nyquistHz: Double,
        acc: PowerAccumulator,
    ) {
        if (amplitude <= 0.0 || frequencyHz <= 0.0 || frequencyHz >= nyquistHz) return
        val power = amplitude * amplitude
        val filter = if (cutoffHz != null) {
            filterPowerGain(frequencyHz = frequencyHz, cutoffHz = cutoffHz, bandpass = bandpass)
        } else {
            1.0
        }
        acc.unweighted += power
        acc.weighted += power * aWeightPowerGain(frequencyHz) * filter
    }

    private fun aWeightPowerGain(frequencyHz: Double): Double {
        val amplitude = MeshSeqAWeightFilter.amplitudeGain(frequencyHz)
        return amplitude * amplitude
    }

    private fun filterPowerGain(frequencyHz: Double, cutoffHz: Double, bandpass: Boolean): Double {
        if (cutoffHz <= 0.0 || frequencyHz <= 0.0) return 1.0
        val ratio = frequencyHz / cutoffHz
        if (bandpass) {
            val detune = ratio - (1.0 / ratio)
            return 1.0 / (1.0 + detune * detune)
        }
        val squared = ratio * ratio
        return 1.0 / (1.0 + squared * squared)
    }

    private fun measureDrumAmplitudes(): DoubleArray {
        val sampleRate = MeshSeqSynthConstants.DEFAULT_SAMPLE_RATE
        val prototype = MeshSeqAWeightFilter.calibrated(sampleRate)
        val noise = MeshSeqNoiseTable(sampleRate = sampleRate, deterministic = true).samples
        return DoubleArray(MeshSeqDrumPattern.SOUND_COUNT) { sound ->
            measuredDrumAmplitude(sound = sound, noise = noise, sampleRate = sampleRate, prototype = prototype)
        }
    }

    private fun measuredDrumAmplitude(
        sound: Int,
        noise: FloatArray,
        sampleRate: Double,
        prototype: MeshSeqAWeightFilter,
    ): Double {
        val drum = MeshSeqActiveDrum(sound = sound, gain = 1f, sampleRate = sampleRate, noiseOffset = 0)
        val filter = prototype.freshCopy()
        val windowCount = maxOf(1, (DRUM_MEASURE_WINDOW_SECONDS * sampleRate).roundToInt())
        val ring = DoubleArray(windowCount)
        var cursor = 0
        var filled = 0
        var sumSquares = 0.0
        var maxMeanSquare = 0.0
        while (!drum.isFinished) {
            val weighted = filter.process(drum.nextSample(noise).toDouble())
            val squared = weighted * weighted
            if (filled == windowCount) {
                sumSquares -= ring[cursor]
            } else {
                filled += 1
            }
            ring[cursor] = squared
            sumSquares += squared
            if (sumSquares < 0.0) sumSquares = 0.0
            cursor += 1
            if (cursor == windowCount) cursor = 0
            if (filled == windowCount) {
                maxMeanSquare = maxOf(maxMeanSquare, sumSquares / windowCount.toDouble())
            }
        }
        if (filled in 1 until windowCount) {
            maxMeanSquare = maxOf(maxMeanSquare, sumSquares / filled.toDouble())
        }
        return sqrt(maxMeanSquare)
    }
}
