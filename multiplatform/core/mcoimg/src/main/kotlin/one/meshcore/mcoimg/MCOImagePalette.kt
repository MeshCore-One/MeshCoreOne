package one.meshcore.mcoimg

import androidx.compose.runtime.Immutable
import uniffi.mc1_codecs.McoImagePaletteTable
import uniffi.mc1_codecs.McoImageRaster
import uniffi.mc1_ffi.mcoImagePaletteTable
import java.util.concurrent.atomic.AtomicReferenceArray

object MCOImagePalette {
    const val PROFILE_COUNT = 16
    const val FIRST_DYNAMIC_PROFILE = 9
    const val DYNAMIC_512_PROFILE = 15
    const val WHITE: Int = 0

    private const val RGBA_BYTES_PER_COLOR = 4
    private const val REFERENCE_BYTES_PER_ENTRY = 2
    private const val RED_SHIFT = 16
    private const val GREEN_SHIFT = 8
    private const val BYTE_BITS = 8
    private const val BYTE_MASK = 0xFF

    private class CachedTable(
        val colors: List<Int>,
        val references: IntArray,
        val storedByReference: Map<Int, Int>,
        val blackReference: Int,
    )

    private val cache = AtomicReferenceArray<CachedTable?>(PROFILE_COUNT)

    fun count(profile: Int): Int = table(profile)?.references?.size ?: 0

    fun colors(profile: Int): List<Int> = table(profile)?.colors ?: emptyList()

    fun color(reference: Int, profile: Int): Int {
        if (profile !in 0 until PROFILE_COUNT || reference < 0) return 0
        val lookupProfile = if (profile >= FIRST_DYNAMIC_PROFILE) DYNAMIC_512_PROFILE else profile
        val colors = table(lookupProfile)?.colors ?: return 0
        return colors.getOrElse(reference) { 0 }
    }

    fun black(profile: Int): Int = table(profile)?.blackReference ?: 0

    fun refFromStored(value: Int, profile: Int): Int {
        val refs = table(profile)?.references ?: throw MCOImageCodecException.Damaged
        if (value !in refs.indices) throw MCOImageCodecException.Damaged
        return refs[value]
    }

    fun storedFromRef(value: Int, profile: Int): Int =
        table(profile)?.storedByReference?.get(value) ?: throw MCOImageCodecException.Damaged

    internal fun profileReferences(profile: Int): IntArray = table(profile)?.references?.copyOf() ?: IntArray(0)

    private fun table(profile: Int): CachedTable? {
        if (profile !in 0 until PROFILE_COUNT) return null
        cache.get(profile)?.let { return it }
        val raw = mcoImagePaletteTable(profile.toUByte()) ?: return null
        val unpacked = unpack(raw)
        cache.compareAndSet(profile, null, unpacked)
        return cache.get(profile) ?: unpacked
    }

    private fun unpack(table: McoImagePaletteTable): CachedTable {
        val rgba = table.colorsRgba
        val colorCount = rgba.size / RGBA_BYTES_PER_COLOR
        val colors = ArrayList<Int>(colorCount)
        for (index in 0 until colorCount) {
            val base = index * RGBA_BYTES_PER_COLOR
            val rgb = ((rgba[base].toInt() and BYTE_MASK) shl RED_SHIFT) or
                ((rgba[base + 1].toInt() and BYTE_MASK) shl GREEN_SHIFT) or
                (rgba[base + 2].toInt() and BYTE_MASK)
            colors.add(rgb)
        }

        val refsLe = table.referencesLe
        val referenceCount = refsLe.size / REFERENCE_BYTES_PER_ENTRY
        val references = IntArray(referenceCount)
        val storedByReference = HashMap<Int, Int>(referenceCount)
        for (index in 0 until referenceCount) {
            val base = index * REFERENCE_BYTES_PER_ENTRY
            val reference = (refsLe[base].toInt() and BYTE_MASK) or
                ((refsLe[base + 1].toInt() and BYTE_MASK) shl BYTE_BITS)
            references[index] = reference
            storedByReference[reference] = index
        }

        return CachedTable(
            colors = colors,
            references = references,
            storedByReference = storedByReference,
            blackReference = table.blackRef.toInt(),
        )
    }
}

@Immutable
data class MCOImageRaster(
    val width: Int,
    val height: Int,
    val profile: Int,
    val pixels: List<Int>,
    val transparentColor: Int? = null,
)

private const val RASTER_BYTES_PER_PIXEL = 2
private const val RASTER_BYTE_BITS = 8
private const val RASTER_BYTE_MASK = 0xFF
private const val UBYTE_MAX = 0xFF
private const val USHORT_MAX = 0xFFFF

internal fun McoImageRaster.toDomain(): MCOImageRaster {
    val count = pixelsLe.size / RASTER_BYTES_PER_PIXEL
    val unpacked = ArrayList<Int>(count)
    for (index in 0 until count) {
        val base = index * RASTER_BYTES_PER_PIXEL
        val value = (pixelsLe[base].toInt() and RASTER_BYTE_MASK) or
            ((pixelsLe[base + 1].toInt() and RASTER_BYTE_MASK) shl RASTER_BYTE_BITS)
        unpacked.add(value)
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
    pixels.forEachIndexed { index, pixel ->
        if (pixel !in 0..USHORT_MAX) throw MCOImageCodecException.Damaged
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
