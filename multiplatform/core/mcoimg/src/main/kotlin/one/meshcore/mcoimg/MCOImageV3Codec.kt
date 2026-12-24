package one.meshcore.mcoimg

import androidx.compose.runtime.Immutable

object MCOImageV3Codec {
    internal const val MAXIMUM_DIMENSION = 256
    internal const val SCAN_COUNT = 4
    internal const val MAXIMUM_BACKGROUND_CANDIDATES = 4
    internal const val SMALL_DIMENSION_LIMIT = 32
    internal const val MEDIUM_DIMENSION_LIMIT = 64
    internal const val DIMENSION_MODE_BITS = 2
    internal const val SQUARE_DIMENSION_BITS = 6
    internal const val SMALL_DIMENSION_BITS = 5
    internal const val EXTENDED_DIMENSION_BITS = 8
    internal const val BYTE_BITS = 8
    internal const val TRANSPARENT_FLAG = 0x80
    internal const val IMPLICIT_WHITE_FLAG = 0x40
    internal const val PROFILE_MASK = 0x0F
    internal const val SCAN_SHIFT = 4
    internal const val SCAN_MASK = 3
    internal const val CONTAINER_SHIFT = 5
    internal const val CONTEXT_MASK = 31
    private const val MINIMUM_HEADER_BYTES = 3
    private const val MODE_SQUARE = 0
    private const val MODE_SMALL_RECT = 1
    private const val MODE_MEDIUM_RECT = 2
    private const val SCAN_VERTICAL = 1
    private const val SCAN_SERPENTINE_H = 2
    private const val SCAN_SERPENTINE_V = 3

    internal enum class Container(val rawValue: Int) {
        BLOCK(0),
        COMPACT_BLOCK(1),
        BOUNDS_BLOCK(2),
        COMPACT_BOUNDS_BLOCK(3),
        REGIONS(4),
        COMPACT_REGIONS(5),
        SOLID(6),
        SOLID_RECTS(7),
        ;

        companion object {
            fun fromRaw(rawValue: Int): Container? = entries.firstOrNull { it.rawValue == rawValue }
        }
    }

    internal enum class Algorithm(val rawValue: Int) {
        RAW_GLOBAL(0),
        RAW_LOCAL(1),
        RLE(2),
        SPARSE(3),
        BI_COLOR(4),
        ROW_REPEAT(5),
        LZ(6),
        QUADTREE(7),
        BITPLANES(8),
        ADAPTIVE_BITPLANES(9),
        DIRECT_BITPLANES(10),
        COMPACT_ROW_DELTA(11),
        DIRECT_ROW_DELTA(12),
        ROW_DELTA(13),
        VAR_RLE(14),
        VAR_SPARSE(15),
        ;

        val isCompact: Boolean
            get() = this == RAW_GLOBAL || this == RAW_LOCAL || this == BI_COLOR

        val usesBackground: Boolean
            get() = this == SPARSE || this == VAR_SPARSE || this == BI_COLOR

        companion object {
            fun fromRaw(rawValue: Int): Algorithm? = entries.firstOrNull { it.rawValue == rawValue }
        }
    }

    internal data class Bounds(val x: Int, val y: Int, val width: Int, val height: Int)

    internal class Decoder(
        val reader: MCOImageBitReader,
        val width: Int,
        val height: Int,
        val profile: Int,
        val implicitWhite: Boolean,
    )

    fun decodeBody(body: ByteArray): MCOImageRaster = decode(body, hasNonce = true)

    fun decodeBodyWithoutPacketNonce(body: ByteArray): MCOImageRaster = decode(body, hasNonce = false)

    fun encode(image: MCOImageRaster, nonce: Int): ByteArray = MCOImageV3Encode.encode(image, nonce)

    private fun decode(body: ByteArray, hasNonce: Boolean): MCOImageRaster {
        val offset = if (hasNonce) 1 else 0
        if (body.size < offset + MINIMUM_HEADER_BYTES) throw MCOImageCodecException.Damaged
        val header = body[offset].toInt() and 0xFF
        val profile = header and PROFILE_MASK
        val scan = (header shr SCAN_SHIFT) and SCAN_MASK
        val implicitWhite = (header and IMPLICIT_WHITE_FLAG) != 0
        val reader = MCOImageBitReader(body, byteOffset = offset + 1)
        val (width, height) = readDimensions(reader)
        val containerByte = reader.read(BYTE_BITS)
        val container =
            Container.fromRaw(containerByte ushr CONTAINER_SHIFT)
                ?: throw MCOImageCodecException.Unsupported
        val context = containerByte and CONTEXT_MASK
        val isBlock = container.rawValue <= Container.COMPACT_BOUNDS_BLOCK.rawValue
        val algorithm =
            Algorithm.fromRaw(if (isBlock) context else 0)
                ?: throw MCOImageCodecException.Unsupported
        validateContainerHeader(container, algorithm, scan, implicitWhite)
        val decoder = Decoder(reader, width, height, profile, implicitWhite)
        val transparent = if ((header and TRANSPARENT_FLAG) != 0) decoder.color() else null
        val pixels = decoder.decodePixels(container, algorithm, scan, context)
        decoder.reader.finish()
        return MCOImageRaster(
            width = width,
            height = height,
            profile = profile,
            pixels = pixels,
            transparentColor = transparent,
        )
    }

