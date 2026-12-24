package one.meshcore.meshseq.synth

import one.meshcore.meshseq.MeshSeqDrumHit
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class MeshSeqSynthStream(
    val plan: MeshSeqRenderPlan,
    sampleRate: Double = MeshSeqSynthConstants.DEFAULT_SAMPLE_RATE,
    loop: Boolean = false,
    val trimGain: Float = 1.0f,
    val applySoftClip: Boolean = true,
    startTimeSeconds: Double = 0.0,
    maxOutputSeconds: Double? = null,
) {
    private data class ScheduledVoice(val sampleIndex: Long, val note: MeshSeqRenderPlan.PlannedNote)

    private data class ScheduledDrum(val sampleIndex: Long, val hit: MeshSeqDrumHit)

    val sampleRate: Double = maxOf(MIN_SAMPLE_RATE, sampleRate)
    var isLooping: Boolean = loop

    var isFinished: Boolean = false
        private set
    var renderedFrames: Long = 0L
        private set
    val activeVoiceCount: Int
        get() = activeVoices.size
    val activeDrumCount: Int
        get() = activeDrums.size

    private val noiseTable = MeshSeqNoiseTable(sampleRate = this.sampleRate, deterministic = true)
    private val maxOutputFrames: Long? = maxOutputSeconds?.let { maxOf(0L, (it * this.sampleRate).roundToLong()) }
    private val tailFadeFrames: Int = maxOf(
        1,
        (MeshSeqSynthConstants.TAIL_FADE_SECONDS * this.sampleRate).roundToInt(),
    )
    private var timelineSample: Long
    private val activeVoices = ArrayList<MeshSeqActiveVoice>()
    private val activeDrums = ArrayList<MeshSeqActiveDrum>()
    private var noiseSeedCounter: Int = 0

    init {
        if (!plan.isPlayable || maxOutputFrames == 0L) {
            timelineSample = 0L
            isFinished = true
        } else {
            val clampedStart = startTimeSeconds.coerceIn(0.0, plan.passDurationSeconds)
            timelineSample = (clampedStart * this.sampleRate).roundToLong()
        }
    }

    fun seek(timeSeconds: Double) {
        activeVoices.clear()
        activeDrums.clear()
        renderedFrames = 0L
        if (!plan.isPlayable || maxOutputFrames == 0L) {
            timelineSample = 0L
            isFinished = true
            return
        }
        val clamped = timeSeconds.coerceIn(0.0, plan.passDurationSeconds)
        timelineSample = (clamped * sampleRate).roundToLong()
        isFinished = false
    }

    fun renderNextChunk(frameCount: Int): FloatArray? {
        if (isFinished || frameCount <= 0) return null
        val buffer = FloatArray(frameCount)
        val written = renderChunk(buffer)
        if (written <= 0) return null
        return if (written < frameCount) buffer.copyOf(written) else buffer
    }

    fun renderChunk(buffer: FloatArray): Int {
        if (isFinished || buffer.isEmpty()) return 0

        val passSamples = maxOf(1L, (plan.passDurationSeconds * sampleRate).roundToLong())
        val hardEndSample = computeHardStopSample(passSamples)
        var framesToRender = buffer.size

        if (hardEndSample != null) {
            val remainingTimeline = maxOf(0L, hardEndSample - timelineSample)
            framesToRender = minOf(framesToRender, minOf(remainingTimeline, Int.MAX_VALUE.toLong()).toInt())
        }
        if (maxOutputFrames != null) {
            val remainingCap = maxOf(0L, maxOutputFrames - renderedFrames)
            framesToRender = minOf(framesToRender, minOf(remainingCap, Int.MAX_VALUE.toLong()).toInt())
        }

        if (framesToRender <= 0) {
            isFinished = true
            return 0
        }

        val windowStart = timelineSample
        val windowEnd = timelineSample + framesToRender.toLong()
        val (scheduledVoices, scheduledDrums) = collectTriggers(windowStart = windowStart, windowEnd = windowEnd)

        renderFrames(
            buffer = buffer,
            framesToRender = framesToRender,
            windowStart = windowStart,
            hardEndSample = hardEndSample,
            scheduledVoices = scheduledVoices,
            scheduledDrums = scheduledDrums,
        )

        timelineSample = windowEnd
        renderedFrames += framesToRender.toLong()

        val hitCap = maxOutputFrames?.let { renderedFrames >= it } ?: false
        val hitHardEnd = hardEndSample?.let { timelineSample >= it } ?: false
        val naturalIdleEnd = !isLooping &&
            timelineSample >= passSamples &&
            activeVoices.isEmpty() &&
            activeDrums.isEmpty()
        if (hitCap || hitHardEnd || naturalIdleEnd) {
            isFinished = true
        }

        return framesToRender
    }

    private fun renderFrames(
        buffer: FloatArray,
        framesToRender: Int,
        windowStart: Long,
        hardEndSample: Long?,
        scheduledVoices: List<ScheduledVoice>,
        scheduledDrums: List<ScheduledDrum>,
    ) {
        var voiceCursor = 0
        var drumCursor = 0
        val noise = noiseTable.samples

        for (i in 0 until framesToRender) {
            val currentSample = windowStart + i.toLong()

            while (voiceCursor < scheduledVoices.size && scheduledVoices[voiceCursor].sampleIndex <= currentSample) {
                spawnVoice(scheduledVoices[voiceCursor].note)
                voiceCursor += 1
            }

            while (drumCursor < scheduledDrums.size && scheduledDrums[drumCursor].sampleIndex <= currentSample) {
                spawnDrum(scheduledDrums[drumCursor].hit)
                drumCursor += 1
            }

            var voiceSum = 0f
            var voiceIdx = activeVoices.size - 1
            while (voiceIdx >= 0) {
                voiceSum += activeVoices[voiceIdx].nextSample(noise)
                if (activeVoices[voiceIdx].isFinished) {
                    activeVoices.removeAt(voiceIdx)
                }
                voiceIdx -= 1
            }

            var drumSum = 0f
            var drumIdx = activeDrums.size - 1
            while (drumIdx >= 0) {
                drumSum += activeDrums[drumIdx].nextSample(noise)
                if (activeDrums[drumIdx].isFinished) {
                    activeDrums.removeAt(drumIdx)
                }
                drumIdx -= 1
            }

            var mixed = (voiceSum + drumSum * plan.drumBusGain) * MeshSeqSynthConstants.OUTPUT_GAIN * trimGain
            if (applySoftClip) {
                mixed = MeshSeqAudioCurves.softClip(mixed)
            }
            if (!mixed.isFinite()) {
                mixed = 0f
            }

            val fadeFactor = stopFadeFactor(
                currentSample = currentSample,
                renderedIndex = i,
                hardEndSample = hardEndSample,
            )
            if (fadeFactor != null) {
                mixed *= fadeFactor
            }
            buffer[i] = mixed
        }
    }

    private fun computeHardStopSample(passSamples: Long): Long? {
        if (isLooping) return null
        val tailExtension = (MeshSeqSynthConstants.MAX_TAIL_EXTENSION_SECONDS * sampleRate).roundToLong()
        return passSamples + tailExtension
    }

    private fun stopFadeFactor(currentSample: Long, renderedIndex: Int, hardEndSample: Long?): Float? {
        var factor: Float? = null
        if (hardEndSample != null) {
            val dist = hardEndSample - currentSample
            if (dist <= tailFadeFrames.toLong()) {
                factor = maxOf(0L, dist - 1L).toFloat() / tailFadeFrames.toFloat()
            }
        }
        if (maxOutputFrames != null) {
            val dist = maxOutputFrames - (renderedFrames + renderedIndex.toLong())
            if (dist <= tailFadeFrames.toLong()) {
                val capFactor = maxOf(0L, dist - 1L).toFloat() / tailFadeFrames.toFloat()
                factor = factor?.let { minOf(it, capFactor) } ?: capFactor
            }
        }
        return factor
    }

    private fun collectTriggers(windowStart: Long, windowEnd: Long): Pair<List<ScheduledVoice>, List<ScheduledDrum>> {
        if (!plan.isPlayable) return emptyList<ScheduledVoice>() to emptyList()
        val passDuration = plan.passDurationSeconds
        val chunkStartSec = windowStart.toDouble() / sampleRate
        val chunkEndSec = windowEnd.toDouble() / sampleRate
        val firstPass = maxOf(0, floor(chunkStartSec / passDuration).toInt())
        val maxPass = if (isLooping) {
            maxOf(firstPass, floor(maxOf(0.0, chunkEndSec - PASS_END_EPSILON) / passDuration).toInt())
        } else {
            0
        }

        if (firstPass > maxPass) return emptyList<ScheduledVoice>() to emptyList()

        val voices = ArrayList<ScheduledVoice>()
        val drums = ArrayList<ScheduledDrum>()

        for (passIndex in firstPass..maxPass) {
            val passStartSec = passIndex.toDouble() * passDuration
            val localStartSec = chunkStartSec - passStartSec
            val localEndSec = chunkEndSec - passStartSec

            val startNoteIdx = lowerBoundNoteIndex(maxOf(0.0, localStartSec - NOTE_WINDOW_EPSILON))
            for (noteIdx in startNoteIdx until plan.notes.size) {
                val note = plan.notes[noteIdx]
                if (note.startSeconds >= localEndSec + NOTE_WINDOW_EPSILON) break
                val eventSample = ((passStartSec + note.startSeconds) * sampleRate).roundToLong()
                if (eventSample in windowStart until windowEnd) {
                    voices.add(ScheduledVoice(sampleIndex = eventSample, note = note))
                }
            }

            val drumStepRange = plan.drumStepRange(localStartSeconds = localStartSec, localEndSeconds = localEndSec)
            if (!drumStepRange.isEmpty()) {
                plan.song.forEachDrumHit(drumStepRange.first, drumStepRange.last + 1) { hit ->
                    val hitSec = passStartSec + plan.drumHitLocalSeconds(hit.step)
                    val eventSample = (hitSec * sampleRate).roundToLong()
                    if (eventSample in windowStart until windowEnd) {
                        drums.add(ScheduledDrum(sampleIndex = eventSample, hit = hit))
                    }
                }
            }
        }

        voices.sortBy { it.sampleIndex }
        drums.sortWith(compareBy<ScheduledDrum> { it.sampleIndex }.thenBy { it.hit.sound })
        return voices to drums
    }

    private fun lowerBoundNoteIndex(target: Double): Int {
        var low = 0
        var high = plan.notes.size
        while (low < high) {
            val mid = (low + high) / 2
            if (plan.notes[mid].startSeconds < target) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return low
    }

    private fun spawnVoice(note: MeshSeqRenderPlan.PlannedNote) {
        if (activeVoices.size >= MeshSeqSynthConstants.MAX_ACTIVE_VOICES) {
            var weakestIdx = 0
            var weakestAmp = activeVoices[0].currentActivityEstimate
            for (idx in 1 until activeVoices.size) {
                val amp = activeVoices[idx].currentActivityEstimate
                if (amp < weakestAmp) {
                    weakestAmp = amp
                    weakestIdx = idx
                }
            }
            activeVoices.removeAt(weakestIdx)
        }

        noiseSeedCounter = (noiseSeedCounter + VOICE_NOISE_STEP) and NOISE_SEED_MASK
        activeVoices.add(
            MeshSeqActiveVoice(
                instrument = note.instrument,
                pitch = note.pitch,
                fromPitch = note.fromPitch,
                fastArp = note.fastArp,
                durationSeconds = note.durationSeconds,
                mixGain = note.mixGain,
                phaseOffset = note.phaseOffset,
                sampleRate = sampleRate,
                noiseOffset = noiseSeedCounter,
            ),
        )
    }

    private fun spawnDrum(hit: MeshSeqDrumHit) {
        if (activeDrums.size >= MeshSeqSynthConstants.MAX_ACTIVE_DRUMS) {
            var weakestIdx = 0
            var weakestAmp = activeDrums[0].currentActivityEstimate
            for (idx in 1 until activeDrums.size) {
                val amp = activeDrums[idx].currentActivityEstimate
                if (amp < weakestAmp) {
                    weakestAmp = amp
                    weakestIdx = idx
                }
            }
            activeDrums.removeAt(weakestIdx)
        }

        noiseSeedCounter = (noiseSeedCounter + DRUM_NOISE_STEP) and NOISE_SEED_MASK
        val gain = if (hit.isSoft) MeshSeqSynthConstants.softHitGain else 1.0f
        activeDrums.add(
            MeshSeqActiveDrum(
                sound = hit.sound,
                gain = gain,
                sampleRate = sampleRate,
                noiseOffset = noiseSeedCounter,
            ),
        )
    }

    private companion object {
        const val MIN_SAMPLE_RATE = 8000.0
        const val PASS_END_EPSILON = 1e-9
        const val NOTE_WINDOW_EPSILON = 1e-6
        const val VOICE_NOISE_STEP = 997
        const val DRUM_NOISE_STEP = 613
        const val NOISE_SEED_MASK = 0xFFFF
    }
}
