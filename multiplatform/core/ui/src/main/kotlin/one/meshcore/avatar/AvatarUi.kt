package one.meshcore.avatar

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.pow
import kotlin.math.roundToInt

enum class AvatarCategory(val gamutSeed: String) {
    CHANNEL("__avatar_category_channel__"),
    REPEATER("__avatar_category_repeater__"),
    ROOM("__avatar_category_room__"),
    ;

    companion object {
        val anchorPriority: List<AvatarCategory> = listOf(CHANNEL, REPEATER, ROOM)
    }
}

data class CategoryAvatarColors(val channel: RgbColor, val repeater: RgbColor, val room: RgbColor) {
    fun colorFor(category: AvatarCategory): RgbColor = when (category) {
        AvatarCategory.CHANNEL -> channel
        AvatarCategory.REPEATER -> repeater
        AvatarCategory.ROOM -> room
    }

    companion object {
        private const val CHANNEL_ARGB = 0xFF336688.toInt()
        private const val REPEATER_ARGB = 0xFF00AAFF.toInt()
        private const val ROOM_ARGB = 0xFFFF8800.toInt()

        val SYSTEM_DEFAULT = CategoryAvatarColors(
            channel = RgbColor.fromArgb(CHANNEL_ARGB),
            repeater = RgbColor.fromArgb(REPEATER_ARGB),
            room = RgbColor.fromArgb(ROOM_ARGB),
        )
    }
}

data class RgbColor(val red: Double, val green: Double, val blue: Double) {
    val luminance: Double get() = WcagContrast.relativeLuminance(red, green, blue)

    val argb: Int
        get() {
            val a = ALPHA_OPAQUE shl ALPHA_SHIFT
            return a or (channel(red) shl RED_SHIFT) or (channel(green) shl GREEN_SHIFT) or channel(blue)
        }

    private fun channel(component: Double): Int = (component.coerceIn(0.0, 1.0) * MAX_CHANNEL).roundToInt()

    companion object {
        private const val MAX_CHANNEL = 255.0
        private const val ALPHA_OPAQUE = 0xFF
        private const val ALPHA_SHIFT = 24
        private const val RED_SHIFT = 16
        private const val GREEN_SHIFT = 8
        private const val CHANNEL_MASK = 0xFF

        fun fromArgb(argb: Int): RgbColor = RgbColor(
            red = ((argb shr RED_SHIFT) and CHANNEL_MASK) / MAX_CHANNEL,
            green = ((argb shr GREEN_SHIFT) and CHANNEL_MASK) / MAX_CHANNEL,
            blue = (argb and CHANNEL_MASK) / MAX_CHANNEL,
        )
    }
}

fun decodeSoftwareBitmap(
    bytes: ByteArray,
    maxLongestEdge: Int? = null,
    sampleSizeFor: ((Int, Int) -> Int)? = null,
): Bitmap? = if (bytes.isEmpty()) {
    null
} else {
    try {
        decodeConfigured(bytes, maxLongestEdge, sampleSizeFor).takeIf { it.width > 0 && it.height > 0 }
    } catch (_: IOException) {
        null
    }
}

private fun decodeConfigured(bytes: ByteArray, maxLongestEdge: Int?, sampleSizeFor: ((Int, Int) -> Int)?): Bitmap {
    val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
    return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        applyDecodeBound(decoder, info.size.width, info.size.height, maxLongestEdge, sampleSizeFor)
    }
}

private fun applyDecodeBound(
    decoder: ImageDecoder,
    width: Int,
    height: Int,
    maxLongestEdge: Int?,
    sampleSizeFor: ((Int, Int) -> Int)?,
) {
    when {
        maxLongestEdge != null -> {
            val target = fittedSoftwareEdge(width, height, maxLongestEdge) ?: return
            decoder.setTargetSize(target.first, target.second)
        }
        sampleSizeFor != null -> {
            val sample = sampleSizeFor(width, height)
            if (sample > 1) decoder.setTargetSampleSize(sample)
        }
    }
}

private fun fittedSoftwareEdge(width: Int, height: Int, maxSide: Int): Pair<Int, Int>? {
    val longest = maxOf(width, height)
    if (width <= 0 || height <= 0 || longest <= maxSide) return null
    val scale = maxSide.toDouble() / longest
    return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
}

object WcagContrast {
    const val AA_FLOOR = 4.5

