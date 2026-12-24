package one.meshcore.meshseq

import one.meshcore.meshseq.synth.MeshSeqInstrumentTables
import one.meshcore.meshseq.synth.MeshSeqSynthConstants
import uniffi.mc1_ffi.cleanMeshSeqMessage
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sqrt

object MeshSeqV4Decoder {
    const val SUPPORTED_REVISION = 4
    const val DEFAULT_SYNCHRONOUS_EVENT_CAP = 65535
    private const val MAX_EVENTS_PER_VOICE = 65535
    private const val SPAN_SEMITONES = 29
    private const val MAX_MIDI_NOTE = 127
    private const val MAX_LOWEST_NOTE = MAX_MIDI_NOTE + 1 - SPAN_SEMITONES
    private const val REPEAT_CODE = 30
    private const val TIE_CODE = 31
    private const val CORE_VOICE_COUNT = 2
    private const val MINIMUM_HEADER_BYTES = 3
    private const val TEMPO_OFFSET = 40
    private val DURATION_TABLE = intArrayOf(1, 2, 3, 4, 6, 8, 12, 16)
    const val WAVEFORM_BAR_COUNT = 48

    private const val BYTE_MASK = 0xFF
    private const val HIGH_NIBBLE_SHIFT = 4
    private const val LOW_NIBBLE_MASK = 0x0F
    private const val DRUM_BARS_SHIFT = 5
    private const val DRUM_BARS_MASK = 3
    private const val LOOP_FLAG_MASK = 0x80
    private const val CUSTOM_BAR_FLAG_MASK = 0x08
    private const val CORE_DRUMS_FLAG_MASK = 0x04
    private const val EXTENSIONS_FLAG_MASK = 0x10
    private const val VARINT_CONT_BIT = 0x80
    private const val VARINT_DATA_MASK = 0x7F
    private const val VARINT_SHIFT = 7
    private const val CODE_SHIFT = 3
    private const val DURATION_MASK = 0x07
    private const val INSTRUMENT_MASK = 0x7F
    private const val REPEAT_LONG_FLAG = 0x80
    private const val REPEAT_LONG_COUNT_SHIFT = 6
    private const val REPEAT_LONG_Y_SHIFT = 1
    private const val REPEAT_LONG_Y_MASK = 63
    private const val REPEAT_LONG_DIST_HIGH_MASK = 1
    private const val REPEAT_LONG_DIST_HIGH_SHIFT = 8
    private const val REPEAT_SHORT_Y_SHIFT = 6
    private const val REPEAT_SHORT_DIST_MASK = 63
    private const val REPEAT_BASE_COUNT = 2
    private const val VOICE_MIN_HEADER_BYTES = 3
    private const val BITS_PER_BYTE = 8
    private const val BYTE_ROUND_OFFSET = 7
    private const val EXTENSION_MIN_HEADER_BYTES = 2

    internal const val EXT_ARRANGE = 1
    internal const val EXT_VOICES = 2
    internal const val EXT_LEVELS = 3
    internal const val EXT_SOFT = 4
    internal const val EXT_PICKUP = 5
    internal const val EXT_GROUPS = 6
    internal const val EXT_MESSAGE = 7
    internal const val EXT_SWING = 8
    internal const val EXT_GLIDE = 9
    internal const val EXT_FAST = 10

    internal val extraVoiceDefaults: List<Pair<Int, Int>> = listOf(
        60 to 4,
        48 to 89,
        60 to 11,
        60 to 73,
        48 to 48,
        60 to 56,
        28 to 33,
        48 to 24,
    )
    private val coreVoiceDefaults: List<Pair<Int, Int>> = listOf(60 to 81, 31 to 38)

    internal class ExceededTotalEventCapException : Exception()

    internal class Cursor(var pos: Int = 0)

    internal class EventCounter(var total: Int = 0)

    internal data class HeaderParse(val song: MeshSeqSong, val partsFlags: Int, val bodyStart: Int)