    private fun validateContainerHeader(
        container: Container,
        algorithm: Algorithm,
        scan: Int,
        implicitWhite: Boolean,
    ) {
        val compactMismatch =
            (container == Container.BLOCK && algorithm.isCompact) ||
                (container == Container.COMPACT_BLOCK && !algorithm.isCompact)
        requireDamaged(!compactMismatch)
        val requiresHorizontal =
            container == Container.COMPACT_BLOCK ||
                container.rawValue >= Container.REGIONS.rawValue ||
                (container == Container.COMPACT_BOUNDS_BLOCK && algorithm.isCompact) ||
                algorithm == Algorithm.QUADTREE
        requireDamaged(!requiresHorizontal || scan == 0)
        val allowsImplicitWhite =
            container.rawValue >= Container.BOUNDS_BLOCK.rawValue || algorithm.usesBackground
        requireDamaged(!implicitWhite || allowsImplicitWhite)
    }

    private fun readDimensions(reader: MCOImageBitReader): Pair<Int, Int> = when (reader.read(DIMENSION_MODE_BITS)) {
        MODE_SQUARE -> {
            val side = reader.read(SQUARE_DIMENSION_BITS) + 1
            side to side
        }
        MODE_SMALL_RECT -> {
            val width = reader.read(SMALL_DIMENSION_BITS) + 1
            val height = reader.read(SMALL_DIMENSION_BITS) + 1
            if (width == height) throw MCOImageCodecException.Damaged
            width to height
        }
        MODE_MEDIUM_RECT -> {
            val width = reader.read(SQUARE_DIMENSION_BITS) + 1
            val height = reader.read(SQUARE_DIMENSION_BITS) + 1
            if (width == height ||
                (width <= SMALL_DIMENSION_LIMIT && height <= SMALL_DIMENSION_LIMIT)
            ) {
                throw MCOImageCodecException.Damaged
            }
            width to height
        }
        else -> {
            val rectangle = reader.read(1) != 0
            val width = reader.read(EXTENDED_DIMENSION_BITS) + 1
            val height = if (rectangle) reader.read(EXTENDED_DIMENSION_BITS) + 1 else width
            val valid =
                if (rectangle) {
                    width != height &&
                        (width > MEDIUM_DIMENSION_LIMIT || height > MEDIUM_DIMENSION_LIMIT)
                } else {
                    width > MEDIUM_DIMENSION_LIMIT
                }
            if (!valid) throw MCOImageCodecException.Damaged
            width to height
        }
    }

    internal fun scanIndexes(width: Int, height: Int, scan: Int): List<Int> {
        if (scan == 0) return (0 until (width * height)).toList()
        val indexes = ArrayList<Int>(width * height)
        val vertical = scan == SCAN_VERTICAL || scan == SCAN_SERPENTINE_V
        val outer = if (vertical) width else height
        val inner = if (vertical) height else width
        for (major in 0 until outer) {
            for (minor in 0 until inner) {
                val reverse = scan >= SCAN_SERPENTINE_H && (major % 2 != 0)
                val coordinate = if (reverse) inner - minor - 1 else minor
                indexes.add(if (vertical) coordinate * width + major else major * width + coordinate)
            }
        }
        return indexes
    }

    internal fun fromScan(linear: List<Int>, width: Int, height: Int, scan: Int): List<Int> {
        if (scan == 0) return linear
        val result = MutableList(linear.size) { 0 }
        scanIndexes(width, height, scan).forEachIndexed { position, index ->
            result[index] = linear[position]
        }
        return result
    }
}

private const val ADAPTIVE_MODE_BITS = 2
private const val SHORT_RUN_MAX = 3
private const val LONG_RUN_MIN = 4
private const val BITPLANE_MODE_FILL = 1
private const val BITPLANE_MODE_SPARSE_ONE = 2
private const val BITPLANE_MODE_FILL_AND_ZERO = 3

