package one.meshcore.meshseq.synth

import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.meshseq.MeshSeqCodecException
import one.meshcore.meshseq.MeshSeqSong
import one.meshcore.meshseq.MeshSeqVoice
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

data class MeshSeqPreparedRenderPlan(val plan: MeshSeqRenderPlan, val trimGain: Float)

class MeshSeqRenderPlan(val song: MeshSeqSong) {
    data class FastArp(val stepSeconds: Double, val semitoneOffsets: List<Int>)

    data class PlannedNote(
        val startSeconds: Double,
        val durationSeconds: Double,
        val pitch: Int,
        val fromPitch: Int?,
        val instrument: Int,
        val phaseOffset: Double,
        val mixGain: Float,
        val fastArp: FastArp?,
    )

    val notes: List<PlannedNote>
    val swungOriginSteps: Double
    val passDurationSeconds: Double
    val stepDurationSeconds: Double
    val drumBusGain: Float

    val isPlayable: Boolean
        get() = passDurationSeconds > 0.0

    init {
        val stepSec = song.stepDurationSeconds
        this.stepDurationSeconds = stepSec
        val origin = song.swungStep(0)
        this.swungOriginSteps = origin
        this.passDurationSeconds = if (song.totalSteps > 0) {
            (song.swungStep(song.totalSteps) - origin) * stepSec
        } else {
            0.0
        }
        this.drumBusGain = MeshSeqSynthConstants.DRUM_LEVEL * MeshSeqSong.levelGain(song.drums.level).toFloat()

        val (busGain, voiceShares) = song.mixFactors()
        val fastArps = song.fastArpGroupMap()
        val hasSwing = song.swingUnit > 0
        val phaseOffsets = MeshSeqInstrumentTables.voicePhaseOffsets

        val planned = ArrayList<PlannedNote>()
        for ((voiceIndex, voice) in song.voices.withIndex()) {
            if (voiceIndex in fastArps.suppressedMembers) continue
            val voiceGain = (busGain * MeshSeqSong.levelGain(voice.level) * voiceShares[voiceIndex]).toFloat()
            val phaseOffset = if (voiceIndex < phaseOffsets.size) phaseOffsets[voiceIndex] else 0.0

            val fastGroup = fastArps.leaders[voiceIndex]
            if (fastGroup != null) {
                appendFastArpNotes(
                    fastGroup = fastGroup,
                    voice = voice,
                    origin = origin,
                    stepSec = stepSec,
                    hasSwing = hasSwing,
                    phaseOffset = phaseOffset,
                    voiceGain = voiceGain,
                    planned = planned,
                )
            } else if (voice.notes.isNotEmpty()) {
                appendVoiceNotes(
                    voiceIndex = voiceIndex,
                    voice = voice,
                    origin = origin,
                    stepSec = stepSec,
                    hasSwing = hasSwing,
                    phaseOffset = phaseOffset,
                    voiceGain = voiceGain,
                    planned = planned,
                )
            }
        }

        planned.sortWith(compareBy<PlannedNote> { it.startSeconds }.thenBy { it.pitch })
        this.notes = planned
    }

    private fun appendFastArpNotes(
        fastGroup: one.meshcore.meshseq.MeshSeqFastArpGroup,
        voice: MeshSeqVoice,
        origin: Double,
        stepSec: Double,
        hasSwing: Boolean,
        phaseOffset: Double,
        voiceGain: Float,
        planned: MutableList<PlannedNote>,
    ) {
        val groupNotes = fastGroup.members.flatMap { memberIndex ->
            if (memberIndex in song.voices.indices) song.voices[memberIndex].notes else emptyList()
        }
        val segments = MeshSeqSong.heldSegments(groupNotes)
        val stepSeconds = maxOf(
            MeshSeqSynthConstants.MINIMUM_FAST_ARP_STEP_SECONDS,
            fastGroup.stepMs.toDouble() / MeshSeqSynthConstants.MILLISECONDS_PER_SECOND,
        )
        for (segment in segments) {
            val basePitch = segment.pitches.firstOrNull() ?: continue
            val startSec = (song.swungStep(segment.startStep) - origin) * stepSec
            val durSec = if (hasSwing) {
                (song.swungStep(segment.startStep + segment.lengthSteps) - song.swungStep(segment.startStep)) * stepSec
            } else {
                segment.lengthSteps.toDouble() * stepSec
            }
            planned.add(
                PlannedNote(
                    startSeconds = startSec,
                    durationSeconds = maxOf(MeshSeqSynthConstants.MINIMUM_FAST_ARP_STEP_SECONDS, durSec),
                    pitch = basePitch,
                    fromPitch = null,
                    instrument = voice.instrument,
                    phaseOffset = phaseOffset,
                    mixGain = voiceGain,
                    fastArp = FastArp(
                        stepSeconds = stepSeconds,
                        semitoneOffsets = segment.pitches.map { it - basePitch },
                    ),
                ),
            )
        }
    }

