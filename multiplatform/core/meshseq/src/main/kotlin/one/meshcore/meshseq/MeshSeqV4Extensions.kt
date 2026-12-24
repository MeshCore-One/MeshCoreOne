package one.meshcore.meshseq

import uniffi.mc1_ffi.cleanMeshSeqMessage

internal object MeshSeqV4Extensions {
    private const val BYTE_MASK = 0xFF
    private const val BITS_PER_BYTE = 8
    private const val BYTE_ROUND_OFFSET = 7
    private const val HIGH_NIBBLE_SHIFT = 4
    private const val LOW_NIBBLE_MASK = 0x0F
    private const val DRUM_PART_ID = 15
    private const val RUN_PATTERN_SHIFT = 5
    private const val RUN_LENGTH_MASK = 31
    private const val EXTRA_VOICE_SLOT_COUNT = 8
    private const val EXTENSION_MIN_HEADER_BYTES = 2
    private const val SWING_SIXTEENTH_MARKER = 1
    private const val STEP_BYTE_SHIFT = 3
    private const val STEP_BIT_MASK = 7

    private class PendingExtensions(
        val levels: LinkedHashMap<Int, Int> = LinkedHashMap(),
        val soft: LinkedHashMap<Int, MeshSeqDrumPattern> = LinkedHashMap(),
        val groups: MutableList<Int> = ArrayList(),
        var glideMask: Int = 0,
        val fastArps: MutableList<Pair<Int, Int>> = ArrayList(),
    )

    fun readDrumPattern(
        bytes: ByteArray,
        cursor: MeshSeqV4Decoder.Cursor,
        limit: Int,
        patternSteps: Int,
    ): MeshSeqDrumPattern {
        MeshSeqV4Decoder.requireDamaged(cursor.pos < limit)
        val mask = bytes[cursor.pos].toInt() and BYTE_MASK
        cursor.pos += 1
        val byteCount = (patternSteps + BYTE_ROUND_OFFSET) / BITS_PER_BYTE
        val hitsBySound = MutableList<List<Int>>(MeshSeqDrumPattern.SOUND_COUNT) { emptyList() }
        for (sound in 0 until MeshSeqDrumPattern.SOUND_COUNT) {
            if ((mask and (1 shl sound)) == 0) continue
            MeshSeqV4Decoder.requireDamaged(cursor.pos + byteCount <= limit)
            val steps = ArrayList<Int>()
            for (step in 0 until patternSteps) {
                val byteVal = bytes[cursor.pos + (step ushr STEP_BYTE_SHIFT)].toInt() and BYTE_MASK
                if ((byteVal and (1 shl (step and STEP_BIT_MASK))) != 0) {
                    steps.add(step)
                }
            }
            hitsBySound[sound] = steps
            cursor.pos += byteCount
        }
        return MeshSeqDrumPattern(hitsBySound = hitsBySound)
    }

    fun parseExtensions(
        bytes: ByteArray,
        cursor: MeshSeqV4Decoder.Cursor,
        initialSong: MeshSeqSong,
        patternSteps: Int,
        totalExpandedEvents: MeshSeqV4Decoder.EventCounter,
        maxTotalExpandedEvents: Int?,
    ): MeshSeqSong {
        val pending = PendingExtensions()
        val seenKnownTypes = HashSet<Int>()
        var song = initialSong

        while (cursor.pos < bytes.size) {
            MeshSeqV4Decoder.requireDamaged(cursor.pos + EXTENSION_MIN_HEADER_BYTES <= bytes.size)
            val type = bytes[cursor.pos].toInt() and BYTE_MASK
            cursor.pos += 1
            if (type in MeshSeqV4Decoder.EXT_ARRANGE..MeshSeqV4Decoder.EXT_FAST) {
                MeshSeqV4Decoder.requireDamaged(seenKnownTypes.add(type))
            }
            val blockLength = MeshSeqV4Decoder.readVarint(bytes = bytes, cursor = cursor, limit = bytes.size)
            MeshSeqV4Decoder.requireDamaged(cursor.pos + blockLength <= bytes.size)
            val end = cursor.pos + blockLength

            if (blockLength > 0) {
                song = applyExtensionBlock(
                    type = type,
                    bytes = bytes,
                    start = cursor.pos,
                    end = end,
                    song = song,
                    pending = pending,
                    patternSteps = patternSteps,
                    totalExpandedEvents = totalExpandedEvents,
                    maxTotalExpandedEvents = maxTotalExpandedEvents,
                )
            }
            cursor.pos = end
        }

        return finalizeExtensions(pending = pending, song = song)
    }