internal fun MCOImageV3Codec.Decoder.decodeBitplanes(count: Int, palette: List<Int>, adaptive: Boolean): List<Int> {
    val pixels = MutableList(count) { 0 }
    for (bit in 0 until MCOImageBitReader.width(palette.size - 1)) {
        if (reader.read(1) == 0) {
            for (index in 0 until count) {
                pixels[index] = pixels[index] or (reader.read(1) shl bit)
            }
        } else if (!adaptive) {
            decodeBitplaneRuns(pixels, bit, short = false)
        } else {
            val prefix = reader.prefix(limit = 2)
            if (prefix < 2) {
                decodeBitplaneRuns(pixels, bit, short = prefix == 1)
                continue
            }
            val mode = reader.read(ADAPTIVE_MODE_BITS)
            if (mode == BITPLANE_MODE_FILL || mode == BITPLANE_MODE_FILL_AND_ZERO) {
                for (index in 0 until count) {
                    pixels[index] = pixels[index] or (1 shl bit)
                }
            }
            if (mode == BITPLANE_MODE_SPARSE_ONE || mode == BITPLANE_MODE_FILL_AND_ZERO) {
                decodeSparseBitplane(pixels, bit, value = mode == BITPLANE_MODE_SPARSE_ONE)
            }
        }
    }
    return mapLocal(pixels, palette)
}

private fun MCOImageV3Codec.Decoder.decodeBitplaneRuns(pixels: MutableList<Int>, bit: Int, short: Boolean) {
    var value = reader.read(1)
    var position = 0
    while (position < pixels.size) {
        val remaining = pixels.size - position
        val length = if (short) readShortRun(remaining) else reader.range(remaining - 1) + 1
        if (value != 0) {
            for (offset in 0 until length) {
                pixels[position + offset] = pixels[position + offset] or (1 shl bit)
            }
        }
        position += length
        value = value xor 1
    }
}

private fun MCOImageV3Codec.Decoder.readShortRun(remaining: Int): Int {
    for (length in 1..SHORT_RUN_MAX) {
        if (remaining < length) throw MCOImageCodecException.Damaged
        if (reader.read(1) == 0) return length
    }
    if (remaining < LONG_RUN_MIN) throw MCOImageCodecException.Damaged
    return reader.range(remaining - LONG_RUN_MIN) + LONG_RUN_MIN
}

private fun MCOImageV3Codec.Decoder.decodeSparseBitplane(pixels: MutableList<Int>, bit: Int, value: Boolean) {
    val count = reader.range(pixels.size - 1) + 1
    var previous = -1
    val mask = 1 shl bit
    for (index in 0 until count) {
        val maximumGap = pixels.size - previous - (count - index - 1) - 2
        val position = previous + reader.range(maximumGap) + 1
        pixels[position] = if (value) pixels[position] or mask else pixels[position] and mask.inv()
        previous = position
    }
}

private const val BITS_PER_BYTE = 8
private const val VAR_UINT_BYTES = 5
private const val VAR_UINT_PAYLOAD_BITS = 7
private const val VAR_UINT_PAYLOAD_MASK = 0x7F
private const val VAR_UINT_CONTINUATION = 0x80
private const val MAX_READ_BITS = 30
private const val COMPACT_TWO_BITS = 2
private const val COMPACT_FOUR_BITS = 4
private const val COMPACT_FOUR_OFFSET = 4
private const val COMPACT_EIGHT_OFFSET = 20
private const val COMPACT_VARINT_MIN = 275

internal class MCOImageV4BitReader(data: ByteArray) {
    private val bytes = data.copyOf()
    var offset: Int = 0
        private set

    val remaining: Int
        get() = bytes.size * BITS_PER_BYTE - offset

    fun read(bits: Int): Int {
        if (bits < 0 || bits > MAX_READ_BITS || bits > remaining) {
            throw MCOImageCodecException.Damaged
        }
        var value = 0
        for (shift in 0 until bits) {
            val byte = bytes[offset / BITS_PER_BYTE].toInt() and 0xFF
            val bit = (byte ushr (offset % BITS_PER_BYTE)) and 1
            value = value or (bit shl shift)
            offset += 1
        }
        return value
    }

    fun bit(): Boolean = read(1) != 0

    fun signed(bits: Int): Int {
        val value = read(bits)
        return if ((value and 1) == 0) value ushr 1 else -(value ushr 1) - 1
    }

    fun compact(): Int {
        if (!bit()) return read(COMPACT_TWO_BITS)
        if (!bit()) return read(COMPACT_FOUR_BITS) + COMPACT_FOUR_OFFSET
        if (!bit()) return read(BITS_PER_BYTE) + COMPACT_EIGHT_OFFSET
        val value = varUInt()
        if (value <= COMPACT_VARINT_MIN) throw MCOImageCodecException.Damaged
        return value
    }

    fun varUInt(): Int {
        var value = 0
        for (index in 0 until VAR_UINT_BYTES) {
            val byte = read(BITS_PER_BYTE)
            val payload = byte and VAR_UINT_PAYLOAD_MASK
            value = value or (payload shl (index * VAR_UINT_PAYLOAD_BITS))
            if ((byte and VAR_UINT_CONTINUATION) == 0) {
                if (index > 0 && payload == 0) throw MCOImageCodecException.Damaged
                return value
            }
        }
        throw MCOImageCodecException.Damaged
    }