    private fun appendVoiceNotes(
        voiceIndex: Int,
        voice: MeshSeqVoice,
        origin: Double,
        stepSec: Double,
        hasSwing: Boolean,
        phaseOffset: Double,
        voiceGain: Float,
        planned: MutableList<PlannedNote>,
    ) {
        val glides = song.glideFromPitches(voiceIndex)
        for ((noteIndex, note) in voice.notes.withIndex()) {
            val startSec = (song.swungStep(note.startStep) - origin) * stepSec
            val durSec = if (hasSwing) {
                (song.swungStep(note.startStep + note.lengthSteps) - song.swungStep(note.startStep)) * stepSec
            } else {
                note.lengthSteps.toDouble() * stepSec
            }
            val fromPitch = if (noteIndex < glides.size) glides[noteIndex] else null
            planned.add(
                PlannedNote(
                    startSeconds = startSec,
                    durationSeconds = maxOf(MeshSeqSynthConstants.MINIMUM_FAST_ARP_STEP_SECONDS, durSec),
                    pitch = note.pitch,
                    fromPitch = fromPitch,
                    instrument = voice.instrument,
                    phaseOffset = phaseOffset,
                    mixGain = voiceGain,
                    fastArp = null,
                ),
            )
        }
    }

    internal fun drumStepRange(localStartSeconds: Double, localEndSeconds: Double): IntRange {
        if (song.totalSteps <= 0 || stepDurationSeconds <= 0.0) return IntRange.EMPTY
        val swungStart = localStartSeconds / stepDurationSeconds + swungOriginSteps
        val swungEnd = localEndSeconds / stepDurationSeconds + swungOriginSteps
        val lower = maxOf(0, floor(swungStart - song.swingOffsetSteps).toInt() - DRUM_WINDOW_ROUNDING_SLACK_STEPS)
        val upper = minOf(song.totalSteps, ceil(swungEnd).toInt() + DRUM_WINDOW_ROUNDING_SLACK_STEPS)
        return if (lower < upper) lower until upper else IntRange.EMPTY
    }

    internal fun drumHitLocalSeconds(step: Int): Double =
        (song.swungStep(step) - swungOriginSteps) * stepDurationSeconds

    fun estimateHeadroomGain(
        sampleRate: Double = MeshSeqSynthConstants.HEADROOM_SAMPLE_RATE,
        maxScanSeconds: Double = MeshSeqSynthConstants.MAX_HEADROOM_SCAN_SECONDS,
        isCancelled: () -> Boolean = { false },
    ): Float {
        if (!isPlayable || sampleRate <= 0.0) return 1.0f
        val scanSeconds = minOf(passDurationSeconds + MeshSeqSynthConstants.MAX_TAIL_EXTENSION_SECONDS, maxScanSeconds)
        val stream = MeshSeqSynthStream(
            plan = this,
            sampleRate = sampleRate,
            loop = false,
            trimGain = 1.0f,
            applySoftClip = false,
            maxOutputSeconds = scanSeconds,
        )

        val sliceFrames = maxOf(1, sampleRate.roundToInt())
        val buffer = FloatArray(sliceFrames)
        var peak = 0f

        while (!stream.isFinished) {
            if (isCancelled()) return 1.0f
            val written = stream.renderChunk(buffer)
            if (written == 0) break
            for (i in 0 until written) {
                val magnitude = abs(buffer[i])
                if (magnitude > peak) {
                    peak = magnitude
                }
            }
        }

        val adjusted = peak * MeshSeqSynthConstants.HEADROOM_MARGIN
        if (adjusted > MeshSeqSynthConstants.HEADROOM_CEILING && adjusted > 0f) {
            return MeshSeqSynthConstants.HEADROOM_CEILING / adjusted
        }
        return 1.0f
    }

    companion object {
        private const val DRUM_WINDOW_ROUNDING_SLACK_STEPS = 1

        fun prepare(canonicalText: String, isCancelled: () -> Boolean = { false }): MeshSeqPreparedRenderPlan? {
            if (isCancelled()) return null
            val song = try {
                MeshSeqCodec.decodeSong(fromText = canonicalText)
            } catch (_: MeshSeqCodecException) {
                return null
            }
            if (isCancelled()) return null
            val plan = MeshSeqRenderPlan(song)
            if (!plan.isPlayable) return MeshSeqPreparedRenderPlan(plan = plan, trimGain = 1.0f)
            val trimGain = plan.estimateHeadroomGain(isCancelled = isCancelled)
            if (isCancelled()) return null
            return MeshSeqPreparedRenderPlan(plan = plan, trimGain = trimGain)
        }
    }
}
