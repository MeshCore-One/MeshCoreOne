package one.meshcore.mcoimg

import androidx.compose.runtime.Immutable
import uniffi.mc1_ffi.encodeBase91
import uniffi.mc1_ffi.encodeChannelAppDataEnvelope
import uniffi.mc1_ffi.isMcoImageChannelDataText
import uniffi.mc1_ffi.isMcoImageText
import uniffi.mc1_ffi.mcoImageAppPayloadFromText
import uniffi.mc1_ffi.mcoImageDataField
import kotlin.random.Random

object MCOImageCodec {
    const val V3_SUBTYPE: Int = 0x13
    const val V4_SUBTYPE: Int = 0x14
    private const val V3_VERSION = 3
    private const val V4_VERSION = 4
    private const val TEXT_PREFIX_LENGTH = 2
    private const val SUBTYPE = 1
    private const val VERSION_MASK = 0x0F
    private const val SUBTYPE_SHIFT = 4
    private const val BYTE_SPACE = 256
    private const val BYTE_MASK = 0xFF

    fun isMCOImageText(text: String): Boolean = isMcoImageText(text)

    fun isChannelDataText(text: String): Boolean = isMcoImageChannelDataText(text)

    fun content(text: String): MCOImageContent? {
        val trimmed = text.trim { it.isWhitespace() }
        if (!isMcoImageText(trimmed)) return null
        val version = trimmed.substring(TEXT_PREFIX_LENGTH, trimmed.indexOf(':')).toIntOrNull() ?: return null
        if (version != V3_VERSION && version != V4_VERSION) return MCOImageContent.Unsupported
        return try {
            val payload = appPayload(fromText = trimmed)
            val body = payload.copyOfRange(1, payload.size)
            when (version) {
                V3_VERSION -> MCOImageContent.Raster(MCOImageV3Codec.decodeBody(body))
                V4_VERSION -> MCOImageContent.Document(MCOImageV4Codec.decodeBody(body))
                else -> MCOImageContent.Unsupported
            }
        } catch (_: MCOImageCodecException.Unsupported) {
            MCOImageContent.Unsupported
        } catch (_: MCOImageCodecException) {
            MCOImageContent.Damaged
        }
    }

    fun text(fromAppPayload: ByteArray): String {
        val header = (fromAppPayload.firstOrNull()?.toInt() ?: throw MCOImageCodecException.Damaged) and BYTE_MASK
        if ((header ushr SUBTYPE_SHIFT) != SUBTYPE) throw MCOImageCodecException.Damaged
        val version = header and VERSION_MASK
        val bytes = if (header == V4_SUBTYPE) {
            fromAppPayload.copyOfRange(1, fromAppPayload.size)
        } else {
            fromAppPayload
        }
        return "im$version:" + encodeBase91(bytes)
    }

    fun appPayload(fromText: String): ByteArray =
        mcoImageAppPayloadFromText(fromText) ?: throw MCOImageCodecException.Damaged

    fun refreshNonce(inText: String, randomByte: () -> Int = { Random.nextInt(BYTE_SPACE) }): String {
        val payload = appPayload(fromText = inText).copyOf()
        if (payload.size <= 1) throw MCOImageCodecException.Damaged
        val previous = payload[1].toInt() and BYTE_MASK
        var next = randomByte() and BYTE_MASK
        // A repeated nonce would rebuild the replaced row's data field and merge into it.
        if (next == previous) next = (next + 1) and BYTE_MASK
        payload[1] = next.toByte()
        return text(fromAppPayload = payload)
    }

    fun channelAppPayload(fromText: String): ByteArray {
        val payload = appPayload(fromText = fromText)
        val body = payload.copyOfRange(1, payload.size)
        return when (payload[0].toInt() and BYTE_MASK) {
            V3_SUBTYPE -> {
                val wrapped = MCOImageV4Codec.wrappingV3Body(body)
                val out = ByteArray(1 + wrapped.size)
                out[0] = V4_SUBTYPE.toByte()
                wrapped.copyInto(out, destinationOffset = 1)
                out
            }
            V4_SUBTYPE -> {
                MCOImageV4Codec.decodeBody(body)
                payload
            }
            else -> throw MCOImageCodecException.Unsupported
        }
    }
}

sealed class MCOImageCodecException(message: String) : Exception(message) {
    data object Unsupported : MCOImageCodecException("Unsupported MCOimg format")

