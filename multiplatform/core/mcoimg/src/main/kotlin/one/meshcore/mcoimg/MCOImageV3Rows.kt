package one.meshcore.mcoimg

private const val LEGACY_OP_BITS = 2
private const val LEGACY_OP_RAW = 0
private const val LEGACY_OP_COPY = 1
private const val LEGACY_OP_CHANGES = 2
private const val LEGACY_EXT_SEGMENTS = 1
private const val LEGACY_EXT_FILL_POSITIONS = 2
private const val LEGACY_EXT_REPEAT_ROWS = 3

internal fun MCOImageV3Codec.Decoder.rowValue(bits: Int, maximum: Int): Int {
    val value = reader.read(bits)
    if (value > maximum) throw MCOImageCodecException.Damaged
    return value
}

internal fun MCOImageV3Codec.Decoder.readPredictor(row: Int, virtual: Boolean, enabled: Boolean = true): Int {
    val value = if (!enabled || reader.read(1) == 0) 0 else reader.read(1) + 1
    if (row == 0 && virtual && value != 0) throw MCOImageCodecException.Damaged
    return value
}

internal fun predictedValue(
    pixels: List<Int>,
    row: Int,
    x: Int,
    rowLength: Int,
    predictor: Int,
    virtual: Boolean,
): Int {
    if (row == 0 && virtual) return 0
    val previousX =
        when (predictor) {
            1 -> (x + rowLength - 1) % rowLength
            2 -> (x + 1) % rowLength
            else -> x
        }
    return pixels[(row - 1) * rowLength + previousX]
}

internal fun copyRow(pixels: MutableList<Int>, row: Int, rowLength: Int, predictor: Int = 0, virtual: Boolean) {
    for (x in 0 until rowLength) {
        pixels[row * rowLength + x] = predictedValue(pixels, row, x, rowLength, predictor, virtual)
    }
}

internal fun MCOImageV3Codec.Decoder.decodeRepeatRows(count: Int, rowLength: Int, bits: Int): List<Int> {
    val pixels = MutableList(count) { 0 }
    for (x in 0 until rowLength) {
        pixels[x] = reader.read(bits)
    }
    for (row in 1 until (count / rowLength)) {
        if (reader.read(1) != 0) {
            copyRow(pixels, row, rowLength, virtual = false)
        } else {
            for (x in 0 until rowLength) {
                pixels[row * rowLength + x] = reader.read(bits)
            }
        }
    }
    return pixels
}

internal fun MCOImageV3Codec.Decoder.decodeLegacyRows(
    count: Int,
    rowLength: Int,
    valueBits: Int,
    maximum: Int,
): List<Int> {
    val virtual = reader.read(1) != 0
    val shifted = reader.read(1) != 0
    val pixels = MutableList(count) { 0 }
    if (!virtual) {
        for (x in 0 until rowLength) {
            pixels[x] = rowValue(valueBits, maximum)
        }
    }
    val rowCount = count / rowLength
    var row = if (virtual) 0 else 1
    while (row < rowCount) {
        row += decodeLegacyRow(pixels, row, rowCount, rowLength, valueBits, maximum, virtual, shifted)
    }
    return pixels
}

private fun MCOImageV3Codec.Decoder.decodeLegacyRow(
    pixels: MutableList<Int>,
    row: Int,
    rowCount: Int,
    rowLength: Int,
    valueBits: Int,
    maximum: Int,
    virtual: Boolean,
    shifted: Boolean,
): Int {
    val start = row * rowLength
    return when (reader.read(LEGACY_OP_BITS)) {
        LEGACY_OP_RAW -> {
            for (x in 0 until rowLength) {
                pixels[start + x] = rowValue(valueBits, maximum)
            }
            1
        }
        LEGACY_OP_COPY -> {
            copyRow(pixels, row, rowLength, virtual = virtual)
            1
        }
        LEGACY_OP_CHANGES -> {
            val prediction = readPredictor(row, virtual, enabled = shifted)
            copyRow(pixels, row, rowLength, prediction, virtual)
            val changes = reader.read(MCOImageBitReader.width(rowLength))
            if (changes > rowLength) throw MCOImageCodecException.Damaged
            var previous = -1
            repeat(changes) {
                val x = reader.read(MCOImageBitReader.width(rowLength - 1))
                if (x >= rowLength || x <= previous) throw MCOImageCodecException.Damaged
                pixels[start + x] = rowValue(valueBits, maximum)
                previous = x
            }
            1
        }
        else -> decodeLegacyExtended(pixels, row, rowCount, rowLength, valueBits, maximum, virtual, shifted)
    }
}