    fun data(count: Int): ByteArray {
        if (count < 0 || count > remaining / BITS_PER_BYTE) {
            throw MCOImageCodecException.Damaged
        }
        return ByteArray(count) { read(BITS_PER_BYTE).toByte() }
    }

    fun finishByte() {
        val remainder = offset % BITS_PER_BYTE
        if (remainder != 0 && read(BITS_PER_BYTE - remainder) != 0) {
            throw MCOImageCodecException.Damaged
        }
    }
}

object MCOImageV4Codec {
    fun decodeBody(body: ByteArray): MCOImageV4Document {
        if (body.isEmpty()) throw MCOImageCodecException.Damaged
        val parser = MCOImageV4Parser(body.copyOfRange(1, body.size))
        return parser.decode()
    }

    fun wrappingV3Body(body: ByteArray): ByteArray = MCOImageV4CodecRaster.wrappingV3Body(body)
}

private const val MIXED_MODE = 1
private const val RASTER_EXTENSION = 14
private const val HEADER_BITS = 4
private const val BYTE_MASK = 0xFF

internal object MCOImageV4CodecRaster {
    fun wrappingV3Body(body: ByteArray): ByteArray {
        val image = MCOImageV3Codec.decodeBody(body)
        val writer = MCOImageBitWriter()
        writer.write(MIXED_MODE, MCOImageV4Parser.Field.MODE_BITS)
        writer.write(image.profile, MCOImageV4Parser.Field.PROFILE_BITS)
        writeRasterDimensions(image.width, image.height, writer)
        writer.write(if (image.transparentColor == null) 0 else 1, 1)
        if (image.transparentColor != null) writer.write(0, 1)
        writer.write(MCOImageV4Parser.Opcode.EXTENDED.rawValue, MCOImageV4Parser.Field.OPCODE_BITS)
        writer.write(RASTER_EXTENSION, MCOImageV4Parser.Field.OPCODE_BITS)
        for (size in listOf(image.width, image.height)) {
            val margin =
                minOf(
                    MCOImageV4Parser.Field.MAXIMUM_OVERSCAN,
                    maxOf(
                        1,
                        (size + MCOImageV4Parser.Field.OVERSCAN_DIVISOR - 1) /
                            MCOImageV4Parser.Field.OVERSCAN_DIVISOR,
                    ),
                )
            writer.write(margin, MCOImageV4Parser.bits(size + 2 * margin - 1))
        }
        writer.write((body[1].toInt() and BYTE_MASK) ushr HEADER_BITS, HEADER_BITS)
        writer.compact(body.size - 2)
        for (index in 2 until body.size) {
            writer.write(body[index].toInt() and BYTE_MASK, MCOImageV4Parser.Field.BYTE_BITS)
        }
        writer.write(MCOImageV4Parser.Opcode.END.rawValue, MCOImageV4Parser.Field.OPCODE_BITS)
        val payload = writer.data
        val result = ByteArray(1 + payload.size)
        result[0] = body[0]
        payload.copyInto(result, destinationOffset = 1)
        return result
    }

    private fun writeRasterDimensions(width: Int, height: Int, writer: MCOImageBitWriter) {
        when {
            width == height && width <= MCOImageV4Parser.Field.MEDIUM_DIMENSION_MAXIMUM -> {
                writer.write(MCOImageV4Parser.Field.MODE_SQUARE, MCOImageV4Parser.Field.MODE_BITS)
                writer.write(width - 1, MCOImageV4Parser.Field.MEDIUM_DIMENSION_BITS)
            }
            maxOf(width, height) <= MCOImageV4Parser.Field.SMALL_DIMENSION_MAXIMUM -> {
                writer.write(MCOImageV4Parser.Field.MODE_SMALL_RECT, MCOImageV4Parser.Field.MODE_BITS)
                writer.write(width - 1, MCOImageV4Parser.Field.SMALL_DIMENSION_BITS)
                writer.write(height - 1, MCOImageV4Parser.Field.SMALL_DIMENSION_BITS)
            }
            maxOf(width, height) <= MCOImageV4Parser.Field.MEDIUM_DIMENSION_MAXIMUM -> {
                writer.write(MCOImageV4Parser.Field.MODE_MEDIUM_RECT, MCOImageV4Parser.Field.MODE_BITS)
                writer.write(width - 1, MCOImageV4Parser.Field.MEDIUM_DIMENSION_BITS)
                writer.write(height - 1, MCOImageV4Parser.Field.MEDIUM_DIMENSION_BITS)
            }
            else -> {
                writer.write(MCOImageV4Parser.Field.MODE_MEDIUM_RECT + 1, MCOImageV4Parser.Field.MODE_BITS)
                writer.write(if (width == height) 0 else 1, 1)
                writer.write(width - 1, MCOImageV4Parser.Field.BYTE_BITS)
                if (width != height) writer.write(height - 1, MCOImageV4Parser.Field.BYTE_BITS)
            }
        }
    }
}