    data object Damaged : MCOImageCodecException("Damaged MCOimg payload")
}

internal fun requireDamaged(condition: Boolean) {
    if (!condition) throw MCOImageCodecException.Damaged
}

@Immutable
sealed interface MCOImageContent {
    @Immutable
    data class Raster(val image: MCOImageRaster) : MCOImageContent

    @Immutable
    data class Document(val document: MCOImageV4Document) : MCOImageContent

    data object Unsupported : MCOImageContent

    data object Damaged : MCOImageContent
}

internal class MCOImageBitWriter {
    private val bytes = ArrayList<Byte>()
    private var position = 0

    fun write(value: Int, bits: Int) {
        for (shift in 0 until bits) {
            if (position % BITS_PER_BYTE == 0) bytes.add(0)
            val bit = (value ushr shift) and 1
            val byteIndex = position / BITS_PER_BYTE
            val byteValue = (bytes[byteIndex].toInt() and BYTE_MASK) or (bit shl (position % BITS_PER_BYTE))
            bytes[byteIndex] = byteValue.toByte()
            position += 1
        }
    }

    fun varUint(value: Int) {
        var remaining = value
        do {
            var byte = remaining and VARINT_DATA_MASK
            remaining = remaining ushr VARINT_SHIFT_BITS
            if (remaining != 0) byte = byte or VARINT_CONT_BIT
            write(byte, BITS_PER_BYTE)
        } while (remaining != 0)
    }

    fun compact(value: Int) {
        when {
            value <= COMPACT_TINY_MAX -> {
                write(0, 1)
                write(value, COMPACT_TINY_BITS)
            }
            value <= COMPACT_SMALL_MAX -> {
                write(1, COMPACT_SMALL_PREFIX_BITS)
                write(value - COMPACT_SMALL_OFFSET, COMPACT_SMALL_BITS)
            }
            value <= COMPACT_MEDIUM_MAX -> {
                write(COMPACT_MEDIUM_PREFIX, COMPACT_PREFIX_BITS)
                write(value - COMPACT_MEDIUM_OFFSET, COMPACT_MEDIUM_BITS)
            }
            else -> {
                write(COMPACT_LARGE_PREFIX, COMPACT_PREFIX_BITS)
                varUint(value)
            }
        }
    }

    fun bounded(value: Int, maximum: Int) {
        when {
            maximum <= INLINE_MAX -> write(value, MCOImageBitReader.width(maximum))
            value <= COMPACT_MEDIUM_MAX -> compact(value)
            else -> {
                write(COMPACT_LARGE_PREFIX, COMPACT_PREFIX_BITS)
                write(value - COMPACT_LARGE_OFFSET, MCOImageBitReader.width(maximum - COMPACT_LARGE_OFFSET))
            }
        }
    }

    val data: ByteArray
        get() = bytes.toByteArray()

    private companion object {
        const val BITS_PER_BYTE = 8
        const val BYTE_MASK = 0xFF
        const val VARINT_DATA_MASK = 127
        const val VARINT_CONT_BIT = 128
        const val VARINT_SHIFT_BITS = 7
        const val INLINE_MAX = 7
        const val COMPACT_TINY_MAX = 3
        const val COMPACT_TINY_BITS = 2
        const val COMPACT_SMALL_MAX = 19
        const val COMPACT_SMALL_PREFIX_BITS = 2
        const val COMPACT_SMALL_BITS = 4
        const val COMPACT_SMALL_OFFSET = 4
        const val COMPACT_MEDIUM_MAX = 275
        const val COMPACT_MEDIUM_PREFIX = 3
        const val COMPACT_PREFIX_BITS = 3
        const val COMPACT_MEDIUM_BITS = 8
        const val COMPACT_MEDIUM_OFFSET = 20
        const val COMPACT_LARGE_PREFIX = 7
        const val COMPACT_LARGE_OFFSET = 276
    }
}

internal class MCOImageBitReader(data: ByteArray, byteOffset: Int = 0) {
    val bytes: ByteArray = data
    var position: Int = byteOffset * BITS_PER_BYTE