    private object WaveformMetrics {
        const val MAX_VISUAL_SUSTAIN = 0.35
        const val MINIMUM_DECAY_SECONDS = 0.08
        const val DECAY_TIME_SCALE = 0.45
        const val SUSTAIN_SCALE = 0.55
        val softDrumScale: Double = MeshSeqSynthConstants.softHitGain.toDouble()
        const val BUCKET_END_EPSILON = 0.0001
        const val HALF = 0.5
    }

    fun decode(payload: ByteArray, maxTotalExpandedEvents: Int? = null): MeshSeqSong {
        val header = parseHeader(payload)
        val cursor = Cursor(header.bodyStart)
        val totalExpandedEvents = EventCounter()
        val voices = header.song.voices.toMutableList()
        var drums = header.song.drums
        var song = header.song

        for (voiceIndex in 0 until CORE_VOICE_COUNT) {
            if ((header.partsFlags and (1 shl voiceIndex)) != 0) {
                voices[voiceIndex] = readVoice(
                    bytes = payload,
                    cursor = cursor,
                    limit = payload.size,
                    totalExpandedEvents = totalExpandedEvents,
                    maxTotalExpandedEvents = maxTotalExpandedEvents,
                )
            }
        }
        song = song.copy(voices = voices)

        val patternSteps = song.patternSteps
        if ((header.partsFlags and CORE_DRUMS_FLAG_MASK) != 0) {
            val primaryPattern = MeshSeqV4Extensions.readDrumPattern(
                bytes = payload,
                cursor = cursor,
                limit = payload.size,
                patternSteps = patternSteps,
            )
            drums = drums.copy(patterns = listOf(primaryPattern))
            song = song.copy(drums = drums)
        }

        if ((header.partsFlags and EXTENSIONS_FLAG_MASK) != 0) {
            song = MeshSeqV4Extensions.parseExtensions(
                bytes = payload,
                cursor = cursor,
                initialSong = song,
                patternSteps = patternSteps,
                totalExpandedEvents = totalExpandedEvents,
                maxTotalExpandedEvents = maxTotalExpandedEvents,
            )
        } else {
            requireDamaged(cursor.pos >= payload.size)
        }

        requireDamaged(song.totalSteps > 0)
        val straightSeconds = song.totalSteps.toDouble() * MeshSeqSong.SECONDS_PER_MINUTE /
            song.bpm.toDouble() / song.stepsPerQuarter.toDouble()
        requireDamaged(straightSeconds <= MeshSeqSong.MAX_SEQUENCE_SECONDS)

        return song
    }

    fun extractTitleMessage(data: ByteArray): String? {
        val header = try {
            parseHeader(data)
        } catch (_: MeshSeqCodecException) {
            return null
        }
        if ((header.partsFlags and EXTENSIONS_FLAG_MASK) == 0) return null
        val cursor = Cursor(header.bodyStart)
        if (!skipCoreVoices(data, header.partsFlags, cursor)) return null
        if (!skipCoreDrums(data, header, cursor)) return null
        return findMessageExtension(data, cursor)
    }

    private fun skipCoreVoices(data: ByteArray, partsFlags: Int, cursor: Cursor): Boolean {
        for (voiceIndex in 0 until CORE_VOICE_COUNT) {
            if ((partsFlags and (1 shl voiceIndex)) == 0) continue
            if (cursor.pos + VOICE_MIN_HEADER_BYTES > data.size) return false
            cursor.pos += 2
            val count = tryReadVarintOrNull(data, cursor, data.size) ?: return false
            if (cursor.pos + count > data.size) return false
            cursor.pos += count
        }
        return true
    }

    private fun skipCoreDrums(data: ByteArray, header: HeaderParse, cursor: Cursor): Boolean {
        if ((header.partsFlags and CORE_DRUMS_FLAG_MASK) == 0) return true
        if (cursor.pos >= data.size) return false
        val mask = data[cursor.pos].toInt() and BYTE_MASK
        cursor.pos += 1
        val bytesPerSound = (header.song.patternSteps + BYTE_ROUND_OFFSET) / BITS_PER_BYTE
        val skip = mask.countOneBits() * bytesPerSound
        if (cursor.pos + skip > data.size) return false
        cursor.pos += skip
        return true
    }