@Immutable
data class MCOImageV4Document(
    val width: Int,
    val height: Int,
    val profile: Int,
    val backgroundColor: Int?,
    val figures: List<MCOImageFigure>,
    val targetName: String?,
    val replyTimestamp: Long?,
)

private const val GRAYSCALE_16_PROFILE = 6
private const val GRAYSCALE_32_PROFILE = 7
private const val GRAYSCALE_8_PROFILE = 8
private const val SCAN_VERTICAL = 1
private const val SCAN_SERPENTINE_V = 3
private const val MINIMUM_LZ_MATCH = 3

internal fun MCOImageV3Codec.Decoder.decodeBlock(
    width: Int,
    height: Int,
    algorithm: MCOImageV3Codec.Algorithm,
    scan: Int,
    inheritedBackground: Int? = null,
    sharedPalette: List<Int>? = null,
): List<Int> {
    val count = width * height
    val rowLength = if (scan == SCAN_VERTICAL || scan == SCAN_SERPENTINE_V) height else width
    val forbidsShared =
        algorithm == MCOImageV3Codec.Algorithm.RAW_GLOBAL ||
            algorithm == MCOImageV3Codec.Algorithm.DIRECT_BITPLANES ||
            algorithm == MCOImageV3Codec.Algorithm.DIRECT_ROW_DELTA
    requireDamaged(sharedPalette == null || !forbidsShared)
    if (algorithm == MCOImageV3Codec.Algorithm.RAW_GLOBAL) return List(count) { color() }
    if (algorithm == MCOImageV3Codec.Algorithm.BI_COLOR) {
        return decodeBiColor(count, inheritedBackground, sharedPalette)
    }
    if (algorithm == MCOImageV3Codec.Algorithm.DIRECT_BITPLANES ||
        algorithm == MCOImageV3Codec.Algorithm.DIRECT_ROW_DELTA
    ) {
        return decodeDirectBlock(count, rowLength, algorithm)
    }
    val bg =
        if (algorithm == MCOImageV3Codec.Algorithm.SPARSE ||
            algorithm == MCOImageV3Codec.Algorithm.VAR_SPARSE
        ) {
            inheritedBackground ?: background()
        } else {
            null
        }
    val palette = sharedPalette ?: readLocalPalette()
    return decodePalettedBlock(count, rowLength, width, height, scan, algorithm, palette, bg, sharedPalette != null)
}

private fun MCOImageV3Codec.Decoder.decodeBiColor(
    count: Int,
    inheritedBackground: Int?,
    sharedPalette: List<Int>?,
): List<Int> {
    val bg = inheritedBackground ?: background()
    val foreground =
        if (sharedPalette != null) {
            val index = reader.read(MCOImageBitReader.width(sharedPalette.size - 1))
            if (index !in sharedPalette.indices || sharedPalette[index] == bg) {
                throw MCOImageCodecException.Damaged
            }
            sharedPalette[index]
        } else {
            color()
        }
    return List(count) { if (reader.read(1) != 0) foreground else bg }
}

private fun MCOImageV3Codec.Decoder.decodeDirectBlock(
    count: Int,
    rowLength: Int,
    algorithm: MCOImageV3Codec.Algorithm,
): List<Int> {
    val grayscale =
        profile == GRAYSCALE_16_PROFILE ||
            profile == GRAYSCALE_32_PROFILE ||
            profile == GRAYSCALE_8_PROFILE
    if (!grayscale && profile < MCOImagePalette.FIRST_DYNAMIC_PROFILE) {
        throw MCOImageCodecException.Damaged
    }
    val palette = MCOImagePalette.profileReferences(profile).toList()
    if (algorithm == MCOImageV3Codec.Algorithm.DIRECT_BITPLANES) {
        return decodeBitplanes(count, palette, adaptive = true)
    }
    val indexes =
        decodeCompactRows(
            count = count,
            rowLength = rowLength,
            valueBits = MCOImagePalette.bits(profile),
            maximum = palette.size - 1,
            residuals = grayscale,
        )
    return mapLocal(indexes, palette)
}

