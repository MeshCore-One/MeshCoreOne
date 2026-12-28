package one.meshcore.meshseq

import uniffi.mc1_ffi.decodeMeshSeqSummary
import uniffi.mc1_ffi.extractMeshSeqTitle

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

    fun extractTitleMessage(data: ByteArray): String? = extractMeshSeqTitle(data)

    fun decodeSummary(data: ByteArray, canonicalText: String): MeshSeqSummary = try {
        MeshSeqCodec.makeSummary(decodeMeshSeqSummary(data, canonicalText))
    } catch (error: uniffi.mc1_codecs.MeshSeqCodecException) {
        throw MeshSeqCodec.mapCodecError(error)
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

    internal fun requireDamaged(condition: Boolean) {
        if (!condition) throw MeshSeqCodecException.Damaged
    }
}