    private fun findMessageExtension(data: ByteArray, cursor: Cursor): String? {
        while (cursor.pos < data.size) {
            if (cursor.pos + EXTENSION_MIN_HEADER_BYTES > data.size) return null
            val type = data[cursor.pos].toInt() and BYTE_MASK
            cursor.pos += 1
            val length = tryReadVarintOrNull(data, cursor, data.size) ?: return null
            if (cursor.pos + length > data.size) return null
            if (type == EXT_MESSAGE && length > 0) {
                return cleanMeshSeqMessage(data.copyOfRange(cursor.pos, cursor.pos + length))
            }
            cursor.pos += length
        }
        return null
    }

    fun decodeSummary(data: ByteArray, canonicalText: String): MeshSeqSummary = try {
        val song = decode(payload = data, maxTotalExpandedEvents = DEFAULT_SYNCHRONOUS_EVENT_CAP)
        makeSummary(song = song, payloadByteCount = data.size, canonicalText = canonicalText)
    } catch (_: ExceededTotalEventCapException) {
        val song = decodeHeaderOnly(data)
        makeSummary(song = song, payloadByteCount = data.size, canonicalText = canonicalText)
    }

    internal fun decodeHeaderOnly(data: ByteArray): MeshSeqSong {
        val header = parseHeader(data)
        return header.song.copy(message = extractTitleMessage(data))
    }

    internal fun makeSummary(song: MeshSeqSong, payloadByteCount: Int, canonicalText: String): MeshSeqSummary {
        val activeVoices = song.voices.count { it.notes.isNotEmpty() }
        val hasDrums = song.effectiveDrumOrder != null
        val bars = buildWaveformBars(song = song, barCount = WAVEFORM_BAR_COUNT)
        return MeshSeqSummary(
            canonicalText = canonicalText,
            payloadByteCount = payloadByteCount,
            durationSeconds = song.durationSeconds,
            isPlayable = song.isPlayable,
            bpm = song.bpm,
            meterLabel = song.meterDisplayString,
            voiceCount = activeVoices,
            hasDrums = hasDrums,
            loopByDefault = song.loopsByDefault,
            message = song.message,
            waveformBars = bars,
        )
    }

    internal fun parseHeader(bytes: ByteArray): HeaderParse {
        requireDamaged(bytes.size >= MINIMUM_HEADER_BYTES)
        val headerByte = bytes[0].toInt() and BYTE_MASK
        val rev = headerByte ushr HIGH_NIBBLE_SHIFT
        val spq = headerByte and LOW_NIBBLE_MASK
        requireDamaged(spq > 0)
        if (rev > SUPPORTED_REVISION) throw MeshSeqCodecException.Unsupported
        requireDamaged(rev >= SUPPORTED_REVISION)

        val bpm = (bytes[1].toInt() and BYTE_MASK) + TEMPO_OFFSET
        val parts = bytes[2].toInt() and BYTE_MASK
        val drumBars = ((parts ushr DRUM_BARS_SHIFT) and DRUM_BARS_MASK) + 1
        val hasLoopFlag = (parts and LOOP_FLAG_MASK) != 0
        var cursor = MINIMUM_HEADER_BYTES
        var customBarSteps: Int? = null
        if ((parts and CUSTOM_BAR_FLAG_MASK) != 0) {
            requireDamaged(cursor < bytes.size)
            val barByte = bytes[cursor].toInt() and BYTE_MASK
            requireDamaged(barByte > 0)
            customBarSteps = barByte
            cursor += 1
        }

        val initialVoices = List(CORE_VOICE_COUNT) { idx ->
            MeshSeqVoice(lowestNote = coreVoiceDefaults[idx].first, instrument = coreVoiceDefaults[idx].second)
        }
        val song = MeshSeqSong(
            stepsPerQuarter = spq,
            bpm = bpm,
            customBarSteps = customBarSteps,
            hasLoopFlag = hasLoopFlag,
            voices = initialVoices,
            drums = MeshSeqDrums(bars = drumBars),
        )
        return HeaderParse(song = song, partsFlags = parts, bodyStart = cursor)
    }

