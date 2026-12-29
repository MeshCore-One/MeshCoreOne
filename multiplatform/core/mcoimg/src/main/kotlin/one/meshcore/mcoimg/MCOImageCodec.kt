package one.meshcore.mcoimg

import androidx.compose.runtime.Immutable
import uniffi.mc1_codecs.McoDrawOp
import uniffi.mc1_codecs.McoImageContent
import uniffi.mc1_codecs.McoImageException
import uniffi.mc1_codecs.McoImageV4Document
import uniffi.mc1_codecs.McoImageV4Point
import uniffi.mc1_codecs.McoImageV4Style
import uniffi.mc1_codecs.McoRasterTransport
import uniffi.mc1_ffi.isMcoImageText
import uniffi.mc1_ffi.mcoImageDataField
import uniffi.mc1_ffi.mcoImageDecodeBytes
import uniffi.mc1_ffi.mcoImageDecodeText
import uniffi.mc1_ffi.mcoImageEncodeRaster
import uniffi.mc1_ffi.mcoImageRefreshNonce
import kotlin.random.Random

enum class MCOImageRasterTransport {
    DIRECT,
    CHANNEL_TEXT,
    CHANNEL_DATA,
}

@Immutable
data class MCOImageEncodedRaster(val text: String, val wireByteCount: Int)

object MCOImageCodec {
    const val V3_SUBTYPE: Int = 0x13
    const val V4_SUBTYPE: Int = 0x14
    private const val BYTE_SPACE = 256
    private const val BYTE_MASK = 0xFF
    private const val NEXT_LINE_CHAR = '\u0085'

    fun isMCOImageText(text: String): Boolean = hasMCOImagePrefix(text) && isMcoImageText(text)

    fun content(text: String): MCOImageContent? {
        if (!hasMCOImagePrefix(text)) return null
        return mcoImageDecodeText(text)?.toDomain()
    }

    fun decodeBytes(bytes: ByteArray): MCOImageContent = mcoImageDecodeBytes(bytes).toDomain()

    fun encodeRaster(
        image: MCOImageRaster,
        transport: MCOImageRasterTransport,
        senderNameByteCount: Int = 0,
        nonce: Int = Random.nextInt(BYTE_SPACE),
    ): MCOImageEncodedRaster = mapMcoImageError {
        val ffiTransport = when (transport) {
            MCOImageRasterTransport.DIRECT -> McoRasterTransport.DIRECT
            MCOImageRasterTransport.CHANNEL_TEXT -> McoRasterTransport.CHANNEL_TEXT
            MCOImageRasterTransport.CHANNEL_DATA -> McoRasterTransport.CHANNEL_DATA
        }
        val encoded = mcoImageEncodeRaster(
            image = image.toFfi(),
            transport = ffiTransport,
            senderNameByteCount = maxOf(0, senderNameByteCount).toUInt(),
            nonce = (nonce and BYTE_MASK).toUByte(),
        )
        MCOImageEncodedRaster(text = encoded.text, wireByteCount = encoded.wireByteCount.toInt())
    }

    fun refreshNonce(inText: String, randomByte: () -> Int = { Random.nextInt(BYTE_SPACE) }): String =
        mapMcoImageError {
            mcoImageRefreshNonce(inText, (randomByte() and BYTE_MASK).toUByte())
        }

    fun hasMCOImagePrefix(text: String): Boolean {
        var i = 0
        while (i < text.length && (text[i].isWhitespace() || text[i] == NEXT_LINE_CHAR)) {
            i += 1
        }
        return i + 2 < text.length && text[i] == 'i' && text[i + 1] == 'm' && text[i + 2] in '0'..'9'
    }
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
data class MCOImageV4Document(
    val width: Int,
    val height: Int,
    val profile: Int,
    val backgroundColor: Int?,
    val figures: List<MCOImageFigure>,
)

@Immutable
data class MCOImageV4Point(val x: Int, val y: Int)

@Immutable
data class MCOImageV4Style(val fillColor: Int?, val strokeColor: Int?, val strokeWidth: Int)

object MCOImageWireBudget {
    const val MAXIMUM_CHANNEL_DATA_BYTES = 165
}

internal fun McoImageV4Point.toDomain(): MCOImageV4Point = MCOImageV4Point(x = x.toInt(), y = y.toInt())

internal fun McoImageV4Style.toDomain(): MCOImageV4Style = MCOImageV4Style(
    fillColor = fillColor?.toInt(),
    strokeColor = strokeColor?.toInt(),
    strokeWidth = strokeWidth.toInt(),
)

internal fun McoImageV4Document.toDomain(): MCOImageV4Document = MCOImageV4Document(
    width = width.toInt(),
    height = height.toInt(),
    profile = profile.toInt(),
    backgroundColor = backgroundColor?.toInt(),
    figures = ops.map { it.toDomain() },
)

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

    fun dataField(text: String, senderName: String): ByteArray =
        mcoImageDataField(text, senderName) ?: throw MCOImageCodecException.Damaged
}
