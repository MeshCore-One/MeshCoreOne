package one.meshcore.meshseq

import androidx.compose.runtime.Immutable
import kotlin.math.pow
import kotlin.math.sqrt

@Immutable
data class MeshSeqNote(val startStep: Int, val lengthSteps: Int, val pitch: Int)

@Immutable
data class MeshSeqHeldSegment(val startStep: Int, val lengthSteps: Int, val pitches: List<Int>)

@Immutable
data class MeshSeqVoice(
    val lowestNote: Int,
    val instrument: Int,
    val notes: List<MeshSeqNote> = emptyList(),
    val endStep: Int = 0,
    val level: Int? = null,
    val glide: Boolean = false,
    val fastArpMs: Int? = null,
) {
    val totalSteps: Int
        get() {
            val lastNoteEnd = notes.maxOfOrNull { it.startStep + it.lengthSteps } ?: 0
            return maxOf(lastNoteEnd, endStep)
        }
}

@Immutable
data class MeshSeqDrumHit(val step: Int, val sound: Int, val isSoft: Boolean)

@Immutable
data class MeshSeqDrumPattern(val hitsBySound: List<List<Int>> = List(SOUND_COUNT) { emptyList() }) {
    fun hasHits(withinPatternSteps: Int): Boolean = hitsBySound.any { steps -> steps.any { it < withinPatternSteps } }

    companion object {
        const val SOUND_COUNT = 8
    }
}

@Immutable
data class MeshSeqDrums(
    val bars: Int = 2,
    val patterns: List<MeshSeqDrumPattern> = listOf(MeshSeqDrumPattern()),
    val softPatterns: List<MeshSeqDrumPattern> = listOf(MeshSeqDrumPattern()),
    val order: List<Int> = emptyList(),
    val level: Int? = null,
)

data class MeshSeqFastArpGroup(val stepMs: Int, val members: List<Int>)

data class MeshSeqFastArpMap(val leaders: Map<Int, MeshSeqFastArpGroup>, val suppressedMembers: Set<Int>)

data class MeshSeqMixFactors(val busGain: Double, val voiceShare: DoubleArray)