    private fun tryReadVarintOrNull(bytes: ByteArray, cursor: Cursor, limit: Int): Int? = try {
        readVarint(bytes, cursor, limit)
    } catch (_: MeshSeqCodecException) {
        null
    }

    internal fun readVarint(bytes: ByteArray, cursor: Cursor, limit: Int): Int {
        requireDamaged(cursor.pos < limit)
        val first = bytes[cursor.pos].toInt() and BYTE_MASK
        cursor.pos += 1
        if ((first and VARINT_CONT_BIT) == 0) {
            return first
        }
        requireDamaged(cursor.pos < limit)
        val second = bytes[cursor.pos].toInt() and BYTE_MASK
        cursor.pos += 1
        requireDamaged((second and VARINT_CONT_BIT) == 0)
        return (first and VARINT_DATA_MASK) or (second shl VARINT_SHIFT)
    }

    internal fun readVoice(
        bytes: ByteArray,
        cursor: Cursor,
        limit: Int,
        totalExpandedEvents: EventCounter,
        maxTotalExpandedEvents: Int?,
    ): MeshSeqVoice {
        requireDamaged(cursor.pos + VOICE_MIN_HEADER_BYTES <= limit)
        val lowest = bytes[cursor.pos].toInt() and BYTE_MASK
        val instrument = (bytes[cursor.pos + 1].toInt() and BYTE_MASK) and INSTRUMENT_MASK
        cursor.pos += 2
        requireDamaged(lowest <= MAX_LOWEST_NOTE)
        val eventByteCount = readVarint(bytes = bytes, cursor = cursor, limit = limit)
        requireDamaged(cursor.pos + eventByteCount <= limit)

        val end = cursor.pos + eventByteCount
        val events = expandVoiceEvents(
            bytes = bytes,
            start = cursor.pos,
            end = end,
            totalExpandedEvents = totalExpandedEvents,
            maxTotalExpandedEvents = maxTotalExpandedEvents,
        )
        cursor.pos = end

        return assembleVoice(lowest = lowest, instrument = instrument, events = events)
    }

    private fun expandVoiceEvents(
        bytes: ByteArray,
        start: Int,
        end: Int,
        totalExpandedEvents: EventCounter,
        maxTotalExpandedEvents: Int?,
    ): List<Pair<Int, Int>> {
        val events = ArrayList<Pair<Int, Int>>()
        var j = start
        while (j < end) {
            val byte = bytes[j].toInt() and BYTE_MASK
            val code = byte ushr CODE_SHIFT
            val durationIndex = byte and DURATION_MASK
            j += 1
            if (code == REPEAT_CODE) {
                requireDamaged(j < end)
                val y = bytes[j].toInt() and BYTE_MASK
                j += 1
                val count: Int
                val distance: Int
                if ((y and REPEAT_LONG_FLAG) != 0) {
                    requireDamaged(j < end)
                    val z = bytes[j].toInt() and BYTE_MASK
                    j += 1
                    count = (
                        (durationIndex shl REPEAT_LONG_COUNT_SHIFT) or
                            ((y ushr REPEAT_LONG_Y_SHIFT) and REPEAT_LONG_Y_MASK)
                        ) + REPEAT_BASE_COUNT
                    distance = (((y and REPEAT_LONG_DIST_HIGH_MASK) shl REPEAT_LONG_DIST_HIGH_SHIFT) or z) + 1
                } else {
                    count = ((durationIndex shl 1) or ((y ushr REPEAT_SHORT_Y_SHIFT) and 1)) + REPEAT_BASE_COUNT
                    distance = (y and REPEAT_SHORT_DIST_MASK) + 1
                }
                val fromIndex = events.size - distance
                requireDamaged(fromIndex >= 0 && events.size + count <= MAX_EVENTS_PER_VOICE)
                if (maxTotalExpandedEvents != null && totalExpandedEvents.total + count > maxTotalExpandedEvents) {
                    throw ExceededTotalEventCapException()
                }
                for (q in 0 until count) {
                    events.add(events[fromIndex + q])
                }
                totalExpandedEvents.total += count
            } else {
                requireDamaged(events.size + 1 <= MAX_EVENTS_PER_VOICE)
                if (maxTotalExpandedEvents != null && totalExpandedEvents.total + 1 > maxTotalExpandedEvents) {
                    throw ExceededTotalEventCapException()
                }
                events.add(code to DURATION_TABLE[durationIndex])
                totalExpandedEvents.total += 1
            }
        }
        return events
    }