    private fun applyExtensionBlock(
        type: Int,
        bytes: ByteArray,
        start: Int,
        end: Int,
        song: MeshSeqSong,
        pending: PendingExtensions,
        patternSteps: Int,
        totalExpandedEvents: MeshSeqV4Decoder.EventCounter,
        maxTotalExpandedEvents: Int?,
    ): MeshSeqSong = when (type) {
        MeshSeqV4Decoder.EXT_ARRANGE -> applyArrangeBlock(
            bytes = bytes,
            start = start,
            end = end,
            patternSteps = patternSteps,
            song = song,
        )
        MeshSeqV4Decoder.EXT_VOICES -> applyVoicesBlock(
            bytes = bytes,
            start = start,
            end = end,
            song = song,
            totalExpandedEvents = totalExpandedEvents,
            maxTotalExpandedEvents = maxTotalExpandedEvents,
        )
        MeshSeqV4Decoder.EXT_LEVELS -> {
            for (idx in start until end) {
                val b = bytes[idx].toInt() and BYTE_MASK
                pending.levels[b ushr HIGH_NIBBLE_SHIFT] = b and LOW_NIBBLE_MASK
            }
            song
        }
        MeshSeqV4Decoder.EXT_SOFT -> {
            val blockCursor = MeshSeqV4Decoder.Cursor(start)
            while (blockCursor.pos < end) {
                val patternIndex = bytes[blockCursor.pos].toInt() and BYTE_MASK
                blockCursor.pos += 1
                pending.soft[patternIndex] = readDrumPattern(
                    bytes = bytes,
                    cursor = blockCursor,
                    limit = end,
                    patternSteps = patternSteps,
                )
            }
            song
        }
        MeshSeqV4Decoder.EXT_PICKUP -> {
            val q = bytes[start].toInt() and BYTE_MASK
            if (q in 1 until song.barSteps) song.copy(pickupSteps = q) else song
        }
        MeshSeqV4Decoder.EXT_GROUPS -> {
            var blockCursor = start
            while (blockCursor + 1 < end) {
                val lo = bytes[blockCursor].toInt() and BYTE_MASK
                val hi = bytes[blockCursor + 1].toInt() and BYTE_MASK
                pending.groups.add(lo or (hi shl BITS_PER_BYTE))
                blockCursor += 2
            }
            song
        }
        MeshSeqV4Decoder.EXT_MESSAGE -> song.copy(
            message = cleanMeshSeqMessage(bytes.copyOfRange(start, end)),
        )
        MeshSeqV4Decoder.EXT_SWING -> {
            val amount = bytes[start].toInt() and BYTE_MASK
            if (amount > 0) {
                val swingSixteenths = (end - start) >= 2 &&
                    (bytes[start + 1].toInt() and BYTE_MASK) == SWING_SIXTEENTH_MARKER
                song.copy(
                    swingAmount = minOf(amount, MeshSeqSong.MAX_SWING),
                    swingSixteenths = swingSixteenths,
                )
            } else {
                song
            }
        }
        MeshSeqV4Decoder.EXT_GLIDE -> {
            if (end - start >= 2) {
                val lo = bytes[start].toInt() and BYTE_MASK
                val hi = bytes[start + 1].toInt() and BYTE_MASK
                pending.glideMask = pending.glideMask or (lo or (hi shl BITS_PER_BYTE))
            }
            song
        }
        MeshSeqV4Decoder.EXT_FAST -> {
            var blockCursor = start
            while (blockCursor + 1 < end) {
                val voiceIndex = bytes[blockCursor].toInt() and BYTE_MASK
                val stepMs = bytes[blockCursor + 1].toInt() and BYTE_MASK
                pending.fastArps.add(voiceIndex to stepMs)
                blockCursor += 2
            }
            song
        }
        else -> song
    }

    private fun applyArrangeBlock(
        bytes: ByteArray,
        start: Int,
        end: Int,
        patternSteps: Int,
        song: MeshSeqSong,
    ): MeshSeqSong {
        val extraCount = bytes[start].toInt() and BYTE_MASK
        MeshSeqV4Decoder.requireDamaged(extraCount <= MeshSeqSong.MAX_PATTERNS - 1)
        val blockCursor = MeshSeqV4Decoder.Cursor(start + 1)
        val extraPatterns = ArrayList<MeshSeqDrumPattern>(extraCount)
        repeat(extraCount) {
            extraPatterns.add(
                readDrumPattern(
                    bytes = bytes,
                    cursor = blockCursor,
                    limit = end,
                    patternSteps = patternSteps,
                ),
            )
        }
        val order = ArrayList<Int>()
        while (blockCursor.pos < end) {
            val runByte = bytes[blockCursor.pos].toInt() and BYTE_MASK
            blockCursor.pos += 1
            val patternIndex = runByte ushr RUN_PATTERN_SHIFT
            val runLength = (runByte and RUN_LENGTH_MASK) + 1
            val resolved = if (patternIndex <= extraCount) patternIndex else 0
            repeat(runLength) {
                order.add(resolved)
            }
        }
        val allPatterns = listOf(song.drums.patterns[0]) + extraPatterns
        return song.copy(drums = song.drums.copy(patterns = allPatterns, order = order))
    }