private fun MCOImageV3Codec.Decoder.decodeLegacyExtended(
    pixels: MutableList<Int>,
    row: Int,
    rowCount: Int,
    rowLength: Int,
    valueBits: Int,
    maximum: Int,
    virtual: Boolean,
    shifted: Boolean,
): Int {
    val start = row * rowLength
    val extended = reader.read(LEGACY_OP_BITS)
    if (extended == LEGACY_EXT_REPEAT_ROWS) {
        val repeats = reader.range(rowCount - row - 2) + 2
        for (index in row until (row + repeats)) {
            copyRow(pixels, index, rowLength, virtual = virtual)
        }
        return repeats
    }
    val prediction = readPredictor(row, virtual, enabled = shifted)
    copyRow(pixels, row, rowLength, prediction, virtual)
    when (extended) {
        LEGACY_EXT_SEGMENTS -> decodeLegacySegments(pixels, start, rowLength, valueBits, maximum)
        LEGACY_EXT_FILL_POSITIONS -> {
            val value = rowValue(valueBits, maximum)
            for (x in readLegacyPositions(rowLength)) {
                pixels[start + x] = value
            }
        }
        else -> {
            for (x in readLegacyPositions(rowLength)) {
                pixels[start + x] = rowValue(valueBits, maximum)
            }
        }
    }
    return 1
}

private fun MCOImageV3Codec.Decoder.readLegacyPositions(rowLength: Int): List<Int> {
    val positions = ArrayList<Int>()
    for (x in 0 until rowLength) {
        if (reader.read(1) != 0) positions.add(x)
    }
    if (positions.isEmpty()) throw MCOImageCodecException.Damaged
    return positions
}

private fun MCOImageV3Codec.Decoder.decodeLegacySegments(
    pixels: MutableList<Int>,
    start: Int,
    rowLength: Int,
    bits: Int,
    maximum: Int,
) {
    val positionBits = MCOImageBitReader.width(rowLength - 1)
    val segments = reader.read(positionBits) + 1
    var previousEnd = -1
    repeat(segments) {
        val x = reader.read(positionBits)
        val length = reader.read(positionBits) + 1
        if (x <= previousEnd || x + length > rowLength) throw MCOImageCodecException.Damaged
        for (offset in x until (x + length)) {
            pixels[start + offset] = rowValue(bits, maximum)
        }
        previousEnd = x + length - 1
    }
}

private const val COMPACT_OP_BITS = 3
private const val OP_COPY_ONE = 0
private const val OP_RAW = 1
private const val OP_SPARSE_POSITIONS = 2
private const val OP_FILL_POSITIONS = 3
private const val OP_SEGMENTS = 4
private const val OP_BITMASK = 5
private const val OP_REPEAT_ROWS = 6
private const val OP_COPY_PREDICTED = 7

internal fun MCOImageV3Codec.Decoder.decodeCompactRows(
    count: Int,
    rowLength: Int,
    valueBits: Int,
    maximum: Int,
    residuals: Boolean,
): List<Int> {
    val virtual = reader.read(1) != 0
    val pixels = MutableList(count) { 0 }
    if (!virtual) {
        for (x in 0 until rowLength) {
            pixels[x] = rowValue(valueBits, maximum)
        }
    }
    val rows = count / rowLength
    var row = if (virtual) 0 else 1
    while (row < rows) {
        row += decodeCompactRow(pixels, row, rows, rowLength, valueBits, maximum, residuals, virtual)
    }
    return pixels
}

private fun MCOImageV3Codec.Decoder.decodeCompactRow(
    pixels: MutableList<Int>,
    row: Int,
    rows: Int,
    rowLength: Int,
    valueBits: Int,
    maximum: Int,
    residuals: Boolean,
    virtual: Boolean,
): Int {
    val start = row * rowLength
    val op = reader.read(COMPACT_OP_BITS)
    if (op == OP_COPY_ONE || op == OP_REPEAT_ROWS) {
        val repeats = if (op == OP_COPY_ONE) 1 else reader.range(rows - row - 2) + 2
        for (index in row until (row + repeats)) {
            copyRow(pixels, index, rowLength, virtual = virtual)
        }
        return repeats
    }
    if (op == OP_RAW) {
        for (x in 0 until rowLength) {
            pixels[start + x] = rowValue(valueBits, maximum)
        }
        return 1
    }
    val prediction = readPredictor(row, virtual)
    copyRow(pixels, row, rowLength, prediction, virtual)
    if (op == OP_COPY_PREDICTED) return 1
    val residual = residuals && reader.read(1) != 0
    val positions = readCompactPositions(op, rowLength)
    if (op == OP_FILL_POSITIONS) {
        val first = positions.firstOrNull() ?: throw MCOImageCodecException.Damaged
        val base = predictedValue(pixels, row, first, rowLength, prediction, virtual)
        val value = compactValue(valueBits, maximum, base, residual)
        for (x in positions) {
            pixels[start + x] = value
        }
    } else {
        for (x in positions) {
            val base = predictedValue(pixels, row, x, rowLength, prediction, virtual)
            pixels[start + x] = compactValue(valueBits, maximum, base, residual)
        }
    }
    return 1
}