    private fun assembleVoice(lowest: Int, instrument: Int, events: List<Pair<Int, Int>>): MeshSeqVoice {
        val notes = ArrayList<MeshSeqNote>()
        var currentStep = 0
        var hasLastNote = false
        for ((code, steps) in events) {
            if (code == TIE_CODE) {
                if (hasLastNote && notes.isNotEmpty()) {
                    val last = notes[notes.lastIndex]
                    notes[notes.lastIndex] = last.copy(lengthSteps = last.lengthSteps + steps)
                }
            } else if (code > 0) {
                notes.add(MeshSeqNote(startStep = currentStep, lengthSteps = steps, pitch = lowest + code - 1))
                hasLastNote = true
            } else {
                hasLastNote = false
            }
            currentStep += steps
        }
        val lastNoteEnd = notes.maxOfOrNull { it.startStep + it.lengthSteps } ?: 0
        val endStep = if (currentStep > lastNoteEnd) currentStep else 0
        return MeshSeqVoice(lowestNote = lowest, instrument = instrument, notes = notes, endStep = endStep)
    }

    private fun buildWaveformBars(song: MeshSeqSong, barCount: Int): List<Float> {
        val totalSteps = song.totalSteps
        val totalSwung = song.swungStep(totalSteps)
        val stepSeconds = song.stepDurationSeconds
        val hasPositiveSpan = totalSteps > 0 && barCount > 0
        val hasPositiveDuration = totalSwung > 0.0 && stepSeconds > 0.0
        if (!hasPositiveSpan || !hasPositiveDuration) {
            return emptyList()
        }

        val (busGain, voiceShares) = song.mixFactors()
        val fastArps = song.fastArpGroupMap()
        val bucketSteps = totalSwung / barCount.toDouble()
        val power = DoubleArray(barCount)

        for ((voiceIndex, voice) in song.voices.withIndex()) {
            if (voiceIndex !in fastArps.suppressedMembers) {
                val notes = resolveSummaryVoiceNotes(
                    song = song,
                    voiceIndex = voiceIndex,
                    voice = voice,
                    fastArps = fastArps,
                )
                if (notes.isNotEmpty()) {
                    val recipe = MeshSeqInstrumentTables.recipe(voice.instrument)
                    val instrumentLevel = MeshSeqInstrumentTables.level(voice.instrument).toDouble()
                    val voiceGain = busGain * voiceShares[voiceIndex] *
                        MeshSeqSong.levelGain(voice.level) * instrumentLevel
                    val decaySteps = maxOf(WaveformMetrics.MINIMUM_DECAY_SECONDS, recipe.decay.toDouble()) *
                        WaveformMetrics.DECAY_TIME_SCALE / stepSeconds
                    accumulateVoiceEnergy(
                        notes = notes,
                        song = song,
                        voiceGain = voiceGain,
                        instrument = voice.instrument,
                        sustain = minOf(recipe.sustain.toDouble(), WaveformMetrics.MAX_VISUAL_SUSTAIN),
                        decaySteps = decaySteps,
                        bucketSteps = bucketSteps,
                        power = power,
                    )
                }
            }
        }

        if (song.effectiveDrumOrder != null && song.patternSteps > 0) {
            val drumGain = MeshSeqSong.levelGain(song.drums.level) * MeshSeqSynthConstants.DRUM_LEVEL.toDouble()
            song.forEachDrumHit(0, totalSteps) { hit ->
                val rawBucket = ((song.swungStep(hit.step) / totalSwung) * barCount.toDouble()).toInt()
                val bucket = rawBucket.coerceIn(0, barCount - 1)
                val softScale = if (hit.isSoft) WaveformMetrics.softDrumScale else 1.0
                val amplitude = drumGain * MeshSeqWaveformLoudness.drumAmplitude(hit.sound) * softScale
                power[bucket] += amplitude * amplitude
            }
        }

        val energies = DoubleArray(barCount) { sqrt(power[it]) }
        val maxEnergy = energies.maxOrNull() ?: 0.0
        if (maxEnergy <= 0.0) return List(barCount) { 0f }
        return List(barCount) { (energies[it] / maxEnergy).toFloat() }
    }