    private fun applyVoicesBlock(
        bytes: ByteArray,
        start: Int,
        end: Int,
        song: MeshSeqSong,
        totalExpandedEvents: MeshSeqV4Decoder.EventCounter,
        maxTotalExpandedEvents: Int?,
    ): MeshSeqSong {
        val mask = bytes[start].toInt() and BYTE_MASK
        val blockCursor = MeshSeqV4Decoder.Cursor(start + 1)
        val voices = song.voices.toMutableList()
        for (k in 0 until EXTRA_VOICE_SLOT_COUNT) {
            if ((mask and (1 shl k)) == 0) continue
            val voiceIndex = k + 2
            while (voices.size <= voiceIndex) {
                val idx = voices.size
                val defaults = MeshSeqV4Decoder.extraVoiceDefaults[(idx - 2) % MeshSeqV4Decoder.extraVoiceDefaults.size]
                voices.add(MeshSeqVoice(lowestNote = defaults.first, instrument = defaults.second))
            }
            voices[voiceIndex] = MeshSeqV4Decoder.readVoice(
                bytes = bytes,
                cursor = blockCursor,
                limit = end,
                totalExpandedEvents = totalExpandedEvents,
                maxTotalExpandedEvents = maxTotalExpandedEvents,
            )
        }
        return song.copy(voices = voices)
    }

    private fun playedFastArpMilliseconds(raw: Int): Int = when {
        raw == 0 -> MeshSeqSong.DEFAULT_FAST_ARP_MS
        raw < MeshSeqSong.MINIMUM_FAST_ARP_MS -> MeshSeqSong.MINIMUM_FAST_ARP_MS
        else -> raw
    }

    private fun finalizeExtensions(pending: PendingExtensions, song: MeshSeqSong): MeshSeqSong {
        val voices = song.voices.toMutableList()
        val drumLevel = applyLevels(pending.levels, voices, song.drums.level)
        val groups = buildVoiceGroups(pending.groups, voices)
        applyGlides(pending.glideMask, voices)
        applyFastArps(pending.fastArps, groups, voices)
        val softPatterns = buildSoftPatterns(pending.soft, song.drums.patterns)
        val drums = song.drums.copy(level = drumLevel, softPatterns = softPatterns)
        return song.copy(voices = voices, voiceGroups = groups, drums = drums)
    }

    private fun applyLevels(levels: Map<Int, Int>, voices: MutableList<MeshSeqVoice>, initialDrumLevel: Int?): Int? {
        var drumLevel = initialDrumLevel
        for ((part, level) in levels) {
            if (level < MeshSeqSong.FULL_LEVEL) {
                if (part == DRUM_PART_ID) {
                    drumLevel = level
                } else if (part in voices.indices) {
                    voices[part] = voices[part].copy(level = level)
                }
            }
        }
        return drumLevel
    }

    private fun buildVoiceGroups(groupMasks: List<Int>, voices: List<MeshSeqVoice>): List<List<Int>> {
        val inGroup = HashSet<Int>()
        val groups = ArrayList<List<Int>>()
        for (mask in groupMasks) {
            val members = ArrayList<Int>()
            for (k in 0 until MeshSeqSong.MAX_VOICES) {
                val hasBit = (mask and (1 shl k)) != 0
                val isActive = k in voices.indices && voices[k].notes.isNotEmpty()
                if (hasBit && isActive && k !in inGroup) {
                    members.add(k)
                }
            }
            if (members.size >= 2) {
                inGroup.addAll(members)
                groups.add(members)
            }
        }
        return groups
    }

    private fun applyGlides(glideMask: Int, voices: MutableList<MeshSeqVoice>) {
        for (k in voices.indices) {
            if ((glideMask and (1 shl k)) != 0 && voices[k].notes.isNotEmpty()) {
                voices[k] = voices[k].copy(glide = true)
            }
        }
    }

    private fun applyFastArps(
        fastArps: List<Pair<Int, Int>>,
        groups: List<List<Int>>,
        voices: MutableList<MeshSeqVoice>,
    ) {
        for ((voiceIndex, stepMs) in fastArps) {
            val first = groups.firstOrNull { voiceIndex in it }?.firstOrNull()
            if (first != null && voices[first].fastArpMs == null) {
                voices[first] = voices[first].copy(fastArpMs = playedFastArpMilliseconds(stepMs))
            }
        }
    }

    private fun buildSoftPatterns(
        soft: Map<Int, MeshSeqDrumPattern>,
        patterns: List<MeshSeqDrumPattern>,
    ): List<MeshSeqDrumPattern> {
        val softPatterns = MutableList(patterns.size) { MeshSeqDrumPattern() }
        for ((patternIndex, rawSoft) in soft) {
            if (patternIndex in patterns.indices) {
                val realHits = patterns[patternIndex].hitsBySound
                val filtered = List(MeshSeqDrumPattern.SOUND_COUNT) { sound ->
                    val validSet = realHits[sound].toHashSet()
                    rawSoft.hitsBySound[sound].filter { it in validSet }
                }
                softPatterns[patternIndex] = MeshSeqDrumPattern(hitsBySound = filtered)
            }
        }
        return softPatterns
    }
}
