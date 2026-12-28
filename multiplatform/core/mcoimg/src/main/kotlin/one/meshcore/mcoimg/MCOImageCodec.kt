package one.meshcore.mcoimg

import androidx.compose.runtime.Immutable
import uniffi.mc1_codecs.McoDrawOp
import uniffi.mc1_codecs.McoImageContent
import uniffi.mc1_codecs.McoImageException
import uniffi.mc1_ffi.encodeChannelAppDataEnvelope
import uniffi.mc1_ffi.isMcoImageChannelDataText
import uniffi.mc1_ffi.isMcoImageText
import uniffi.mc1_ffi.mcoImageAppPayloadFromText
import uniffi.mc1_ffi.mcoImageChannelAppPayload
import uniffi.mc1_ffi.mcoImageDataField
import uniffi.mc1_ffi.mcoImageDecodeText
import uniffi.mc1_ffi.mcoImageRefreshNonce
import uniffi.mc1_ffi.mcoImageTextFromAppPayload
import kotlin.random.Random

object MCOImageCodec {
    const val V3_SUBTYPE: Int = 0x13
    const val V4_SUBTYPE: Int = 0x14
    private const val V4_VERSION = 4
    private const val TEXT_PREFIX_LENGTH = 2
    private const val MAXIMUM_VERSION_DIGITS = 2
    private const val MAXIMUM_VERSION = 0x0F
    private const val DECIMAL_BASE = 10
    private const val BYTE_SPACE = 256
    private const val BYTE_MASK = 0xFF
    private const val NEXT_LINE_CHAR = '\u0085'

    fun isMCOImageText(text: String): Boolean = hasMcoImagePrefix(text) && isMcoImageText(text)

    fun isChannelDataText(text: String): Boolean =
        hasMcoImagePrefix(text, requireV4 = true) && isMcoImageChannelDataText(text)

    fun content(text: String): MCOImageContent? {
        if (!hasMcoImagePrefix(text)) return null
        return mcoImageDecodeText(text)?.toDomain()
    }

    fun text(fromAppPayload: ByteArray): String = mapMcoImageError {
        mcoImageTextFromAppPayload(fromAppPayload)
    }

    fun appPayload(fromText: String): ByteArray =
        mcoImageAppPayloadFromText(fromText) ?: throw MCOImageCodecException.Damaged

    fun refreshNonce(inText: String, randomByte: () -> Int = { Random.nextInt(BYTE_SPACE) }): String =
        mapMcoImageError {
            mcoImageRefreshNonce(inText, (randomByte() and BYTE_MASK).toUByte())
        }

    fun channelAppPayload(fromText: String): ByteArray = mapMcoImageError {
        mcoImageChannelAppPayload(fromText)
    }

    internal fun hasMcoImagePrefix(text: String, requireV4: Boolean = false): Boolean {
        val version = leadingMcoImageVersion(text) ?: return false
        return !requireV4 || version == V4_VERSION
    }

    private fun leadingMcoImageVersion(text: String): Int? {
        var index = 0
        val length = text.length
        while (index < length && isLeadingWhitespace(text[index])) {
            index += 1
        }
        val hasHeader = index + TEXT_PREFIX_LENGTH < length &&
            text[index] == 'i' &&
            text[index + 1] == 'm'
        if (!hasHeader) return null
        index += TEXT_PREFIX_LENGTH

        var digits = 0
        var version = 0
        while (index < length && digits < MAXIMUM_VERSION_DIGITS) {
            val ch = text[index]
            if (ch !in '0'..'9') break
            version = version * DECIMAL_BASE + (ch - '0')
            digits += 1
            index += 1
        }
        val valid = digits >= 1 &&
            version <= MAXIMUM_VERSION &&
            index < length &&
            text[index] == ':' &&
            index + 1 < length
        return if (valid) version else null
    }

    private fun isLeadingWhitespace(ch: Char): Boolean =
        ch.isWhitespace() || Character.isSpaceChar(ch) || ch == NEXT_LINE_CHAR
}