    private fun resolveSummaryVoiceNotes(
        song: MeshSeqSong,
        voiceIndex: Int,
        voice: MeshSeqVoice,
        fastArps: MeshSeqFastArpMap,
    ): List<MeshSeqNote> {
        val fastGroup = fastArps.leaders[voiceIndex] ?: return voice.notes
        val combined = fastGroup.members.flatMap { memberIndex ->
            if (memberIndex in song.voices.indices) song.voices[memberIndex].notes else emptyList()
        }
        return MeshSeqSong.heldSegments(combined).map { segment ->
            MeshSeqNote(startStep = segment.startStep, lengthSteps = segment.lengthSteps, pitch = segment.pitches[0])
        }
    }

    private fun accumulateVoiceEnergy(
        notes: List<MeshSeqNote>,
        song: MeshSeqSong,
        voiceGain: Double,
        instrument: Int,
        sustain: Double,
        decaySteps: Double,
        bucketSteps: Double,
        power: DoubleArray,
    ) {
        val barCount = power.size
        for (note in notes) {
            val noteStart = song.swungStep(note.startStep)
            val noteEnd = song.swungStep(note.startStep + note.lengthSteps)
            val firstBucket = floor(noteStart / bucketSteps).toInt().coerceIn(0, barCount - 1)
            val lastBucket = floor(maxOf(noteStart, noteEnd - WaveformMetrics.BUCKET_END_EPSILON) / bucketSteps)
                .toInt()
                .coerceIn(firstBucket, barCount - 1)
            val onsetWeight = MeshSeqWaveformLoudness.amplitudeWeight(
                instrument = instrument,
                pitch = note.pitch,
                attack = true,
            )
            val bodyWeight = MeshSeqWaveformLoudness.amplitudeWeight(
                instrument = instrument,
                pitch = note.pitch,
                attack = false,
            )

            for (bucket in firstBucket..lastBucket) {
                val overlapStart = maxOf(bucket.toDouble() * bucketSteps, noteStart)
                val overlapEnd = minOf((bucket + 1).toDouble() * bucketSteps, noteEnd)
                val overlap = maxOf(0.0, overlapEnd - overlapStart) / bucketSteps
                if (overlap <= 0.0) continue

                val isOnset = bucket == firstBucket
                val elapsedSteps = maxOf(0.0, (overlapStart + overlapEnd) * WaveformMetrics.HALF - noteStart)
                val adsr = sustain + (1.0 - sustain) * exp(-elapsedSteps / decaySteps)
                val envelope = if (isOnset) 1.0 else WaveformMetrics.SUSTAIN_SCALE * adsr
                val spectralAmplitude = if (isOnset) onsetWeight else bodyWeight
                val amplitude = voiceGain * spectralAmplitude * envelope
                power[bucket] += amplitude * amplitude * overlap
            }
        }
    }

    internal fun requireDamaged(condition: Boolean) {
        if (!condition) throw MeshSeqCodecException.Damaged
    }
}
