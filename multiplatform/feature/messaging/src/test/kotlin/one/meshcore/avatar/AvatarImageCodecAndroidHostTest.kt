package one.meshcore.avatar

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.ExifInterface
import androidx.compose.ui.graphics.asAndroidBitmap
import one.meshcore.chat.ImageDimensionReader
import one.meshcore.chat.ImagePixelSize
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AvatarImageCodecAndroidHostTest {
    @Test
    fun undecodableBytesFailClosed() {
        val garbage = byteArrayOf(1, 2, 3)
        val geometry = squareGeometry(CROP_SIDE.toFloat())

        assertNull(processAvatarImage(garbage))
        assertNull(processAvatarImage(byteArrayOf()))
        assertNull(downsampleAvatarForCrop(garbage, maxPixelSize = DOWNSAMPLE_SIDE))
        assertNull(cropAvatarImage(garbage, geometry))
        assertNull(decodeAvatarImage(garbage))
    }

    @Test
    fun processingCapsTheLongestEdgeAndEncodesJpeg() {
        val processed = requireNotNull(processAvatarImage(solidPng(WIDE_WIDTH, WIDE_HEIGHT, Color.RED)))
        val decoded = requireNotNull(decodeAvatarImage(processed)).asAndroidBitmap()

        assertJpeg(processed)
        assertEquals(AVATAR_MAX_DIMENSION, decoded.width)
        assertEquals(AVATAR_MAX_DIMENSION / WIDE_ASPECT, decoded.height)
    }

    @Test
    fun processingLeavesASmallImageAtItsOwnSize() {
        val processed = requireNotNull(processAvatarImage(solidPng(SMALL_WIDTH, SMALL_HEIGHT, Color.RED)))
        val decoded = requireNotNull(decodeAvatarImage(processed)).asAndroidBitmap()

        assertEquals(SMALL_WIDTH, decoded.width)
        assertEquals(SMALL_HEIGHT, decoded.height)
    }

    @Test
    fun cropPreparationCapsTheLongestEdgeAndEncodesPng() {
        val prepared = requireNotNull(
            downsampleAvatarForCrop(solidPng(WIDE_WIDTH, WIDE_HEIGHT, Color.BLUE), DOWNSAMPLE_SIDE),
        )
        val decoded = requireNotNull(decodeAvatarImage(prepared)).asAndroidBitmap()

        assertPng(prepared)
        assertEquals(DOWNSAMPLE_SIDE, decoded.width)
        assertEquals(DOWNSAMPLE_SIDE / WIDE_ASPECT, decoded.height)
    }

    @Test
    fun cropPaintsTheSourceHalvesIntoTheSquareJpeg() {
        val source = splitPng(CROP_SIDE, CROP_SIDE)
        val cropped = requireNotNull(cropAvatarImage(source, squareGeometry(CROP_SIDE.toFloat())))
        val decoded = requireNotNull(decodeAvatarImage(cropped)).asAndroidBitmap()

        assertJpeg(cropped)
        assertEquals(AvatarCropGeometry.OUTPUT_SIDE.toInt(), decoded.width)
        assertEquals(AvatarCropGeometry.OUTPUT_SIDE.toInt(), decoded.height)
        assertRed(decoded.getPixel(LEFT_SAMPLE_X, OUTPUT_MID_Y))
        assertBlue(decoded.getPixel(RIGHT_SAMPLE_X, OUTPUT_MID_Y))
    }

    @Test
    fun rotatedJpegIsStoredUpright() {
        val processed = requireNotNull(
            processAvatarImage(orientedJpeg(ExifInterface.ORIENTATION_ROTATE_90)),
        )
        val decoded = requireNotNull(decodeAvatarImage(processed)).asAndroidBitmap()

        assertEquals(ORIENTED_HEIGHT, decoded.width)
        assertEquals(ORIENTED_WIDTH, decoded.height)
        assertRed(decoded.getPixel(ORIENTED_HEIGHT / 2, RED_BAND_Y))
        assertBlue(decoded.getPixel(ORIENTED_HEIGHT / 2, BLUE_BAND_Y))
    }

    @Test
    fun untaggedJpegKeepsItsStoredOrientation() {
        val processed = requireNotNull(
            processAvatarImage(orientedJpeg(ExifInterface.ORIENTATION_NORMAL)),
        )
        val decoded = requireNotNull(decodeAvatarImage(processed)).asAndroidBitmap()

        assertEquals(ORIENTED_WIDTH, decoded.width)
        assertEquals(ORIENTED_HEIGHT, decoded.height)
        assertRed(decoded.getPixel(RED_BAND_X, ORIENTED_HEIGHT / 2))
        assertBlue(decoded.getPixel(BLUE_BAND_X, ORIENTED_HEIGHT / 2))
    }

    @Test
    fun decodedBitmapIsSoftware() {
        val decoded = requireNotNull(decodeAvatarImage(solidPng(SMALL_WIDTH, SMALL_HEIGHT, Color.GREEN)))
        val bitmap = decoded.asAndroidBitmap()

        assertNotEquals(Bitmap.Config.HARDWARE, bitmap.config)
        assertEquals(SMALL_WIDTH, bitmap.width)
        assertEquals(SMALL_HEIGHT, bitmap.height)
    }

    @Test
    fun partialJpegHeaderStaysReadableWithoutADecode() {
        val partial = byteArrayOf(
            JPEG_MARKER,
            JPEG_SOI,
            JPEG_MARKER,
            JPEG_SOF0,
            0x00,
            SOF_LENGTH,
            SOF_PRECISION,
            SOF_HEIGHT_HIGH,
            SOF_HEIGHT_LOW,
            SOF_WIDTH_HIGH,
            SOF_WIDTH_LOW,
        )

        assertEquals(ImagePixelSize(PARTIAL_WIDTH, PARTIAL_HEIGHT), ImageDimensionReader.read(partial))
        assertNull(processAvatarImage(partial))
        assertNull(decodeAvatarImage(partial))
        assertNull(downsampleAvatarForCrop(partial, maxPixelSize = DOWNSAMPLE_SIDE))
        assertNull(cropAvatarImage(partial, squareGeometry(CROP_SIDE.toFloat())))
    }

    private fun squareGeometry(side: Float) = AvatarCropGeometry(
        cropSize = side,
        imageWidth = side,
        imageHeight = side,
    )

    private fun solidPng(width: Int, height: Int, color: Int): ByteArray = drawPng(width, height) { bitmap ->
        bitmap.eraseColor(color)
    }

    private fun splitPng(width: Int, height: Int): ByteArray = drawPng(width, height) { bitmap ->
        val canvas = Canvas(bitmap)
        val paint = Paint()
        paint.color = Color.RED
        canvas.drawRect(0f, 0f, width / 2f, height.toFloat(), paint)
        paint.color = Color.BLUE
        canvas.drawRect(width / 2f, 0f, width.toFloat(), height.toFloat(), paint)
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

    private fun orientedJpeg(orientation: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(ORIENTED_WIDTH, ORIENTED_HEIGHT, Bitmap.Config.ARGB_8888)
        val file = File.createTempFile("avatar-orientation", ".jpg")
        try {
            val canvas = Canvas(bitmap)
            val paint = Paint()
            paint.color = Color.RED
            canvas.drawRect(0f, 0f, RED_BAND_WIDTH.toFloat(), ORIENTED_HEIGHT.toFloat(), paint)
            paint.color = Color.BLUE
            canvas.drawRect(RED_BAND_WIDTH.toFloat(), 0f, ORIENTED_WIDTH.toFloat(), ORIENTED_HEIGHT.toFloat(), paint)
            val jpeg = ByteArrayOutputStream().use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_FIXTURE_QUALITY, stream))
                stream.toByteArray()
            }
            file.writeBytes(jpeg)
            ExifInterface(file.absolutePath).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                saveAttributes()
            }
            val saved = ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_UNDEFINED,
            )
            check(saved == orientation)
            return file.readBytes()
        } finally {
            bitmap.recycle()
            file.delete()
        }
    }

    private fun assertJpeg(bytes: ByteArray) {
        assertTrue(bytes.size > JPEG_MAGIC_LENGTH)
        assertEquals(JPEG_MARKER, bytes[0])
        assertEquals(JPEG_SOI, bytes[1])
    }

    private fun assertPng(bytes: ByteArray) {
        assertTrue(bytes.size > PNG_MAGIC_LENGTH)
        assertEquals(PNG_SIGNATURE_0, bytes[0])
        assertEquals(PNG_SIGNATURE_1, bytes[1])
        assertEquals(PNG_SIGNATURE_2, bytes[2])
        assertEquals(PNG_SIGNATURE_3, bytes[3])
    }

    private fun assertRed(pixel: Int) {
        assertTrue(Color.red(pixel) > CHANNEL_HIGH)
        assertTrue(Color.green(pixel) < CHANNEL_LOW)
        assertTrue(Color.blue(pixel) < CHANNEL_LOW)
    }

    private fun assertBlue(pixel: Int) {
        assertTrue(Color.blue(pixel) > CHANNEL_HIGH)
        assertTrue(Color.red(pixel) < CHANNEL_LOW)
        assertTrue(Color.green(pixel) < CHANNEL_LOW)
    }

    private companion object {
        const val WIDE_WIDTH = 1024
        const val WIDE_HEIGHT = 256
        const val WIDE_ASPECT = WIDE_WIDTH / WIDE_HEIGHT
        const val SMALL_WIDTH = 16
        const val SMALL_HEIGHT = 8
        const val DOWNSAMPLE_SIDE = 128
        const val CROP_SIDE = 64
        const val LEFT_SAMPLE_X = 80
        const val RIGHT_SAMPLE_X = 430
        const val OUTPUT_MID_Y = 256
        const val ORIENTED_WIDTH = 64
        const val ORIENTED_HEIGHT = 16
        const val RED_BAND_WIDTH = 8
        const val RED_BAND_X = 4
        const val RED_BAND_Y = 4
        const val BLUE_BAND_X = 40
        const val BLUE_BAND_Y = 40
        const val PNG_QUALITY = 100
        const val JPEG_FIXTURE_QUALITY = 100
        const val JPEG_MAGIC_LENGTH = 2
        const val PNG_MAGIC_LENGTH = 4
        const val CHANNEL_HIGH = 180
        const val CHANNEL_LOW = 80
        const val PARTIAL_WIDTH = 800
        const val PARTIAL_HEIGHT = 400
        const val JPEG_MARKER = 0xFF.toByte()
        const val JPEG_SOI = 0xD8.toByte()
        const val JPEG_SOF0 = 0xC0.toByte()
        const val SOF_LENGTH = 0x0B.toByte()
        const val SOF_PRECISION = 0x08.toByte()
        const val SOF_HEIGHT_HIGH = 0x01.toByte()
        const val SOF_HEIGHT_LOW = 0x90.toByte()
        const val SOF_WIDTH_HIGH = 0x03.toByte()
        const val SOF_WIDTH_LOW = 0x20.toByte()
        const val PNG_SIGNATURE_0 = 0x89.toByte()
        const val PNG_SIGNATURE_1 = 'P'.code.toByte()
        const val PNG_SIGNATURE_2 = 'N'.code.toByte()
        const val PNG_SIGNATURE_3 = 'G'.code.toByte()
    }
}
