package one.meshcore.chat.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import one.meshcore.avatar.decodeSoftwareBitmap
import java.io.ByteArrayOutputStream

internal const val MESSAGE_IMAGE_MAX_PIXEL_SIZE: Int = 900

internal class DisplayPixelSize(val width: Int, val height: Int)

internal fun messageImageSampleSize(width: Int, height: Int, maxPixel: Int = MESSAGE_IMAGE_MAX_PIXEL_SIZE): Int {
    if (width <= 0 || height <= 0 || maxPixel <= 0) return 1
    var sample = 1
    while (sampleCanGrow(sample) && longestEdgeExceeds(width, height, sample, maxPixel)) {
        sample *= 2
    }
    return sample
}

internal fun displayScaleDown(
    width: Int,
    height: Int,
    maxPixel: Int = MESSAGE_IMAGE_MAX_PIXEL_SIZE,
): DisplayPixelSize? {
    val longest = maxOf(width, height)
    if (width <= 0 || height <= 0 || longest <= maxPixel) return null
    val scale = maxPixel.toFloat() / longest.toFloat()
    return DisplayPixelSize(
        width = (width * scale).toInt().coerceAtLeast(1),
        height = (height * scale).toInt().coerceAtLeast(1),
    )
}

private fun sampleCanGrow(sample: Int): Boolean = sample <= Int.MAX_VALUE / 2

private fun longestEdgeExceeds(width: Int, height: Int, sample: Int, maxPixel: Int): Boolean {
    val widthOver = width / sample > maxPixel
    val heightOver = height / sample > maxPixel
    return widthOver || heightOver
}

fun decodePreviewImageBytes(bytes: ByteArray): ImageBitmap? {
    val decoded = boundedUprightBitmap(bytes) ?: return null
    return decoded.asImageBitmap()
}

private fun boundedUprightBitmap(bytes: ByteArray): Bitmap? {
    val upright = decodeSoftwareBitmap(bytes) { width, height ->
        messageImageSampleSize(width, height)
    } ?: return null
    return scaleDownToDisplayCap(upright)
}

private fun scaleDownToDisplayCap(decoded: Bitmap): Bitmap {
    val target = displayScaleDown(decoded.width, decoded.height) ?: return decoded
    val scaled = Bitmap.createScaledBitmap(decoded, target.width, target.height, true)
    if (scaled !== decoded) decoded.recycle()
    return scaled
}

fun encodeImageBitmapPng(bitmap: ImageBitmap): ByteArray? {
    val out = ByteArrayOutputStream()
    val ok = bitmap.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, out)
    return if (ok) out.toByteArray() else null
}

private const val PNG_QUALITY = 100