private fun MCOImageV3Codec.Decoder.decodePalettedBlock(
    count: Int,
    rowLength: Int,
    width: Int,
    height: Int,
    scan: Int,
    algorithm: MCOImageV3Codec.Algorithm,
    palette: List<Int>,
    bg: Int?,
    usesSharedPalette: Boolean,
): List<Int> {
    val bits = MCOImageBitReader.width(palette.size - 1)
    return when (algorithm) {
        MCOImageV3Codec.Algorithm.RAW_LOCAL -> mapLocal(List(count) { reader.read(bits) }, palette)
        MCOImageV3Codec.Algorithm.RLE,
        MCOImageV3Codec.Algorithm.VAR_RLE,
        -> decodeRle(count, palette, variable = algorithm == MCOImageV3Codec.Algorithm.VAR_RLE)
        MCOImageV3Codec.Algorithm.SPARSE,
        MCOImageV3Codec.Algorithm.VAR_SPARSE,
        -> decodeSparseBlock(count, palette, bg, usesSharedPalette, algorithm == MCOImageV3Codec.Algorithm.VAR_SPARSE)
        MCOImageV3Codec.Algorithm.LZ -> decodeLz(count, palette)
        MCOImageV3Codec.Algorithm.QUADTREE -> decodeQuadtreeBlock(count, width, height, scan, palette)
        MCOImageV3Codec.Algorithm.BITPLANES,
        MCOImageV3Codec.Algorithm.ADAPTIVE_BITPLANES,
        -> decodeBitplanes(count, palette, adaptive = algorithm == MCOImageV3Codec.Algorithm.ADAPTIVE_BITPLANES)
        MCOImageV3Codec.Algorithm.ROW_REPEAT -> mapLocal(decodeRepeatRows(count, rowLength, bits), palette)
        MCOImageV3Codec.Algorithm.ROW_DELTA ->
            mapLocal(decodeLegacyRows(count, rowLength, bits, palette.size - 1), palette)
        MCOImageV3Codec.Algorithm.COMPACT_ROW_DELTA ->
            mapLocal(decodeCompactRows(count, rowLength, bits, palette.size - 1, residuals = false), palette)
        else -> throw MCOImageCodecException.Damaged
    }
}

private fun MCOImageV3Codec.Decoder.decodeSparseBlock(
    count: Int,
    palette: List<Int>,
    bg: Int?,
    usesSharedPalette: Boolean,
    variable: Boolean,
): List<Int> {
    val requiredBg = bg ?: throw MCOImageCodecException.Damaged
    requireDamaged(usesSharedPalette || !palette.contains(requiredBg))
    return decodeSparse(count, palette, requiredBg, variable = variable)
}

private fun MCOImageV3Codec.Decoder.decodeQuadtreeBlock(
    count: Int,
    width: Int,
    height: Int,
    scan: Int,
    palette: List<Int>,
): List<Int> {
    requireDamaged(scan == 0)
    val pixels = MutableList(count) { palette[0] }
    decodeQuadtree(pixels, width, MCOImageV3Codec.Bounds(0, 0, width, height), palette)
    return pixels
}

internal fun mapLocal(indexes: List<Int>, palette: List<Int>): List<Int> = indexes.map { index ->
    if (index !in palette.indices) throw MCOImageCodecException.Damaged
    palette[index]
}

private fun MCOImageV3Codec.Decoder.decodeRle(count: Int, palette: List<Int>, variable: Boolean): List<Int> {
    val bits = MCOImageBitReader.width(palette.size - 1)
    val result = ArrayList<Int>(count)
    while (result.size < count) {
        val index = reader.read(bits)
        val remaining = count - result.size
        val length = if (variable) reader.varUint() else reader.bounded(remaining - 1) + 1
        if (index !in palette.indices || length <= 0 || length > remaining) {
            throw MCOImageCodecException.Damaged
        }
        val color = palette[index]
        repeat(length) { result.add(color) }
    }
    return result
}

private fun MCOImageV3Codec.Decoder.decodeSparse(
    count: Int,
    palette: List<Int>,
    background: Int,
    variable: Boolean,
): List<Int> {
    val bits = MCOImageBitReader.width(palette.size - 1)
    val segments = if (variable) reader.varUint() else reader.bounded(count - 1) + 1
    requireDamaged(segments in 1..count)
    val result = MutableList(count) { background }
    var position = 0
    repeat(segments) {
        requireDamaged(position < count)
        val skip = if (variable) reader.varUint() else reader.bounded(count - position - 1)
        position += skip
        requireDamaged(position < count)
        val index = reader.read(bits)
        val length = if (variable) reader.varUint() else reader.bounded(count - position - 1) + 1
        val validRun =
            index in palette.indices &&
                palette[index] != background &&
                length > 0 &&
                length <= count - position
        requireDamaged(validRun)
        val color = palette[index]
        for (offset in 0 until length) {
            result[position + offset] = color
        }
        position += length
    }
    return result
}