@Immutable
data class MeshSeqSong(
    val stepsPerQuarter: Int,
    val bpm: Int,
    val customBarSteps: Int? = null,
    val hasLoopFlag: Boolean = false,
    val pickupSteps: Int? = null,
    val swingAmount: Int = 0,
    val swingSixteenths: Boolean = false,
    val message: String? = null,
    val voices: List<MeshSeqVoice> = emptyList(),
    val voiceGroups: List<List<Int>> = emptyList(),
    val drums: MeshSeqDrums = MeshSeqDrums(),
) {
    val loopsByDefault: Boolean
        get() = hasLoopFlag && durationSeconds >= MIN_LOOP_SECONDS

    val barSteps: Int
        get() = if (customBarSteps != null && customBarSteps > 0) {
            customBarSteps
        } else {
            STANDARD_BEATS_PER_BAR * stepsPerQuarter
        }

    val patternSteps: Int
        get() = drums.bars * barSteps

    val leadSteps: Int
        get() {
            val pickup = pickupSteps ?: return 0
            return if (pickup > 0 && pickup < barSteps) barSteps - pickup else 0
        }

    val effectiveDrumOrder: List<Int>?
        get() {
            val rawOrder = drums.order.ifEmpty { listOf(0) }
            val clampedOrder = rawOrder.map { if (it in drums.patterns.indices) it else 0 }
            val hasAnyHit = clampedOrder.toSet().any { drums.patterns[it].hasHits(withinPatternSteps = patternSteps) }
            return if (hasAnyHit) clampedOrder else null
        }

    val drumTotalSteps: Int
        get() {
            val order = effectiveDrumOrder ?: return 0
            return patternSteps * order.size
        }

    val totalSteps: Int
        get() {
            val maxVoice = voices.maxOfOrNull { it.totalSteps } ?: 0
            return maxOf(drumTotalSteps, maxVoice)
        }

    val stepDurationSeconds: Double
        get() = if (bpm > 0 && stepsPerQuarter > 0) {
            SECONDS_PER_MINUTE / bpm.toDouble() / stepsPerQuarter.toDouble()
        } else {
            0.0
        }

    val durationSeconds: Double
        get() {
            val steps = totalSteps
            return if (steps > 0) steps.toDouble() * stepDurationSeconds else 0.0
        }

    val isPlayable: Boolean
        get() = totalSteps > 0 && durationSeconds > 0.0

    val meterDisplayString: String
        get() {
            val denomBase = STANDARD_BEATS_PER_BAR * stepsPerQuarter
            val steps = barSteps
            for (denominator in METER_DENOMINATORS) {
                val scaled = steps * denominator
                if (denomBase > 0 && scaled % denomBase == 0) {
                    return "${scaled / denomBase}/$denominator"
                }
            }
            return "${steps}st"
        }

    val swingUnit: Int
        get() {
            if (swingAmount <= 0 || stepsPerQuarter % TRIPLET_DIVISOR == 0) return 0
            val divisor = if (swingSixteenths) SIXTEENTH_SWING_SUBDIVISION else EIGHTH_SWING_SUBDIVISION
            if (stepsPerQuarter % divisor != 0) return 0
            val unit = stepsPerQuarter / divisor
            return if (unit >= 1) unit else 0
        }

    val swingOffsetSteps: Double
        get() {
            val unit = swingUnit
            if (unit <= 0) return 0.0
            return unit.toDouble() * minOf(swingAmount, MAX_SWING).toDouble() / SWING_DIVISOR
        }

    fun swungStep(step: Int): Double {
        val unit = swingUnit
        if (unit <= 0) return step.toDouble()
        val period = 2 * unit
        val offset = swingOffsetSteps
        val posInPeriod = (((step + leadSteps) % period) + period) % period
        val unitDouble = unit.toDouble()
        val posDouble = posInPeriod.toDouble()
        val delta = if (posInPeriod <= unit) {
            posDouble * (unitDouble + offset) / unitDouble
        } else {
            unitDouble + offset + (posDouble - unitDouble) * (unitDouble - offset) / unitDouble
        }
        return step.toDouble() + delta - posDouble
    }

    fun fastArpGroupMap(): MeshSeqFastArpMap {
        val leaders = LinkedHashMap<Int, MeshSeqFastArpGroup>()
        val suppressedMembers = HashSet<Int>()
        for (group in voiceGroups) {
            val first = group.firstOrNull()
            val stepMs = if (first != null && first in voices.indices) voices[first].fastArpMs else null
            if (first != null && stepMs != null) {
                leaders[first] = MeshSeqFastArpGroup(stepMs = stepMs, members = group)
                for (member in group.drop(1)) {
                    if (member in voices.indices) {
                        suppressedMembers.add(member)
                    }
                }
            }
        }
        return MeshSeqFastArpMap(leaders = leaders, suppressedMembers = suppressedMembers)
    }

    fun mixFactors(): MeshSeqMixFactors {
        val share = DoubleArray(voices.size) { 1.0 }
        val groupedVoices = HashSet<Int>()
        var activeParts = 0

        for (group in voiceGroups) {
            val active = group.filter { it in voices.indices && voices[it].notes.isNotEmpty() }
            if (active.size >= 2) {
                activeParts += 1
                applyGroupMixShare(group = group, active = active, share = share, groupedVoices = groupedVoices)
            }
        }

        for (index in voices.indices) {
            if (index !in groupedVoices && voices[index].notes.isNotEmpty()) {
                activeParts += 1
            }
        }

        val busGain = if (activeParts > 2) sqrt(2.0 / activeParts.toDouble()) else 1.0
        return MeshSeqMixFactors(busGain = busGain, voiceShare = share)
    }

    private fun applyGroupMixShare(
        group: List<Int>,
        active: List<Int>,
        share: DoubleArray,
        groupedVoices: MutableSet<Int>,
    ) {
        val first = group.firstOrNull()
        if (first != null && first in voices.indices && voices[first].fastArpMs != null) {
            for (voiceIndex in active) {
                share[voiceIndex] = if (voiceIndex == first) 1.0 else 0.0
                groupedVoices.add(voiceIndex)
            }
            return
        }
        val groupShare = 1.0 / sqrt(active.size.toDouble())
        for (voiceIndex in active) {
            share[voiceIndex] = groupShare
            groupedVoices.add(voiceIndex)
        }
    }

    fun glideFromPitches(voiceIndex: Int): List<Int?> {
        if (voiceIndex !in voices.indices) return emptyList()
        val voice = voices[voiceIndex]
        if (!voice.glide) return List(voice.notes.size) { null }
        return voice.notes.mapIndexed { index, note ->
            if (index <= 0) {
                null
            } else {
                val previous = voice.notes[index - 1]
                if (previous.startStep + previous.lengthSteps >= note.startStep && previous.pitch != note.pitch) {
                    previous.pitch
                } else {
                    null
                }
            }
        }
    }

    fun forEachDrumHit(startStep: Int, endExclusive: Int, body: (MeshSeqDrumHit) -> Unit) {
        val limit = minOf(endExclusive, totalSteps)
        val start = maxOf(0, startStep)
        if (start >= limit) return
        val order = effectiveDrumOrder ?: return
        val patSteps = patternSteps
        if (patSteps <= 0) return

        val firstSlot = start / patSteps
        val lastSlot = (limit - 1) / patSteps
        for (slot in firstSlot..lastSlot) {
            val slotStart = slot * patSteps
            val patternIndex = order[slot % order.size]
            val pattern = drums.patterns[patternIndex]
            val softPattern = drums.softPatterns.getOrNull(patternIndex)
            for (sound in 0 until MeshSeqDrumPattern.SOUND_COUNT) {
                val steps = pattern.hitsBySound[sound]
                if (steps.isEmpty()) continue
                val softSteps = softPattern?.hitsBySound?.getOrNull(sound).orEmpty()
                val softSet = if (softSteps.isEmpty()) emptySet() else softSteps.toHashSet()
                for (localStep in steps) {
                    if (localStep >= patSteps) continue
                    val globalStep = slotStart + localStep
                    if (globalStep in start until limit) {
                        body(MeshSeqDrumHit(step = globalStep, sound = sound, isSoft = localStep in softSet))
                    }
                }
            }
        }
    }

    fun drumEvents(limitSteps: Int? = null): List<MeshSeqDrumHit> {
        val targetSteps = minOf(limitSteps ?: totalSteps, totalSteps)
        val hits = ArrayList<MeshSeqDrumHit>()
        forEachDrumHit(0, targetSteps) { hits.add(it) }
        hits.sortWith(compareBy<MeshSeqDrumHit> { it.step }.thenBy { it.sound })
        return hits
    }

    companion object {
        const val FULL_LEVEL = 15
        const val MAX_VOICES = 10
        const val MAX_PATTERNS = 8
        const val MAX_SWING = 100
        const val DEFAULT_FAST_ARP_MS = 20
        const val MINIMUM_FAST_ARP_MS = 10
        const val MAX_SEQUENCE_SECONDS = 600.0
        const val MIN_LOOP_SECONDS = 1.0
        const val SOFT_HIT_GAIN = 0.31622776601683794
        const val STANDARD_BEATS_PER_BAR = 4
        const val SECONDS_PER_MINUTE = 60.0
        private const val TRIPLET_DIVISOR = 3
        private const val EIGHTH_SWING_SUBDIVISION = 2
        private const val SIXTEENTH_SWING_SUBDIVISION = 4
        private const val SWING_DIVISOR = 300.0
        private val METER_DENOMINATORS = intArrayOf(4, 8, 16, 32)
        private const val LEVEL_STEP_DB = 2.0
        private const val DECIBEL_DIVISOR = 20.0
        private const val LEVEL_BASE = 10.0

        fun levelGain(level: Int?): Double {
            if (level == null || level >= FULL_LEVEL) return 1.0
            val clamped = maxOf(0, level)
            return LEVEL_BASE.pow(-(FULL_LEVEL - clamped).toDouble() * LEVEL_STEP_DB / DECIBEL_DIVISOR)
        }

        fun heldSegments(notes: List<MeshSeqNote>): List<MeshSeqHeldSegment> {
            data class PitchEvent(val step: Int, val delta: Int, val pitch: Int)
            val events = ArrayList<PitchEvent>(notes.size * 2)
            for (note in notes) {
                events.add(PitchEvent(step = note.startStep, delta = 1, pitch = note.pitch))
                events.add(PitchEvent(step = note.startStep + note.lengthSteps, delta = -1, pitch = note.pitch))
            }
            events.sortBy { it.step }

            val held = HashMap<Int, Int>()
            val boundaries = ArrayList<Pair<Int, List<Int>>>()
            var index = 0
            while (index < events.size) {
                val step = events[index].step
                var struck = false
                while (index < events.size && events[index].step == step) {
                    val event = events[index]
                    held[event.pitch] = (held[event.pitch] ?: 0) + event.delta
                    if (event.delta > 0) {
                        struck = true
                    }
                    index += 1
                }
                val pitches = held.entries.filter { it.value > 0 }.map { it.key }.sorted()
                val last = boundaries.lastOrNull()
                if (last != null && !struck && last.second == pitches) {
                    continue
                }
                boundaries.add(step to pitches)
            }

            if (boundaries.size < 2) return emptyList()
            val segments = ArrayList<MeshSeqHeldSegment>()
            for (i in 0 until boundaries.size - 1) {
                val current = boundaries[i]
                val next = boundaries[i + 1]
                if (current.second.isNotEmpty() && next.first > current.first) {
                    segments.add(
                        MeshSeqHeldSegment(
                            startStep = current.first,
                            lengthSteps = next.first - current.first,
                            pitches = current.second,
                        ),
                    )
                }
            }
            return segments
        }
    }
}