    const val INCREASED_CONTRAST_FLOOR = 7.0

    private const val LINEAR_THRESHOLD = 0.03928
    private const val LINEAR_DIVISOR = 12.92
    private const val CURVE_OFFSET = 0.055
    private const val CURVE_DIVISOR = 1.055
    private const val CURVE_EXPONENT = 2.4

    private const val RED_COEFFICIENT = 0.2126
    private const val GREEN_COEFFICIENT = 0.7152
    private const val BLUE_COEFFICIENT = 0.0722

    private const val CONTRAST_FLARE = 0.05

    fun relativeLuminance(red: Double, green: Double, blue: Double): Double {
        fun linearize(component: Double): Double {
            val c = component.coerceIn(0.0, 1.0)
            if (c <= LINEAR_THRESHOLD) return c / LINEAR_DIVISOR
            return ((c + CURVE_OFFSET) / CURVE_DIVISOR).pow(CURVE_EXPONENT)
        }
        return RED_COEFFICIENT * linearize(red) +
            GREEN_COEFFICIENT * linearize(green) +
            BLUE_COEFFICIENT * linearize(blue)
    }

    fun contrastRatio(lhs: Double, rhs: Double): Double {
        val lighter = maxOf(lhs, rhs)
        val darker = minOf(lhs, rhs)
        return (lighter + CONTRAST_FLARE) / (darker + CONTRAST_FLARE)
    }
}

data class AvatarCropGeometry(
    val cropSize: Float,
    val imageWidth: Float,
    val imageHeight: Float,
    val scale: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
) {
    val baseDisplayWidth: Float
        get() {
            if (imageWidth <= 0f || imageHeight <= 0f) return cropSize
            val fillScale = maxOf(cropSize / imageWidth, cropSize / imageHeight)
            return imageWidth * fillScale
        }

    val baseDisplayHeight: Float
        get() {
            if (imageWidth <= 0f || imageHeight <= 0f) return cropSize
            val fillScale = maxOf(cropSize / imageWidth, cropSize / imageHeight)
            return imageHeight * fillScale
        }

    fun clampedScale(proposed: Float): Float = proposed.coerceIn(MIN_SCALE, MAX_SCALE)

    fun clampedOffset(proposedX: Float, proposedY: Float, scale: Float = this.scale): AvatarCropOffset {
        val displayedWidth = baseDisplayWidth * scale
        val displayedHeight = baseDisplayHeight * scale
        val maxX = maxOf(0f, (displayedWidth - cropSize) / 2f)
        val maxY = maxOf(0f, (displayedHeight - cropSize) / 2f)
        return AvatarCropOffset(
            width = proposedX.coerceIn(-maxX, maxX),
            height = proposedY.coerceIn(-maxY, maxY),
        )
    }

    fun liveTransform(pinchDelta: Float, dragX: Float, dragY: Float): AvatarCropLiveTransform {
        val liveScale = clampedScale(scale * pinchDelta)
        val offset = clampedOffset(offsetX + dragX, offsetY + dragY, liveScale)
        return AvatarCropLiveTransform(scale = liveScale, offsetX = offset.width, offsetY = offset.height)
    }

    fun imageDrawRect(outputSide: Float): AvatarCropRect {
        val displayedWidth = baseDisplayWidth * scale
        val displayedHeight = baseDisplayHeight * scale
        val originX = (cropSize - displayedWidth) / 2f + offsetX
        val originY = (cropSize - displayedHeight) / 2f + offsetY
        val renderScale = outputSide / cropSize
        return AvatarCropRect(
            x = originX * renderScale,
            y = originY * renderScale,
            width = displayedWidth * renderScale,
            height = displayedHeight * renderScale,
        )
    }

    fun applyingZoomStep(delta: Float): AvatarCropGeometry {
        val nextScale = clampedScale(scale + delta)
        val offset = clampedOffset(offsetX, offsetY, nextScale)
        return copy(scale = nextScale, offsetX = offset.width, offsetY = offset.height)
    }

    fun applyingPan(deltaX: Float, deltaY: Float): AvatarCropGeometry {
        val offset = clampedOffset(offsetX + deltaX, offsetY + deltaY)
        return copy(offsetX = offset.width, offsetY = offset.height)
    }

    fun applyingLive(pinchDelta: Float, dragX: Float, dragY: Float): AvatarCropGeometry {
        val live = liveTransform(pinchDelta, dragX, dragY)
        return copy(scale = live.scale, offsetX = live.offsetX, offsetY = live.offsetY)
    }

    fun withCropSize(cropSize: Float): AvatarCropGeometry {
        val next = copy(cropSize = cropSize)
        val offset = next.clampedOffset(next.offsetX, next.offsetY)
        return next.copy(offsetX = offset.width, offsetY = offset.height)
    }

    companion object {
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 4f
        const val COMPACT_MAX_CROP_SIZE = 300f
        const val REGULAR_MAX_CROP_SIZE = 480f
        const val CROP_MARGIN = 32f
        const val OUTPUT_SIDE = 512f
        const val DECODE_MAX_PIXEL_SIZE = 1024
        const val ZOOM_STEP = 0.25f
        const val PAN_STEP_FRACTION = 0.125f
        const val REGULAR_WIDTH_DP = 600f

        fun cropSize(availableWidth: Float, availableHeight: Float, isRegularWidth: Boolean): Float {
            val maxSide = if (isRegularWidth) REGULAR_MAX_CROP_SIZE else COMPACT_MAX_CROP_SIZE
            val shortest = minOf(availableWidth, availableHeight)
            val fitted = minOf(maxSide, shortest - CROP_MARGIN * 2f)
            return maxOf(fitted, 1f)
        }
    }
}