    fun read(bits: Int): Int {
        if (bits !in 0..MAX_BITS_INT || position < 0 || position + bits > bytes.size * BITS_PER_BYTE) {
            throw MCOImageCodecException.Damaged
        }
        var value = 0
        for (shift in 0 until bits) {
            val bit = ((bytes[position / BITS_PER_BYTE].toInt() and BYTE_MASK) ushr (position % BITS_PER_BYTE)) and 1
            value = value or (bit shl shift)
            position += 1
        }
        return value
    }

    fun readUInt32(): Long = read(BITS_32).toLong() and UINT32_MASK

    fun varUint(): Int {
        var result = 0
        for (index in 0 until VARINT_MAX_BYTES) {
            val byte = read(BITS_PER_BYTE)
            result = result or ((byte and VARINT_DATA_MASK) shl (index * VARINT_SHIFT_BITS))
            if ((byte and VARINT_CONT_BIT) == 0) return result
        }
        throw MCOImageCodecException.Damaged
    }

    fun prefix(limit: Int): Int {
        for (length in 0 until limit) {
            if (read(1) == 0) return length
        }
        return limit
    }

    fun compact(): Int = when (prefix(limit = PREFIX_LIMIT)) {
        0 -> read(COMPACT_TINY_BITS)
        1 -> read(COMPACT_SMALL_BITS) + COMPACT_SMALL_OFFSET
        2 -> read(COMPACT_MEDIUM_BITS) + COMPACT_MEDIUM_OFFSET
        else -> varUint()
    }

    fun range(maximum: Int): Int {
        if (maximum < 0) throw MCOImageCodecException.Damaged
        val value = if (maximum <= INLINE_MAX) read(width(maximum)) else compact()
        if (value > maximum) throw MCOImageCodecException.Damaged
        return value
    }

    fun bounded(maximum: Int): Int {
        if (maximum < 0) throw MCOImageCodecException.Damaged
        if (maximum <= INLINE_MAX) return range(maximum)
        val value = when (prefix(limit = PREFIX_LIMIT)) {
            0 -> read(COMPACT_TINY_BITS)
            1 -> read(COMPACT_SMALL_BITS) + COMPACT_SMALL_OFFSET
            2 -> read(COMPACT_MEDIUM_BITS) + COMPACT_MEDIUM_OFFSET
            else -> {
                if (maximum < COMPACT_LARGE_OFFSET) throw MCOImageCodecException.Damaged
                read(width(maximum - COMPACT_LARGE_OFFSET)) + COMPACT_LARGE_OFFSET
            }
        }
        if (value > maximum) throw MCOImageCodecException.Damaged
        return value
    }

    fun signed(): Int {
        val encoded = compact()
        return if ((encoded and 1) == 0) encoded / 2 else -(encoded + 1) / 2
    }

    fun finish() {
        val padding = (BITS_PER_BYTE - position % BITS_PER_BYTE) % BITS_PER_BYTE
        if (read(padding) != 0 || position != bytes.size * BITS_PER_BYTE) {
            throw MCOImageCodecException.Damaged
        }
    }

    companion object {
        private const val BITS_PER_BYTE = 8
        private const val BITS_32 = 32
        private const val MAX_BITS_INT = 32
        private const val BYTE_MASK = 0xFF
        private const val UINT32_MASK = 0xFFFFFFFFL
        private const val VARINT_MAX_BYTES = 5
        private const val VARINT_DATA_MASK = 127
        private const val VARINT_CONT_BIT = 128
        private const val VARINT_SHIFT_BITS = 7
        private const val PREFIX_LIMIT = 3
        private const val INLINE_MAX = 7
        private const val COMPACT_TINY_BITS = 2
        private const val COMPACT_SMALL_BITS = 4
        private const val COMPACT_SMALL_OFFSET = 4
        private const val COMPACT_MEDIUM_BITS = 8
        private const val COMPACT_MEDIUM_OFFSET = 20
        private const val COMPACT_LARGE_OFFSET = 276

        fun width(value: Int): Int = if (value <= 0) 0 else Int.SIZE_BITS - value.countLeadingZeroBits()
    }
}

@Immutable
sealed interface MCOImageFigure {
    val style: MCOImageV4Style

    @Immutable
    data class Dot(val point: MCOImageV4Point, override val style: MCOImageV4Style) : MCOImageFigure

    @Immutable
    data class Line(val start: MCOImageV4Point, val end: MCOImageV4Point, override val style: MCOImageV4Style) :
        MCOImageFigure

