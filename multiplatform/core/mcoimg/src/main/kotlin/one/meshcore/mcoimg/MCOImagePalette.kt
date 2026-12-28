package one.meshcore.mcoimg

import androidx.compose.runtime.Immutable
import uniffi.mc1_codecs.McoImageRaster
import uniffi.mc1_ffi.mcoImagePalettes

object MCOImagePalette {
    const val PROFILE_COUNT = 16
    const val FIRST_DYNAMIC_PROFILE = 9
    const val DYNAMIC_512_PROFILE = 15
    const val WHITE: Int = 0

    private const val RGB24_BYTES_PER_COLOR = 3
    private const val DYNAMIC_SHIFT_OFFSET = 6
    private const val OPAQUE_BLACK = 0xFF000000.toInt()
    private const val RED_SHIFT = 16
    private const val GREEN_SHIFT = 8
    private const val BYTE_MASK = 0xFF

    private val fixedTables: Array<IntArray>
    private val global512Table: IntArray

    init {
        val raw = mcoImagePalettes()
        fixedTables = Array(raw.fixedRgb24.size) { index -> unpackRgb24(raw.fixedRgb24[index]) }
        global512Table = unpackRgb24(raw.global512Rgb24)
    }

    fun count(profile: Int): Int = when (profile) {
        in fixedTables.indices -> fixedTables[profile].size
        in FIRST_DYNAMIC_PROFILE until PROFILE_COUNT -> 1 shl (profile - DYNAMIC_SHIFT_OFFSET)
        else -> 0
    }

    fun color(reference: Int, profile: Int): Int {
        if (profile !in 0 until PROFILE_COUNT || reference < 0) return OPAQUE_BLACK
        val table = if (profile >= FIRST_DYNAMIC_PROFILE) global512Table else fixedTables[profile]
        return if (reference < table.size) table[reference] else OPAQUE_BLACK
    }

    private fun unpackRgb24(bytes: ByteArray): IntArray {
        val count = bytes.size / RGB24_BYTES_PER_COLOR
        val argb = IntArray(count)
        for (index in 0 until count) {
            val base = index * RGB24_BYTES_PER_COLOR
            val r = bytes[base].toInt() and BYTE_MASK
            val g = bytes[base + 1].toInt() and BYTE_MASK
            val b = bytes[base + 2].toInt() and BYTE_MASK
            argb[index] = OPAQUE_BLACK or (r shl RED_SHIFT) or (g shl GREEN_SHIFT) or b
        }
        return argb
    }
}

private const val HASH_MULTIPLIER = 31

@Immutable
class MCOImageRaster(
    val width: Int,
    val height: Int,
    val profile: Int,
    val pixels: ShortArray,
    val transparentColor: Int? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MCOImageRaster) return false
        return width == other.width &&
            height == other.height &&
            profile == other.profile &&
            transparentColor == other.transparentColor &&
            pixels.contentEquals(other.pixels)
    }

    override fun hashCode(): Int {
        var result = width
        result = HASH_MULTIPLIER * result + height
        result = HASH_MULTIPLIER * result + profile
        result = HASH_MULTIPLIER * result + (transparentColor ?: 0)
        result = HASH_MULTIPLIER * result + pixels.contentHashCode()
        return result
    }
}

private const val RASTER_BYTES_PER_PIXEL = 2
private const val RASTER_BYTE_BITS = 8
private const val RASTER_BYTE_MASK = 0xFF
private const val UBYTE_MAX = 0xFF
private const val USHORT_MAX = 0xFFFF

internal fun McoImageRaster.toDomain(): MCOImageRaster {
    val count = pixelsLe.size / RASTER_BYTES_PER_PIXEL
    val unpacked = ShortArray(count)
    for (index in 0 until count) {
        val base = index * RASTER_BYTES_PER_PIXEL
        val value = (pixelsLe[base].toInt() and RASTER_BYTE_MASK) or
            ((pixelsLe[base + 1].toInt() and RASTER_BYTE_MASK) shl RASTER_BYTE_BITS)
        unpacked[index] = value.toShort()
    }
    return MCOImageRaster(
        width = width.toInt(),
        height = height.toInt(),
        profile = profile.toInt(),
        pixels = unpacked,
        transparentColor = transparentColor?.toInt(),
    )
}

internal fun MCOImageRaster.toFfi(): McoImageRaster {
    if (width !in 0..USHORT_MAX || height !in 0..USHORT_MAX || profile !in 0..UBYTE_MAX) {
        throw MCOImageCodecException.Damaged
    }
    val transparent = transparentColor?.let { color ->
        if (color !in 0..USHORT_MAX) throw MCOImageCodecException.Damaged
        color.toUShort()
    }
    val pixelsLe = ByteArray(pixels.size * RASTER_BYTES_PER_PIXEL)
    for (index in pixels.indices) {
        val pixel = pixels[index].toInt() and USHORT_MAX
        val base = index * RASTER_BYTES_PER_PIXEL
        pixelsLe[base] = (pixel and RASTER_BYTE_MASK).toByte()
        pixelsLe[base + 1] = ((pixel ushr RASTER_BYTE_BITS) and RASTER_BYTE_MASK).toByte()
    }
    return McoImageRaster(
        width = width.toUShort(),
        height = height.toUShort(),
        profile = profile.toUByte(),
        pixelsLe = pixelsLe,
        transparentColor = transparent,
    )
}