data class AvatarCropOffset(val width: Float, val height: Float)

data class AvatarCropLiveTransform(val scale: Float, val offsetX: Float, val offsetY: Float)

data class AvatarCropRect(val x: Float, val y: Float, val width: Float, val height: Float)

const val AVATAR_MAX_DIMENSION: Int = 512
const val AVATAR_JPEG_QUALITY: Int = 80
private const val PNG_QUALITY = 100

fun processAvatarImage(bytes: ByteArray): ByteArray? {
    val source = decodeSoftwareBitmap(bytes, maxLongestEdge = AVATAR_MAX_DIMENSION) ?: return null
    return try {
        val scaled = downscale(source, AVATAR_MAX_DIMENSION)
        try {
            encodeJpeg(scaled)
        } finally {
            if (scaled !== source) scaled.recycle()
        }
    } finally {
        source.recycle()
    }
}

fun downsampleAvatarForCrop(
    bytes: ByteArray,
    maxPixelSize: Int = AvatarCropGeometry.DECODE_MAX_PIXEL_SIZE,
): ByteArray? {
    val decoded = decodeSoftwareBitmap(bytes, maxLongestEdge = maxPixelSize) ?: return null
    return try {
        val scaled = downscale(decoded, maxPixelSize)
        try {
            ByteArrayOutputStream().use { stream ->
                scaled.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, stream)
                stream.toByteArray()
            }
        } finally {
            if (scaled !== decoded) scaled.recycle()
        }
    } finally {
        decoded.recycle()
    }
}

fun cropAvatarImage(bytes: ByteArray, geometry: AvatarCropGeometry): ByteArray? {
    if (bytes.isEmpty()) return null
    val source = decodeSoftwareBitmap(bytes) ?: return null
    return try {
        val side = AvatarCropGeometry.OUTPUT_SIDE.roundToInt()
        val output = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val rect = geometry.imageDrawRect(AvatarCropGeometry.OUTPUT_SIDE)
        val dest = RectF(rect.x, rect.y, rect.x + rect.width, rect.y + rect.height)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        Canvas(output).drawBitmap(source, null, dest, paint)
        try {
            encodeJpeg(output)
        } finally {
            output.recycle()
        }
    } finally {
        source.recycle()
    }
}

fun decodeAvatarImage(bytes: ByteArray): ImageBitmap? {
    if (bytes.isEmpty()) return null
    return decodeSoftwareBitmap(bytes)?.asImageBitmap()
}

private fun fittedEdge(width: Int, height: Int, maxSide: Int): PixelSize? {
    val longest = maxOf(width, height)
    if (width <= 0 || height <= 0 || longest <= maxSide) return null
    val scale = maxSide.toDouble() / longest
    return PixelSize(
        width = (width * scale).roundToInt().coerceAtLeast(1),
        height = (height * scale).roundToInt().coerceAtLeast(1),
    )
}

private fun downscale(bitmap: Bitmap, maxSide: Int): Bitmap {
    val fitted = fittedEdge(bitmap.width, bitmap.height, maxSide) ?: return bitmap
    return Bitmap.createScaledBitmap(bitmap, fitted.width, fitted.height, true)
}

