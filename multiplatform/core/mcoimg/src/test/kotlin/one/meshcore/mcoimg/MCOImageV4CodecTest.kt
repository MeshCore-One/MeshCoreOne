package one.meshcore.mcoimg

import uniffi.mc1_ffi.encodeBase91
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MCOImageV4CodecTest {
    private fun im4Text(body: ByteArray): String = "im4:${encodeBase91(body)}"

    @Test
    fun decodesEmptyVectorDocumentThroughFfiSeam() {
        val content = assertIs<MCOImageContent.Document>(
            MCOImageCodec.content(im4Text(byteArrayOf(0, 0, 0, 0))),
        )
        assertEquals(1, content.document.width)
        assertEquals(1, content.document.height)
        assertEquals(0, content.document.profile)
        assertTrue(content.document.figures.isEmpty())
    }

    @Test
    fun mapsReservedModeToUnsupportedAndTruncatedToDamaged() {
        assertIs<MCOImageContent.Document>(MCOImageCodec.content(im4Text(byteArrayOf(0, 0, 0, 0))))
        assertEquals(MCOImageContent.Unsupported, MCOImageCodec.content(im4Text(byteArrayOf(0, 2, 0))))
        assertEquals(MCOImageContent.Damaged, MCOImageCodec.content(im4Text(byteArrayOf(0))))
    }

    @Test
    fun decodesEmbeddedRasterDocumentThroughFfiSeam() {
        val raster = MCOImageRaster(
            width = 2,
            height = 2,
            profile = 2,
            pixels = shortArrayOf(0, 3, 6, 7),
        )
        val encoded = MCOImageCodec.encodeRaster(
            image = raster,
            transport = MCOImageRasterTransport.CHANNEL_DATA,
            nonce = 1,
        )
        val content = assertIs<MCOImageContent.Document>(MCOImageCodec.content(encoded.text))
        assertEquals(2, content.document.width)
        assertEquals(2, content.document.height)
        val nested = assertIs<MCOImageFigure.Raster>(content.document.figures.single())
        assertEquals(MCOImageV4Point(0, 0), nested.origin)
        assertEquals(raster, nested.image)
    }

    @Test
    fun decodesRawAppPayloadBytesDirectly() {
        val v4Payload = byteArrayOf(MCOImageCodec.V4_SUBTYPE.toByte(), 0, 0, 0, 0)
        val content = assertIs<MCOImageContent.Document>(MCOImageCodec.decodeBytes(v4Payload))
        assertEquals(1, content.document.width)
        assertEquals(1, content.document.height)
        assertTrue(content.document.figures.isEmpty())
        assertEquals(MCOImageContent.Damaged, MCOImageCodec.decodeBytes(byteArrayOf(MCOImageCodec.V4_SUBTYPE.toByte())))
    }
}
