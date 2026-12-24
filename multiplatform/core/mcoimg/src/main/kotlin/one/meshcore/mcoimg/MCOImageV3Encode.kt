package one.meshcore.mcoimg

import uniffi.mc1_ffi.encodeBase91

private const val SMALL_PALETTE_LIMIT = 64
private const val MEDIUM_PALETTE_LIMIT = 128
private const val LARGE_PALETTE_LIMIT = 384
private const val MODE_SQUARE = 0
private const val MODE_SMALL_RECT = 1
private const val MODE_MEDIUM_RECT = 2
private const val MODE_EXTENDED = 3
private const val PALETTE_MID_TAG = 1
private const val PALETTE_HIGH_TAG = 3
private const val PALETTE_LARGE_TAG = 7
private const val PALETTE_LARGE_TAG_BITS = 4
private const val PALETTE_HIGH_TAG_BITS = 3
private const val SMALL_COUNT_BITS = 6
private const val MEDIUM_COUNT_BITS = 8
private const val LARGE_COUNT_BITS = 7
private const val PALETTE_MID_OFFSET = 65
private const val PALETTE_HIGH_OFFSET = 129
private const val PALETTE_LARGE_OFFSET = 385
private const val SCAN_VERTICAL = 1
private const val SCAN_SERPENTINE_V = 3
private const val BYTE_MASK = 0xFF

internal object MCOImageV3Encode {
    fun encode(image: MCOImageRaster, nonce: Int): ByteArray {
        validateImage(image)
        val palette = image.pixels.toSet().sorted()
        if (palette.size == 1) {
            return encodeSolid(image, nonce, palette[0])
        }
        val candidates = ArrayList<ByteArray>()
        val fullBounds = MCOImageV3Codec.Bounds(0, 0, image.width, image.height)
        addBlockCandidates(image, nonce, image.pixels, fullBounds, background = null, candidates = candidates)
        val counts = image.pixels.groupingBy { it }.eachCount()
        val backgrounds =
            palette.sortedByDescending { counts[it] ?: 0 }
                .take(MCOImageV3Codec.MAXIMUM_BACKGROUND_CANDIDATES)
        for (background in backgrounds) {
            addSparseCandidates(image, nonce, background, candidates)
            addCroppedCandidates(image, nonce, background, candidates)
        }
        return candidates.minWithOrNull { first, second ->
            if (first.size != second.size) {
                first.size.compareTo(second.size)
            } else {
                encodeBase91(first).encodeToByteArray().size.compareTo(
                    encodeBase91(second).encodeToByteArray().size,
                )
            }
        } ?: throw MCOImageCodecException.Damaged
    }

    private fun validateImage(image: MCOImageRaster) {
        val validDimensions =
            image.width in 1..MCOImageV3Codec.MAXIMUM_DIMENSION &&
                image.height in 1..MCOImageV3Codec.MAXIMUM_DIMENSION &&
                image.profile in 0 until MCOImagePalette.PROFILE_COUNT &&
                image.pixels.size == image.width * image.height
        if (!validDimensions) throw MCOImageCodecException.Damaged
        for (pixel in image.pixels) {
            MCOImagePalette.storedFromRef(pixel, image.profile)
        }
        image.transparentColor?.let { MCOImagePalette.storedFromRef(it, image.profile) }
    }

    private fun encodeSolid(image: MCOImageRaster, nonce: Int, colorRef: Int): ByteArray {
        val color = MCOImagePalette.storedFromRef(colorRef, image.profile)
        val implicit = colorRef == MCOImagePalette.WHITE
        val writer =
            preamble(
                image = image,
                nonce = nonce,
                scan = 0,
                implicit = implicit,
                container = MCOImageV3Codec.Container.SOLID,
                context = if (implicit) 0 else color and MCOImageV3Codec.CONTEXT_MASK,
            )
        if (!implicit) {
            val remainingBits = maxOf(0, MCOImagePalette.bits(image.profile) - MCOImageV3Codec.CONTAINER_SHIFT)
            writer.write(color ushr MCOImageV3Codec.CONTAINER_SHIFT, remainingBits)
        }
        return writer.data
    }