private fun encodeJpeg(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().use { stream ->
    bitmap.compress(Bitmap.CompressFormat.JPEG, AVATAR_JPEG_QUALITY, stream)
    stream.toByteArray()
}

private class PixelSize(val width: Int, val height: Int)

@Immutable
data class IdentityGamut(val hueAnchors: List<Double>, val saturation: ClosedFloatingPointRange<Double>) {
    val sortedAnchors: List<Double> get() = hueAnchors.sorted()

    fun colorForName(
        name: String,
        backgroundLuminances: List<Double>,
        highContrast: Boolean,
        atHue: Double? = null,
        atVariety: Double? = null,
    ): RgbColor {
        val resolved = resolve(name, backgroundLuminances, highContrast, atHue, atVariety)
        return hsbToRgb(resolved.hue, resolved.saturation, resolved.brightness)
    }

    fun distinctAnchorHues(names: List<String>): List<Double> {
        val anchors = sortedAnchors
        val taken = mutableSetOf<Int>()
        return names.map { name ->
            var index = (fnv1a(name) % anchors.size.toULong()).toInt()
            while (taken.contains(index)) {
                index = (index + 1) % anchors.size
            }
            taken.add(index)
            anchors[index]
        }
    }

    fun resolve(
        name: String,
        backgroundLuminances: List<Double>,
        highContrast: Boolean,
        atHue: Double? = null,
        atVariety: Double? = null,
    ): Hsb {
        val seed = fnv1a(name)
        val hue = atHue ?: hueFor(seed)
        val baseSaturation = pickSaturation(seed)
        val varietyFraction = atVariety ?: fraction(seed, VARIETY_SHIFT)
        val baseFloor = if (highContrast) WcagContrast.INCREASED_CONTRAST_FLOOR else WcagContrast.AA_FLOOR
        val floor = baseFloor + CONTRAST_SAFETY_MARGIN

        val backgrounds = backgroundLuminances.ifEmpty { listOf(1.0) }
        val darkText = (backgrounds.minOrNull() ?: 1.0) >= APPEARANCE_MIDPOINT_LUMINANCE

        return if (darkText) {
            val bindingBackground = backgrounds.minOrNull() ?: 1.0
            val maxLuminance = (bindingBackground + CONTRAST_FLARE) / floor - CONTRAST_FLARE
            val safeMax = maxOf(maxLuminance, 0.0)
            val targetLuminance = safeMax * (DARK_VARIETY_FLOOR + (1 - DARK_VARIETY_FLOOR) * varietyFraction)
            Hsb(hue, baseSaturation, brightnessFor(targetLuminance, hue, baseSaturation))
        } else {
            val bindingBackground = backgrounds.maxOrNull() ?: 0.0
            val requiredLuminance = maxOf(floor * (bindingBackground + CONTRAST_FLARE) - CONTRAST_FLARE, 0.0)
            var saturation = baseSaturation
            while (saturation > SATURATION_REACH_FLOOR &&
                luminance(hue, saturation, 1.0) < requiredLuminance
            ) {
                saturation = maxOf(SATURATION_REACH_FLOOR, saturation - SATURATION_RELAX_STEP)
            }
            val reachableMax = luminance(hue, saturation, 1.0)
            val ceiling = maxOf(requiredLuminance, minOf(reachableMax, LIGHT_LUMINANCE_CAP))
            val varied = requiredLuminance + (ceiling - requiredLuminance) * varietyFraction
            val targetLuminance = minOf(varied, reachableMax)
            Hsb(hue, saturation, brightnessFor(targetLuminance, hue, saturation))
        }
    }

    private fun hueFor(seed: ULong): Double {
        val sorted = hueAnchors.sorted()
        val index = (seed % sorted.size.toULong()).toInt()
        val anchor = sorted[index]
        val next = sorted[(index + 1) % sorted.size]
        val prev = sorted[(index - 1 + sorted.size) % sorted.size]
        val gapNext = circularGap(anchor, next)
        val gapPrev = circularGap(prev, anchor)
        val fraction = fraction(seed, HUE_JITTER_SHIFT) * 2 - 1
        val jitter = if (fraction >= 0) fraction * gapNext / 2 else fraction * gapPrev / 2
        val shifted = anchor + jitter
        return shifted % DEGREES_PER_CIRCLE + if (shifted < 0) DEGREES_PER_CIRCLE else 0.0
    }

    private fun pickSaturation(seed: ULong): Double =
        saturation.start + (saturation.endInclusive - saturation.start) * fraction(seed, SATURATION_SHIFT)

    private fun brightnessFor(target: Double, hue: Double, saturation: Double): Double {
        var low = 0.0
        var high = 1.0
        repeat(BRIGHTNESS_SEARCH_ITERATIONS) {
            val mid = (low + high) / 2
            if (luminance(hue, saturation, mid) < target) low = mid else high = mid
        }
        return (low + high) / 2
    }

    private fun luminance(hue: Double, saturation: Double, brightness: Double): Double {
        val rgb = hsbToRgb(hue, saturation, brightness)
        return WcagContrast.relativeLuminance(rgb.red, rgb.green, rgb.blue)
    }

    companion object {
        private const val DEGREES_PER_CIRCLE = 360.0
        private const val DEGREES_PER_SECTOR = 60.0
        private const val HSB_SECTOR_COUNT = 6
        private const val HSB_SECTOR_RED = 0
        private const val HSB_SECTOR_YELLOW = 1
        private const val HSB_SECTOR_GREEN = 2
        private const val HSB_SECTOR_CYAN = 3
        private const val HSB_SECTOR_BLUE = 4

        private const val SATURATION_REACH_FLOOR = 0.0
        private const val SATURATION_RELAX_STEP = 0.04
        private const val DARK_VARIETY_FLOOR = 0.45
        private const val LIGHT_LUMINANCE_CAP = 0.86
        private const val CONTRAST_SAFETY_MARGIN = 0.35
        private const val BRIGHTNESS_SEARCH_ITERATIONS = 24
        private const val APPEARANCE_MIDPOINT_LUMINANCE = 0.3
        private const val CONTRAST_FLARE = 0.05

        const val CATEGORY_DARKEST_VARIETY = 0.0

        private const val FNV_OFFSET_BASIS = 0xCBF29CE484222325uL
        private const val FNV_PRIME = 0x100000001B3uL

        private const val HUE_JITTER_SHIFT = 16
        private const val SATURATION_SHIFT = 32
        private const val VARIETY_SHIFT = 48
        private const val FRACTION_BITS = 0xFFFFuL
        private const val BYTE_MASK = 0xFF

        fun glyphIsWhite(fillLuminance: Double): Boolean {
            val whiteContrast = (1.0 + CONTRAST_FLARE) / (fillLuminance + CONTRAST_FLARE)
            val blackContrast = (fillLuminance + CONTRAST_FLARE) / CONTRAST_FLARE
            return whiteContrast >= blackContrast
        }

        fun fnv1a(string: String): ULong {
            var hash = FNV_OFFSET_BASIS
            for (byte in string.encodeToByteArray()) {
                hash = hash xor (byte.toInt() and BYTE_MASK).toULong()
                hash *= FNV_PRIME
            }
            return hash
        }

        private fun fraction(seed: ULong, shift: Int): Double =
            ((seed shr shift) and FRACTION_BITS).toDouble() / FRACTION_BITS.toDouble()

        private fun circularGap(from: Double, to: Double): Double {
            val raw = (to - from) % DEGREES_PER_CIRCLE
            return if (raw <= 0) raw + DEGREES_PER_CIRCLE else raw
        }

        fun hsbToRgb(hue: Double, saturation: Double, brightness: Double): RgbColor {
            val h = hue.mod(DEGREES_PER_CIRCLE) / DEGREES_PER_SECTOR
            val sector = h.toInt() % HSB_SECTOR_COUNT
            val fraction = h - h.toInt()
            val p = brightness * (1 - saturation)
            val q = brightness * (1 - fraction * saturation)
            val t = brightness * (1 - (1 - fraction) * saturation)
            return when (sector) {
                HSB_SECTOR_RED -> RgbColor(brightness, t, p)
                HSB_SECTOR_YELLOW -> RgbColor(q, brightness, p)
                HSB_SECTOR_GREEN -> RgbColor(p, brightness, t)
                HSB_SECTOR_CYAN -> RgbColor(p, q, brightness)
                HSB_SECTOR_BLUE -> RgbColor(t, p, brightness)
                else -> RgbColor(brightness, p, q)
            }
        }
    }
}

data class Hsb(val hue: Double, val saturation: Double, val brightness: Double)
