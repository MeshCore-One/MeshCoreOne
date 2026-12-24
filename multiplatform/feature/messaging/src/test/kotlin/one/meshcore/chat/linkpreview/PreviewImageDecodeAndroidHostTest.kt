package one.meshcore.chat.linkpreview

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.graphics.asAndroidBitmap
import one.meshcore.avatar.decodeAvatarImage
import one.meshcore.chat.mcoimg.MCOImageTextRenderer
import one.meshcore.chat.ui.decodePreviewImageBytes
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.Random
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PreviewImageDecodeAndroidHostTest {
    @Test
    fun undecodableBytesFailClosed() {
        val garbage = byteArrayOf(1, 2, 3)

        assertNull(AndroidPreviewImageProcessor.fit(garbage))
        assertNull(decodePreviewImageBytes(garbage))
    }

    @Test
    fun scrapedPreviewKeepsThePowerOfTwoSample() {
        val wide = solidPng(BELOW_SAMPLE_WIDTH, SHORT_HEIGHT)
        val wider = solidPng(SAMPLED_WIDTH, SHORT_HEIGHT)
        val belowNextHalving = requireNotNull(AndroidPreviewImageProcessor.fit(wide))
        val sampled = requireNotNull(AndroidPreviewImageProcessor.fit(wider))

        assertEquals(BELOW_SAMPLE_WIDTH, decodedWidth(belowNextHalving))
        assertEquals(SAMPLED_WIDTH / SAMPLE_FACTOR, decodedWidth(sampled))
        assertJpeg(sampled)
    }

    @Test
    fun scrapedPreviewStaysWithinTheEncodedByteCap() {
        val noisy = noisyPng(NOISE_SIDE, NOISE_SIDE)
        val fitted = requireNotNull(AndroidPreviewImageProcessor.fit(noisy))

        assertJpeg(fitted)
        assertTrue(fitted.size <= PreviewImageProcessor.MAX_ENCODED_BYTES)
        assertTrue(decodedWidth(fitted) <= PreviewImageProcessor.MAX_PIXEL_SIZE)
    }

    @Test
    fun bubbleDecodeUsesTheMessageSampleThenStops() {
        val sampled = requireNotNull(decodePreviewImageBytes(solidPng(MESSAGE_WIDE, MESSAGE_SHORT))).asAndroidBitmap()
        val small = requireNotNull(decodePreviewImageBytes(solidPng(MESSAGE_SMALL, MESSAGE_SHORT))).asAndroidBitmap()

        assertEquals(MESSAGE_WIDE / SAMPLE_FACTOR, sampled.width)
        assertEquals(MESSAGE_SHORT / SAMPLE_FACTOR, sampled.height)
        assertEquals(MESSAGE_SMALL, small.width)
        assertEquals(MESSAGE_SHORT, small.height)
    }

    @Test
    fun fitIconDownsamplesTo96PxAnd32KbAndRejectsSvg() {
        val oversizedIcon = noisyPng(ICON_SOURCE_SIDE, ICON_SOURCE_SIDE)
        val fittedIcon = requireNotNull(AndroidPreviewImageProcessor.fitIcon(oversizedIcon))

        assertJpeg(fittedIcon)
        assertTrue(fittedIcon.size <= PreviewImageProcessor.MAX_ICON_ENCODED_BYTES)
        assertTrue(decodedWidth(fittedIcon) <= PreviewImageProcessor.MAX_ICON_PIXEL_SIZE)
        val svg = "<svg xmlns='http://www.w3.org/2000/svg'></svg>".encodeToByteArray()
        assertNull(AndroidPreviewImageProcessor.fitIcon(svg))
        assertNull(AndroidPreviewImageProcessor.fit(svg))
    }

    @Test
    fun wrappedLinesWrapsNarrowBoxesSurrogatePairsEmptyParagraphsAndClipsToCanvasHeight() {
        val narrowPaint = Paint().apply { textSize = 64f }
        val narrow = MCOImageTextRenderer.wrappedLines("ABCDEF", width = 1f, paint = narrowPaint)
        assertEquals(6, narrow.size)
        assertEquals("ABCDEF", narrow.joinToString(""))

        val emojiPaint = Paint().apply { textSize = 16f }
        val emoji = MCOImageTextRenderer.wrappedLines("🎉🚀🔥✨", width = 20f, paint = emojiPaint)
        assertTrue(emoji.isNotEmpty())
        assertEquals("🎉🚀🔥✨", emoji.joinToString(""))

        val standardPaint = Paint().apply { textSize = 12f }
        val paragraphs = MCOImageTextRenderer.wrappedLines("top\n\nbottom", width = 200f, paint = standardPaint)
        assertEquals(listOf("top", "", "bottom"), paragraphs)

        val clipPaint = Paint().apply { textSize = 10f }
        val clipped = MCOImageTextRenderer.wrappedLines(
            text = "one\ntwo\nthree\nfour\nfive",
            width = 200f,
            paint = clipPaint,
            originY = 0f,
            lineHeight = 12f,
            canvasHeight = 24f,
        )
        assertEquals(listOf("one", "two"), clipped)
    }

    private fun decodedWidth(bytes: ByteArray): Int {
        val bitmap = requireNotNull(decodeAvatarImage(bytes)).asAndroidBitmap()
        return bitmap.width
    }

    private fun solidPng(width: Int, height: Int): ByteArray = drawPng(width, height) { bitmap ->
        bitmap.eraseColor(Color.GREEN)
    }

    private fun noisyPng(width: Int, height: Int): ByteArray = drawPng(width, height) { bitmap ->
        val random = Random(NOISE_SEED)
        val pixels = IntArray(width * height) { random.nextInt() or OPAQUE }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
    }

    private fun drawPng(width: Int, height: Int, paint: (Bitmap) -> Unit): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            paint(bitmap)
            ByteArrayOutputStream().use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, stream))
                stream.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun assertJpeg(bytes: ByteArray) {
        assertTrue(bytes.size > JPEG_MAGIC_LENGTH)
        assertEquals(JPEG_MARKER, bytes[0])
        assertEquals(JPEG_SOI, bytes[1])
    }

    private companion object {
        const val BELOW_SAMPLE_WIDTH = 3000
        const val SAMPLED_WIDTH = 4000
        const val SHORT_HEIGHT = 32
        const val SAMPLE_FACTOR = 2
        const val NOISE_SIDE = 1024
        const val ICON_SOURCE_SIDE = 512
        const val NOISE_SEED = 1L
        const val MESSAGE_WIDE = 1000
        const val MESSAGE_SHORT = 40
        const val MESSAGE_SMALL = 100
        const val PNG_QUALITY = 100
        const val JPEG_MAGIC_LENGTH = 2
        const val JPEG_MARKER = 0xFF.toByte()
        const val JPEG_SOI = 0xD8.toByte()
        const val OPAQUE = 0xFF000000.toInt()
    }
}
