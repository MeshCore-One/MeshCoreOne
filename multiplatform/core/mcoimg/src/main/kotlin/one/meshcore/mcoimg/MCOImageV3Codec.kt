package one.meshcore.mcoimg

import androidx.compose.runtime.Immutable
import uniffi.mc1_codecs.McoImageV4Document
import uniffi.mc1_codecs.McoImageV4Point
import uniffi.mc1_codecs.McoImageV4Style
import uniffi.mc1_ffi.mcoImageDecodeV3Body
import uniffi.mc1_ffi.mcoImageDecodeV4Body
import uniffi.mc1_ffi.mcoImageEncodeV3
import uniffi.mc1_ffi.mcoImageWrapV3Body

object MCOImageV3Codec {
    private const val BYTE_MASK = 0xFF

    fun decodeBody(body: ByteArray): MCOImageRaster = mapMcoImageError {
        mcoImageDecodeV3Body(body).toDomain()
    }

    fun encode(image: MCOImageRaster, nonce: Int): ByteArray = mapMcoImageError {
        mcoImageEncodeV3(image.toFfi(), (nonce and BYTE_MASK).toUByte())
    }
}

object MCOImageV4Codec {
    fun decodeBody(body: ByteArray): MCOImageV4Document = mapMcoImageError {
        mcoImageDecodeV4Body(body).toDomain()
    }

    fun wrappingV3Body(body: ByteArray): ByteArray = mapMcoImageError {
        mcoImageWrapV3Body(body)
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
    targetName = targetName,
    replyTimestamp = replyTimestamp?.toLong(),
)