    @Immutable
    data class Rectangle(
        val first: MCOImageV4Point,
        val second: MCOImageV4Point,
        val third: MCOImageV4Point,
        override val style: MCOImageV4Style,
    ) : MCOImageFigure

    @Immutable
    data class Ellipse(
        val first: MCOImageV4Point,
        val second: MCOImageV4Point,
        val third: MCOImageV4Point,
        override val style: MCOImageV4Style,
    ) : MCOImageFigure

    @Immutable
    data class Path(val points: List<MCOImageV4Point>, val closed: Boolean, override val style: MCOImageV4Style) :
        MCOImageFigure

    @Immutable
    data class Wave(
        val start: MCOImageV4Point,
        val end: MCOImageV4Point,
        val depth: Int,
        val closed: Boolean,
        override val style: MCOImageV4Style,
    ) : MCOImageFigure

    @Immutable
    data class Text(
        val origin: MCOImageV4Point,
        val width: Int?,
        val alignment: Int,
        val fontSize: Int,
        val text: String,
        override val style: MCOImageV4Style,
    ) : MCOImageFigure

    @Immutable
    data class Group(val figures: List<MCOImageFigure>, override val style: MCOImageV4Style) : MCOImageFigure

    @Immutable
    data class Raster(val origin: MCOImageV4Point, val image: MCOImageRaster) : MCOImageFigure {
        override val style: MCOImageV4Style
            get() = MCOImageV4Style(fillColor = null, strokeColor = null, strokeWidth = 1)
    }

    fun translated(x: Int, y: Int, nextStyle: MCOImageV4Style): MCOImageFigure {
        fun moved(point: MCOImageV4Point): MCOImageV4Point = point.translated(x = x, y = y)
        return when (this) {
            is Dot -> Dot(moved(point), nextStyle)
            is Line -> Line(moved(start), moved(end), nextStyle)
            is Rectangle -> Rectangle(moved(first), moved(second), moved(third), nextStyle)
            is Ellipse -> Ellipse(moved(first), moved(second), moved(third), nextStyle)
            is Path -> Path(points.map(::moved), closed = closed, style = nextStyle)
            is Wave -> Wave(moved(start), moved(end), depth = depth, closed = closed, style = nextStyle)
            is Text -> Text(moved(origin), width, alignment, fontSize, text, nextStyle)
            is Group -> Group(
                figures = figures.map { child ->
                    child.translated(x = x, y = y, nextStyle = if (style == nextStyle) child.style else nextStyle)
                },
                style = nextStyle,
            )
            is Raster -> Raster(origin = moved(origin), image = image)
        }
    }

    data class ExpandedCost(val figures: Int, val textFigures: Int, val textUtf16: Int)

    fun expandedCost(maxFigures: Int, maxTextFigures: Int, maxTextUtf16: Int): ExpandedCost {
        if (maxFigures < 1) throw MCOImageCodecException.Unsupported
        return when (this) {
            is Text -> {
                val utf16 = text.length
                if (maxTextFigures < 1 || utf16 > maxTextUtf16) {
                    throw MCOImageCodecException.Unsupported
                }
                ExpandedCost(figures = 1, textFigures = 1, textUtf16 = utf16)
            }
            is Group -> {
                var totalFigures = 0
                var totalTextFigures = 0
                var totalTextUtf16 = 0
                for (figure in figures) {
                    val child = figure.expandedCost(
                        maxFigures = maxFigures - totalFigures,
                        maxTextFigures = maxTextFigures - totalTextFigures,
                        maxTextUtf16 = maxTextUtf16 - totalTextUtf16,
                    )
                    totalFigures += child.figures
                    totalTextFigures += child.textFigures
                    totalTextUtf16 += child.textUtf16
                }
                ExpandedCost(
                    figures = totalFigures,
                    textFigures = totalTextFigures,
                    textUtf16 = totalTextUtf16,
                )
            }
            else -> ExpandedCost(figures = 1, textFigures = 0, textUtf16 = 0)
        }
    }
}

object MCOImageTransport {
    const val APPLICATION_DATA_TYPE: Int = 0x0120

    fun encode(text: String, senderName: String): ByteArray =
        encodeChannelAppDataEnvelope(MCOImageCodec.channelAppPayload(fromText = text), senderName)

    fun dataField(text: String, senderName: String): ByteArray =
        mcoImageDataField(text, senderName) ?: throw MCOImageCodecException.Damaged
}