sealed class MCOImageCodecException(message: String) : Exception(message) {
    data object Unsupported : MCOImageCodecException("Unsupported MCOimg format")

    data object Damaged : MCOImageCodecException("Damaged MCOimg payload")
}

internal inline fun <T> mapMcoImageError(block: () -> T): T = try {
    block()
} catch (error: McoImageException) {
    throw when (error) {
        is McoImageException.Unsupported -> MCOImageCodecException.Unsupported
        is McoImageException.Damaged -> MCOImageCodecException.Damaged
    }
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

internal fun McoImageContent.toDomain(): MCOImageContent = when (this) {
    is McoImageContent.Raster -> MCOImageContent.Raster(image.toDomain())
    is McoImageContent.Document -> MCOImageContent.Document(document.toDomain())
    McoImageContent.Unsupported -> MCOImageContent.Unsupported
    McoImageContent.Damaged -> MCOImageContent.Damaged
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
    data class Raster(val origin: MCOImageV4Point, val image: MCOImageRaster) : MCOImageFigure {
        override val style: MCOImageV4Style
            get() = MCOImageV4Style(fillColor = null, strokeColor = null, strokeWidth = 1)
    }
}

private const val PATH_BYTES_PER_POINT = 4
private const val PATH_Y_OFFSET = 2
private const val PATH_BYTE_BITS = 8
private const val PATH_BYTE_MASK = 0xFF

internal fun McoDrawOp.toDomain(): MCOImageFigure = when (this) {
    is McoDrawOp.Dot -> MCOImageFigure.Dot(point.toDomain(), style.toDomain())
    is McoDrawOp.Line -> MCOImageFigure.Line(start.toDomain(), end.toDomain(), style.toDomain())
    is McoDrawOp.Rectangle ->
        MCOImageFigure.Rectangle(first.toDomain(), second.toDomain(), third.toDomain(), style.toDomain())
    is McoDrawOp.Ellipse ->
        MCOImageFigure.Ellipse(first.toDomain(), second.toDomain(), third.toDomain(), style.toDomain())
    is McoDrawOp.Path -> MCOImageFigure.Path(unpackPathPoints(pointsI16Le), closed = closed, style = style.toDomain())
    is McoDrawOp.Wave -> MCOImageFigure.Wave(
        start = start.toDomain(),
        end = end.toDomain(),
        depth = depth.toInt(),
        closed = closed,
        style = style.toDomain(),
    )
    is McoDrawOp.Text -> MCOImageFigure.Text(
        origin = origin.toDomain(),
        width = width?.toInt(),
        alignment = alignment.toInt(),
        fontSize = fontSize.toInt(),
        text = text,
        style = style.toDomain(),
    )
    is McoDrawOp.Raster -> MCOImageFigure.Raster(origin = origin.toDomain(), image = image.toDomain())
}

private fun unpackPathPoints(data: ByteArray): List<MCOImageV4Point> {
    val count = data.size / PATH_BYTES_PER_POINT
    val points = ArrayList<MCOImageV4Point>(count)
    for (index in 0 until count) {
        val base = index * PATH_BYTES_PER_POINT
        val x = (
            (data[base].toInt() and PATH_BYTE_MASK) or
                ((data[base + 1].toInt() and PATH_BYTE_MASK) shl PATH_BYTE_BITS)
            ).toShort().toInt()
        val y = (
            (data[base + PATH_Y_OFFSET].toInt() and PATH_BYTE_MASK) or
                ((data[base + PATH_Y_OFFSET + 1].toInt() and PATH_BYTE_MASK) shl PATH_BYTE_BITS)
            ).toShort().toInt()
        points.add(MCOImageV4Point(x = x, y = y))
    }
    return points
}

object MCOImageTransport {
    const val APPLICATION_DATA_TYPE: Int = 0x0120

    fun encode(text: String, senderName: String): ByteArray =
        encodeChannelAppDataEnvelope(MCOImageCodec.channelAppPayload(fromText = text), senderName)

    fun dataField(text: String, senderName: String): ByteArray =
        mcoImageDataField(text, senderName) ?: throw MCOImageCodecException.Damaged
}