private fun MCOImageV3Codec.Decoder.readCompactPositions(op: Int, rowLength: Int): List<Int> = when (op) {
    OP_SPARSE_POSITIONS,
    OP_FILL_POSITIONS,
    -> {
        val count = reader.range(rowLength - 1) + 1
        val positions = ArrayList<Int>(count)
        var previous = -1
        for (index in 0 until count) {
            val maximumGap = rowLength - previous - (count - index - 1) - 2
            val x = previous + reader.range(maximumGap) + 1
            positions.add(x)
            previous = x
        }
        positions
    }
    OP_SEGMENTS -> {
        val count = reader.range(rowLength - 1) + 1
        val positions = ArrayList<Int>()
        var previousEnd = 0
        for (index in 0 until count) {
            val remaining = count - index - 1
            val start = previousEnd + reader.range(rowLength - previousEnd - remaining - 1)
            val length = reader.range(rowLength - start - remaining - 1) + 1
            for (x in start until (start + length)) {
                positions.add(x)
            }
            previousEnd = start + length
        }
        positions
    }
    OP_BITMASK -> {
        val start = reader.range(rowLength - 1)
        val span = reader.range(rowLength - start - 1) + 1
        val positions = ArrayList<Int>()
        for (offset in 0 until span) {
            if (reader.read(1) != 0) positions.add(start + offset)
        }
        if (positions.isEmpty()) throw MCOImageCodecException.Damaged
        positions
    }
    else -> throw MCOImageCodecException.Damaged
}

private fun MCOImageV3Codec.Decoder.compactValue(bits: Int, maximum: Int, base: Int, residual: Boolean): Int {
    if (!residual) return rowValue(bits, maximum)
    val code = reader.compact() + 1
    val delta = if ((code and 1) == 1) (code + 1) / 2 else -(code / 2)
    val value = base + delta
    if (value < 0 || value > maximum) throw MCOImageCodecException.Damaged
    return value
}

private const val SMALL_PALETTE_LIMIT = 64
private const val MEDIUM_PALETTE_LIMIT = 128
private const val LARGE_PALETTE_OFFSET = 385
private const val SMALL_COUNT_BITS = 6
private const val MEDIUM_COUNT_BITS = 8
private const val LARGE_COUNT_BITS = 7
private const val PALETTE_PREFIX_LIMIT = 4
private const val PALETTE_PREFIX_MID_END = 3
private const val PALETTE_PREFIX_MID_THRESHOLD = 2
private const val PALETTE_MID_OFFSET = 65
private const val PALETTE_HIGH_OFFSET = 129
private const val DESCRIPTOR_BITMAP = 0
private const val DESCRIPTOR_GAPS = 1
private const val DESCRIPTOR_RUNS = 2
private const val BANK_COUNT = 8
private const val BANK_INDEX_BITS = 3
private const val BANK_SHIFT = 6

internal fun MCOImageV3Codec.Decoder.readLocalPalette(): List<Int> {
    val size = MCOImagePalette.count(profile)
    val (count, descriptor) = readPaletteHeader(size)
    val refs =
        if (descriptor != null) {
            readPaletteDescriptor(descriptor, size)
        } else {
            if (count > size) throw MCOImageCodecException.Damaged
            List(count) { reader.read(MCOImagePalette.bits(profile)) }
        }
    if (refs.isEmpty() || refs.size > size || refs.toSet().size != refs.size) {
        throw MCOImageCodecException.Damaged
    }
    return refs.map { MCOImagePalette.refFromStored(it, profile) }
}