private fun MCOImageV3Codec.Decoder.decodeLz(count: Int, palette: List<Int>): List<Int> {
    val bits = MCOImageBitReader.width(palette.size - 1)
    val result = ArrayList<Int>(count)
    while (result.size < count) {
        if (reader.read(1) != 0) {
            val remaining = count - result.size
            if (result.isEmpty() || remaining < MINIMUM_LZ_MATCH) throw MCOImageCodecException.Damaged
            val distance = reader.range(result.size - 1) + 1
            val length = reader.range(remaining - MINIMUM_LZ_MATCH) + MINIMUM_LZ_MATCH
            repeat(length) {
                result.add(result[result.size - distance])
            }
        } else {
            val length = reader.range(count - result.size - 1) + 1
            repeat(length) {
                val index = reader.read(bits)
                if (index !in palette.indices) throw MCOImageCodecException.Damaged
                result.add(palette[index])
            }
        }
    }
    return result
}

private fun MCOImageV3Codec.Decoder.decodeQuadtree(
    pixels: MutableList<Int>,
    stride: Int,
    bounds: MCOImageV3Codec.Bounds,
    palette: List<Int>,
) {
    if (reader.read(1) != 0) {
        val index = reader.read(MCOImageBitReader.width(palette.size - 1))
        if (index !in palette.indices) throw MCOImageCodecException.Damaged
        val color = palette[index]
        for (row in 0 until bounds.height) {
            for (column in 0 until bounds.width) {
                pixels[(bounds.y + row) * stride + bounds.x + column] = color
            }
        }
        return
    }
    if (bounds.width <= 1 && bounds.height <= 1) throw MCOImageCodecException.Damaged
    val widths = if (bounds.width == 1) listOf(1) else listOf(bounds.width / 2, bounds.width - bounds.width / 2)
    val heights = if (bounds.height == 1) listOf(1) else listOf(bounds.height / 2, bounds.height - bounds.height / 2)
    var y = bounds.y
    for (h in heights) {
        var x = bounds.x
        for (w in widths) {
            decodeQuadtree(pixels, stride, MCOImageV3Codec.Bounds(x, y, w, h), palette)
            x += w
        }
        y += h
    }
}

private const val ALGORITHM_BITS = 5
private const val SCAN_BITS = 2
private const val GEOMETRY_FULL_BITS = 8

internal fun MCOImageV3Codec.Decoder.color(): Int = MCOImagePalette.refFromStored(
    reader.read(MCOImagePalette.bits(profile)),
    profile = profile,
)

internal fun MCOImageV3Codec.Decoder.background(): Int = if (implicitWhite) MCOImagePalette.WHITE else color()

internal fun MCOImageV3Codec.Decoder.decodePixels(
    container: MCOImageV3Codec.Container,
    algorithm: MCOImageV3Codec.Algorithm,
    scan: Int,
    context: Int,
): List<Int> = when (container) {
    MCOImageV3Codec.Container.BLOCK,
    MCOImageV3Codec.Container.COMPACT_BLOCK,
    ->
        MCOImageV3Codec.fromScan(
            decodeBlock(width, height, algorithm, scan),
            width = width,
            height = height,
            scan = scan,
        )
    MCOImageV3Codec.Container.BOUNDS_BLOCK,
    MCOImageV3Codec.Container.COMPACT_BOUNDS_BLOCK,
    -> decodeBoundsBlock(container, algorithm, scan)
    MCOImageV3Codec.Container.REGIONS,
    MCOImageV3Codec.Container.COMPACT_REGIONS,
    -> decodeRegions(count = context + 1, compact = container == MCOImageV3Codec.Container.COMPACT_REGIONS)
    MCOImageV3Codec.Container.SOLID -> decodeSolid(context)
    MCOImageV3Codec.Container.SOLID_RECTS -> decodeSolidRects(context)
}

private fun MCOImageV3Codec.Decoder.decodeBoundsBlock(
    container: MCOImageV3Codec.Container,
    algorithm: MCOImageV3Codec.Algorithm,
    scan: Int,
): List<Int> {
    val bg = background()
    val bounds = readGeometry(compact = container == MCOImageV3Codec.Container.COMPACT_BOUNDS_BLOCK)
    val linear = decodeBlock(bounds.width, bounds.height, algorithm, scan, inheritedBackground = bg)
    val result = MutableList(width * height) { bg }
    place(linear, bounds, scan, result)
    return result
}

private fun MCOImageV3Codec.Decoder.decodeSolid(context: Int): List<Int> {
    if (implicitWhite) {
        requireDamaged(context == 0)
        return List(width * height) { MCOImagePalette.WHITE }
    }
    val bits = MCOImagePalette.bits(profile)
    val lowBits = minOf(bits, MCOImageV3Codec.CONTAINER_SHIFT)
    if (context >= (1 shl lowBits)) throw MCOImageCodecException.Damaged
    val stored = context or (reader.read(bits - lowBits) shl lowBits)
    val ref = MCOImagePalette.refFromStored(stored, profile = profile)
    return List(width * height) { ref }
}

