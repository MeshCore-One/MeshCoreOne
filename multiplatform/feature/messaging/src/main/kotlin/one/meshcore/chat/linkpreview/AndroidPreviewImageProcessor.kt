package one.meshcore.chat.linkpreview

import android.graphics.Bitmap
import one.meshcore.avatar.decodeSoftwareBitmap
import one.meshcore.chat.ImageDimensionReader
import java.io.ByteArrayOutputStream

object AndroidPreviewImageProcessor : PreviewImageProcessor {
    override fun fit(bytes: ByteArray): ByteArray? {
        if (ImageDimensionReader.read(bytes) == null) return null
        val bitmap = boundedDecode(bytes) ?: return null
        return try {
            fitToMaxSize(bitmap, PreviewImageProcessor.MAX_ENCODED_BYTES)
        } finally {
            bitmap.recycle()
        }
    }

    override fun fitIcon(bytes: ByteArray): ByteArray? {
        if (ImageDimensionReader.read(bytes) == null) return null
        val bitmap = decodeSoftwareBitmap(bytes, maxLongestEdge = PreviewImageProcessor.MAX_ICON_PIXEL_SIZE)
            ?: return null
        return try {
            fitToMaxSize(bitmap, PreviewImageProcessor.MAX_ICON_ENCODED_BYTES)
                .takeIf { it.size <= PreviewImageProcessor.MAX_ICON_ENCODED_BYTES }
        } finally {
            bitmap.recycle()
        }
    }

    private fun boundedDecode(bytes: ByteArray): Bitmap? = decodeSoftwareBitmap(bytes) { width, height ->
        PreviewImageProcessor.sampleSize(width, height)
    }

    private fun fitToMaxSize(bitmap: Bitmap, maxEncodedBytes: Int): ByteArray = PreviewImageProcessor.fitEncoded(
        width = bitmap.width,
        height = bitmap.height,
        encodeAtQuality = { quality -> encode(bitmap, quality) },
        encodeScaled = { scaledWidth, scaledHeight ->
            val scaled = Bitmap.createScaledBitmap(bitmap, scaledWidth, scaledHeight, true)
            try {
                encode(scaled, PreviewImageProcessor.INITIAL_JPEG_QUALITY)
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        },
        maxEncodedBytes = maxEncodedBytes,
    )

    private fun encode(bitmap: Bitmap, quality: Int): ByteArray = ByteArrayOutputStream().use { stream ->
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
        stream.toByteArray()
    }
}