    private fun addSparseCandidates(
        image: MCOImageRaster,
        nonce: Int,
        background: Int,
        candidates: MutableList<ByteArray>,
    ) {
        val implicit = background == MCOImagePalette.WHITE
        for (scan in 0 until MCOImageV3Codec.SCAN_COUNT) {
            val linear = MCOImageV3Codec.scanIndexes(image.width, image.height, scan).map { image.pixels[it] }
            val writer =
                preamble(
                    image = image,
                    nonce = nonce,
                    scan = scan,
                    implicit = implicit,
                    container = MCOImageV3Codec.Container.BLOCK,
                    context = MCOImageV3Codec.Algorithm.SPARSE.rawValue,
                )
            if (!implicit) writeColor(background, image.profile, writer)
            writeSparse(linear, background, image.profile, writer)
            candidates.add(writer.data)
        }
    }

    private fun addCroppedCandidates(
        image: MCOImageRaster,
        nonce: Int,
        background: Int,
        candidates: MutableList<ByteArray>,
    ) {
        var minX = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var minY = Int.MAX_VALUE
        var maxY = Int.MIN_VALUE
        image.pixels.forEachIndexed { index, pixel ->
            if (pixel != background) {
                val x = index % image.width
                val y = index / image.width
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        if (minX > maxX) return
        val bounds = MCOImageV3Codec.Bounds(minX, minY, maxX - minX + 1, maxY - minY + 1)
        if (bounds.width * bounds.height == image.pixels.size) return
        val cropped = ArrayList<Int>(bounds.width * bounds.height)
        for (y in minY..maxY) {
            val rowStart = y * image.width
            for (x in minX..maxX) {
                cropped.add(image.pixels[rowStart + x])
            }
        }
        addBlockCandidates(image, nonce, cropped, bounds, background, candidates)
    }

    private fun addBlockCandidates(
        image: MCOImageRaster,
        nonce: Int,
        pixels: List<Int>,
        bounds: MCOImageV3Codec.Bounds,
        background: Int?,
        candidates: MutableList<ByteArray>,
    ) {
        val algorithms =
            listOf(
                MCOImageV3Codec.Algorithm.RAW_GLOBAL,
                MCOImageV3Codec.Algorithm.RAW_LOCAL,
                MCOImageV3Codec.Algorithm.RLE,
                MCOImageV3Codec.Algorithm.ROW_REPEAT,
            )
        val implicit = background == MCOImagePalette.WHITE
        for (algorithm in algorithms) {
            val scanLimit = if (algorithm.isCompact) 1 else MCOImageV3Codec.SCAN_COUNT
            for (scan in 0 until scanLimit) {
                val linear = MCOImageV3Codec.scanIndexes(bounds.width, bounds.height, scan).map { pixels[it] }
                val container =
                    when {
                        background != null -> MCOImageV3Codec.Container.COMPACT_BOUNDS_BLOCK
                        algorithm.isCompact -> MCOImageV3Codec.Container.COMPACT_BLOCK
                        else -> MCOImageV3Codec.Container.BLOCK
                    }
                val writer = preamble(image, nonce, scan, implicit, container, algorithm.rawValue)
                if (background != null) {
                    if (!implicit) writeColor(background, image.profile, writer)
                    writer.write(bounds.x, MCOImageBitReader.width(image.width - 1))
                    writer.write(bounds.y, MCOImageBitReader.width(image.height - 1))
                    writer.write(bounds.width - 1, MCOImageBitReader.width(image.width - bounds.x - 1))
                    writer.write(bounds.height - 1, MCOImageBitReader.width(image.height - bounds.y - 1))
                }
                val rowLength = if (scan == SCAN_VERTICAL || scan == SCAN_SERPENTINE_V) bounds.height else bounds.width
                writeBlock(linear, image.profile, algorithm, rowLength, writer)
                candidates.add(writer.data)
            }
        }
    }

    private fun preamble(
        image: MCOImageRaster,
        nonce: Int,
        scan: Int,
        implicit: Boolean,
        container: MCOImageV3Codec.Container,
        context: Int,
    ): MCOImageBitWriter {
        val writer = MCOImageBitWriter()
        writer.write(nonce and BYTE_MASK, MCOImageV3Codec.BYTE_BITS)
        val header =
            image.profile or
                (scan shl MCOImageV3Codec.SCAN_SHIFT) or
                (if (implicit) MCOImageV3Codec.IMPLICIT_WHITE_FLAG else 0) or
                (if (image.transparentColor != null) MCOImageV3Codec.TRANSPARENT_FLAG else 0)
        writer.write(header, MCOImageV3Codec.BYTE_BITS)
        writeDimensions(image.width, image.height, writer)
        writer.write((container.rawValue shl MCOImageV3Codec.CONTAINER_SHIFT) or context, MCOImageV3Codec.BYTE_BITS)
        image.transparentColor?.let { writeColor(it, image.profile, writer) }
        return writer
    }

    private fun writeDimensions(width: Int, height: Int, writer: MCOImageBitWriter) {
        when {
            width == height && width <= MCOImageV3Codec.MEDIUM_DIMENSION_LIMIT -> {
                writer.write(MODE_SQUARE, MCOImageV3Codec.DIMENSION_MODE_BITS)
                writer.write(width - 1, MCOImageV3Codec.SQUARE_DIMENSION_BITS)
            }
            width <= MCOImageV3Codec.SMALL_DIMENSION_LIMIT &&
                height <= MCOImageV3Codec.SMALL_DIMENSION_LIMIT -> {
                writer.write(MODE_SMALL_RECT, MCOImageV3Codec.DIMENSION_MODE_BITS)
                writer.write(width - 1, MCOImageV3Codec.SMALL_DIMENSION_BITS)
                writer.write(height - 1, MCOImageV3Codec.SMALL_DIMENSION_BITS)
            }
            width <= MCOImageV3Codec.MEDIUM_DIMENSION_LIMIT &&
                height <= MCOImageV3Codec.MEDIUM_DIMENSION_LIMIT -> {
                writer.write(MODE_MEDIUM_RECT, MCOImageV3Codec.DIMENSION_MODE_BITS)
                writer.write(width - 1, MCOImageV3Codec.SQUARE_DIMENSION_BITS)
                writer.write(height - 1, MCOImageV3Codec.SQUARE_DIMENSION_BITS)
            }
            else -> {
                writer.write(MODE_EXTENDED, MCOImageV3Codec.DIMENSION_MODE_BITS)
                writer.write(if (width == height) 0 else 1, 1)
                writer.write(width - 1, MCOImageV3Codec.EXTENDED_DIMENSION_BITS)
                if (width != height) {
                    writer.write(height - 1, MCOImageV3Codec.EXTENDED_DIMENSION_BITS)
                }
            }
        }
    }

    private fun writeColor(color: Int, profile: Int, writer: MCOImageBitWriter) {
        writer.write(MCOImagePalette.storedFromRef(color, profile), MCOImagePalette.bits(profile))
    }

    private fun writePalette(palette: List<Int>, profile: Int, writer: MCOImageBitWriter) {
        when {
            MCOImagePalette.count(profile) <= SMALL_PALETTE_LIMIT -> {
                writer.write(0, 1)
                writer.write(palette.size - 1, MCOImagePalette.bits(profile))
            }
            palette.size <= SMALL_PALETTE_LIMIT -> {
                writer.write(0, 1)
                writer.write(palette.size - 1, SMALL_COUNT_BITS)
            }
            palette.size <= MEDIUM_PALETTE_LIMIT -> {
                writer.write(PALETTE_MID_TAG, 2)
                writer.write(palette.size - PALETTE_MID_OFFSET, SMALL_COUNT_BITS)
            }
            palette.size <= LARGE_PALETTE_LIMIT -> {
                writer.write(PALETTE_HIGH_TAG, PALETTE_HIGH_TAG_BITS)
                writer.write(palette.size - PALETTE_HIGH_OFFSET, MEDIUM_COUNT_BITS)
            }
            else -> {
                writer.write(PALETTE_LARGE_TAG, PALETTE_LARGE_TAG_BITS)
                writer.write(palette.size - PALETTE_LARGE_OFFSET, LARGE_COUNT_BITS)
            }
        }
        for (color in palette) {
            writeColor(color, profile, writer)
        }
    }

    private fun writeBlock(
        pixels: List<Int>,
        profile: Int,
        algorithm: MCOImageV3Codec.Algorithm,
        rowLength: Int,
        writer: MCOImageBitWriter,
    ) {
        if (algorithm == MCOImageV3Codec.Algorithm.RAW_GLOBAL) {
            for (color in pixels) writeColor(color, profile, writer)
            return
        }
        val palette = pixels.toSet().sorted()
        writePalette(palette, profile, writer)
        val local = palette.withIndex().associate { (idx, color) -> color to idx }
        val indexes = pixels.map { local.getValue(it) }
        val bits = MCOImageBitReader.width(palette.size - 1)
        when (algorithm) {
            MCOImageV3Codec.Algorithm.RLE -> writeRle(indexes, bits, writer)
            MCOImageV3Codec.Algorithm.ROW_REPEAT -> writeRowRepeat(indexes, rowLength, bits, writer)
            else -> for (index in indexes) writer.write(index, bits)
        }
    }

    private fun writeRle(indexes: List<Int>, bits: Int, writer: MCOImageBitWriter) {
        var position = 0
        while (position < indexes.size) {
            var end = position + 1
            while (end < indexes.size && indexes[end] == indexes[position]) {
                end += 1
            }
            writer.write(indexes[position], bits)
            writer.bounded(end - position - 1, indexes.size - position - 1)
            position = end
        }
    }

    private fun writeRowRepeat(indexes: List<Int>, rowLength: Int, bits: Int, writer: MCOImageBitWriter) {
        val rowCount = indexes.size / rowLength
        for (row in 0 until rowCount) {
            val start = row * rowLength
            var same = row > 0
            if (same) {
                for (offset in 0 until rowLength) {
                    if (indexes[start + offset] != indexes[start - rowLength + offset]) {
                        same = false
                        break
                    }
                }
            }
            if (row > 0) writer.write(if (same) 1 else 0, 1)
            if (!same) {
                for (offset in 0 until rowLength) {
                    writer.write(indexes[start + offset], bits)
                }
            }
        }
    }

    private fun writeSparse(pixels: List<Int>, background: Int, profile: Int, writer: MCOImageBitWriter) {
        val palette = (pixels.toSet() - background).sorted()
        writePalette(palette, profile, writer)
        val local = palette.withIndex().associate { (idx, color) -> color to idx }
        val runs = ArrayList<Triple<Int, Int, Int>>()
        var position = 0
        while (position < pixels.size) {
            if (pixels[position] == background) {
                position += 1
                continue
            }
            var end = position + 1
            while (end < pixels.size && pixels[end] == pixels[position]) {
                end += 1
            }
            runs.add(Triple(position, end - position, pixels[position]))
            position = end
        }
        writer.bounded(runs.size - 1, pixels.size - 1)
        position = 0
        val bits = MCOImageBitReader.width(palette.size - 1)
        for ((start, length, color) in runs) {
            writer.bounded(start - position, pixels.size - position - 1)
            writer.write(local.getValue(color), bits)
            writer.bounded(length - 1, pixels.size - start - 1)
            position = start + length
        }
    }
}