private fun MCOImageV3Codec.Decoder.decodeSolidRects(context: Int): List<Int> {
    val bg = background()
    val palette = readLocalPalette()
    val bits = MCOImageBitReader.width(palette.size - 1)
    val count = context + (reader.read(1) shl MCOImageV3Codec.CONTAINER_SHIFT) + 1
    val result = MutableList(width * height) { bg }
    repeat(count) {
        val bounds = readGeometry(compact = true)
        val index = reader.read(bits)
        if (index !in palette.indices) throw MCOImageCodecException.Damaged
        val rectPixels = List(bounds.width * bounds.height) { palette[index] }
        place(rectPixels, bounds, scan = 0, result = result)
    }
    return result
}

private fun MCOImageV3Codec.Decoder.decodeRegions(count: Int, compact: Boolean): List<Int> {
    val bg = background()
    val common = compact && reader.read(1) != 0
    val delta = compact && reader.read(1) != 0
    val shared = compact && reader.read(1) != 0
    var commonAlgorithm = MCOImageV3Codec.Algorithm.RAW_GLOBAL
    var commonScan = 0
    var hybrid = false
    if (common) {
        val algorithmId = reader.read(ALGORITHM_BITS)
        hybrid = algorithmId == MCOImageV3Codec.CONTEXT_MASK
        commonAlgorithm = readAlgorithm(if (hybrid) reader.read(ALGORITHM_BITS) else algorithmId)
        commonScan = if (commonAlgorithm.isCompact) 0 else reader.read(SCAN_BITS)
    }
    val sharedPalette = if (shared) readLocalPalette() else null
    val result = MutableList(width * height) { bg }
    var previous: MCOImageV3Codec.Bounds? = null
    repeat(count) {
        val bounds =
            if (delta && previous != null) readDeltaGeometry(previous) else readGeometry(compact)
        previous = bounds
        val individual = if (hybrid) reader.read(1) != 0 else !common
        val algorithm = if (individual) readAlgorithm(reader.read(ALGORITHM_BITS)) else commonAlgorithm
        val scan =
            when {
                !individual -> commonScan
                algorithm.isCompact -> 0
                else -> reader.read(SCAN_BITS)
            }
        val linear =
            decodeBlock(
                width = bounds.width,
                height = bounds.height,
                algorithm = algorithm,
                scan = scan,
                inheritedBackground = bg,
                sharedPalette = sharedPalette,
            )
        place(linear, bounds, scan, result)
    }
    return result
}

private fun readAlgorithm(value: Int): MCOImageV3Codec.Algorithm =
    MCOImageV3Codec.Algorithm.fromRaw(value) ?: throw MCOImageCodecException.Unsupported

internal fun MCOImageV3Codec.Decoder.readGeometry(compact: Boolean): MCOImageV3Codec.Bounds {
    val x = reader.read(if (compact) MCOImageBitReader.width(width - 1) else GEOMETRY_FULL_BITS)
    val y = reader.read(if (compact) MCOImageBitReader.width(height - 1) else GEOMETRY_FULL_BITS)
    if (x >= width || y >= height) throw MCOImageCodecException.Damaged
    val rectWidth = reader.read(if (compact) MCOImageBitReader.width(width - x - 1) else GEOMETRY_FULL_BITS) + 1
    val rectHeight = reader.read(if (compact) MCOImageBitReader.width(height - y - 1) else GEOMETRY_FULL_BITS) + 1
    if (x + rectWidth > width || y + rectHeight > height) throw MCOImageCodecException.Damaged
    return MCOImageV3Codec.Bounds(x = x, y = y, width = rectWidth, height = rectHeight)
}

private fun MCOImageV3Codec.Decoder.readDeltaGeometry(previous: MCOImageV3Codec.Bounds): MCOImageV3Codec.Bounds {
    val bounds =
        MCOImageV3Codec.Bounds(
            x = previous.x + reader.signed(),
            y = previous.y + reader.signed(),
            width = previous.width + reader.signed(),
            height = previous.height + reader.signed(),
        )
    val validOrigin = bounds.x >= 0 && bounds.y >= 0
    val validSize = bounds.width > 0 && bounds.height > 0
    val withinCanvas = bounds.x + bounds.width <= width && bounds.y + bounds.height <= height
    requireDamaged(validOrigin && validSize && withinCanvas)
    return bounds
}

private fun MCOImageV3Codec.Decoder.place(
    linear: List<Int>,
    bounds: MCOImageV3Codec.Bounds,
    scan: Int,
    result: MutableList<Int>,
) {
    val pixels = MCOImageV3Codec.fromScan(linear, width = bounds.width, height = bounds.height, scan = scan)
    for (row in 0 until bounds.height) {
        for (column in 0 until bounds.width) {
            result[(bounds.y + row) * width + bounds.x + column] = pixels[row * bounds.width + column]
        }
    }
}