private fun MCOImageV3Codec.Decoder.readPaletteHeader(size: Int): Pair<Int, Int?> {
    if (size <= SMALL_PALETTE_LIMIT) {
        return if (reader.read(1) != 0) {
            0 to reader.read(2)
        } else {
            (reader.read(MCOImagePalette.bits(profile)) + 1) to null
        }
    }
    return when (reader.prefix(limit = PALETTE_PREFIX_LIMIT)) {
        0 -> (reader.read(SMALL_COUNT_BITS) + 1) to null
        1 -> (reader.read(SMALL_COUNT_BITS) + PALETTE_MID_OFFSET) to null
        2 -> (reader.read(MEDIUM_COUNT_BITS) + PALETTE_HIGH_OFFSET) to null
        PALETTE_PREFIX_MID_END -> (reader.read(LARGE_COUNT_BITS) + LARGE_PALETTE_OFFSET) to null
        else -> 0 to reader.read(2)
    }
}

private fun MCOImageV3Codec.Decoder.readPaletteLength(): Int {
    val size = MCOImagePalette.count(profile)
    if (size <= SMALL_PALETTE_LIMIT) return reader.read(MCOImagePalette.bits(profile)) + 1
    return when (reader.prefix(limit = PALETTE_PREFIX_MID_THRESHOLD)) {
        0 -> reader.read(SMALL_COUNT_BITS) + 1
        1 -> reader.read(SMALL_COUNT_BITS) + PALETTE_MID_OFFSET
        else -> {
            if (size <= MEDIUM_PALETTE_LIMIT) throw MCOImageCodecException.Damaged
            val count = reader.read(MCOImageBitReader.width(size - PALETTE_HIGH_OFFSET)) + PALETTE_HIGH_OFFSET
            if (count > size) throw MCOImageCodecException.Damaged
            count
        }
    }
}

private fun MCOImageV3Codec.Decoder.readPaletteDescriptor(descriptor: Int, size: Int): List<Int> {
    val refs = ArrayList<Int>()
    when (descriptor) {
        DESCRIPTOR_BITMAP -> {
            for (ref in 0 until size) {
                if (reader.read(1) != 0) refs.add(ref)
            }
        }
        DESCRIPTOR_GAPS -> {
            val count = readPaletteLength()
            refs.add(reader.read(MCOImagePalette.bits(profile)))
            while (refs.size < count) {
                refs.add(refs[refs.size - 1] + reader.compact() + 1)
            }
        }
        DESCRIPTOR_RUNS -> {
            val runs = reader.range(size - 1) + 1
            var previousEnd = -1
            repeat(runs) {
                val start = reader.read(MCOImagePalette.bits(profile))
                val length = reader.compact() + 1
                val end = start + length - 1
                if (start <= previousEnd || end >= size || refs.size + length > size) {
                    throw MCOImageCodecException.Damaged
                }
                for (ref in start..end) {
                    refs.add(ref)
                }
                previousEnd = end
            }
        }
        else -> {
            if (profile != MCOImagePalette.DYNAMIC_512_PROFILE) throw MCOImageCodecException.Damaged
            return if (reader.read(1) == 0) readBankBitmap() else readOrderedBanks()
        }
    }
    return refs
}

private fun MCOImageV3Codec.Decoder.readBankBitmap(): List<Int> {
    val bankMask = reader.read(BANK_COUNT)
    if (bankMask == 0) throw MCOImageCodecException.Damaged
    val refs = ArrayList<Int>()
    for (bank in 0 until BANK_COUNT) {
        if ((bankMask and (1 shl bank)) == 0) continue
        val before = refs.size
        for (offset in 0 until SMALL_PALETTE_LIMIT) {
            if (reader.read(1) != 0) refs.add((bank shl BANK_SHIFT) or offset)
        }
        if (refs.size <= before) throw MCOImageCodecException.Damaged
    }
    return refs
}

private fun MCOImageV3Codec.Decoder.readOrderedBanks(): List<Int> {
    val count = readPaletteLength()
    if (reader.read(1) == 0) {
        requireDamaged(count <= SMALL_PALETTE_LIMIT)
        val bank = reader.read(BANK_INDEX_BITS)
        return List(count) { (bank shl BANK_SHIFT) or reader.read(SMALL_COUNT_BITS) }
    }
    val mask = reader.read(BANK_COUNT)
    val banks = (0 until BANK_COUNT).filter { (mask and (1 shl it)) != 0 }
    requireDamaged(banks.size > 1 && count <= banks.size * SMALL_PALETTE_LIMIT)
    val used = HashSet<Int>()
    val refs = ArrayList<Int>(count)
    val bankBits = MCOImageBitReader.width(banks.size - 1)
    repeat(count) {
        val index = reader.read(bankBits)
        requireDamaged(index in banks.indices)
        used.add(index)
        refs.add((banks[index] shl BANK_SHIFT) or reader.read(SMALL_COUNT_BITS))
    }
    requireDamaged(used.size == banks.size)
    return refs
}
