package one.meshcore.mcoimg

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MCOImageTransportTest {
    private val appPayload = Base64.getDecoder().decode("E3oBjQBCvgE=")
    private val sampleText = "im3:g/5WjAL`NA"

    @Test
    fun textDetectionAndDataFieldRoundTripThroughFfi() {
        assertTrue(MCOImageCodec.hasMCOImagePrefix(sampleText))
        assertTrue(MCOImageCodec.hasMCOImagePrefix("\u0085 $sampleText"))
        assertFalse(MCOImageCodec.hasMCOImagePrefix("hello world"))
        assertTrue(MCOImageCodec.isMCOImageText(sampleText))
        assertFalse(MCOImageCodec.isMCOImageText("im3:not base91!"))
        assertNull(MCOImageCodec.content("hello world"))
        assertEquals(MCOImageContent.Unsupported, MCOImageCodec.content("im5:AAAA"))
        assertEquals(MCOImageContent.Damaged, MCOImageCodec.content("im3:!!!!"))

        val name = "Peer:名"
        val nameBytes = name.encodeToByteArray()
        val expected = byteArrayOf(nameBytes.size.toByte()) + nameBytes + appPayload
        assertContentEquals(expected, MCOImageTransport.dataField(sampleText, name))
    }

    @Test
    fun encodeRasterCoversDirectChannelTextAndChannelDataTransports() {
        val raster = MCOImageRaster(
            width = 4,
            height = 4,
            profile = 2,
            pixels = shortArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 7, 6, 5, 4, 3, 2, 1, 0),
            transparentColor = 0,
        )
        val senderName = "Alice"
        val senderNameBytes = senderName.encodeToByteArray().size

        val direct = MCOImageCodec.encodeRaster(
            image = raster,
            transport = MCOImageRasterTransport.DIRECT,
            nonce = 7,
        )
        assertTrue(direct.text.startsWith("im3:"))
        assertEquals(direct.text.encodeToByteArray().size, direct.wireByteCount)
        val directDecoded = assertIs<MCOImageContent.Raster>(MCOImageCodec.content(direct.text))
        assertEquals(raster, directDecoded.image)
        assertEquals(raster.hashCode(), directDecoded.image.hashCode())

        val channelText = MCOImageCodec.encodeRaster(
            image = raster,
            transport = MCOImageRasterTransport.CHANNEL_TEXT,
            senderNameByteCount = senderNameBytes,
            nonce = 7,
        )
        assertEquals(direct.text, channelText.text)
        assertEquals(senderNameBytes + 2 + channelText.text.encodeToByteArray().size, channelText.wireByteCount)

        val channelData = MCOImageCodec.encodeRaster(
            image = raster,
            transport = MCOImageRasterTransport.CHANNEL_DATA,
            senderNameByteCount = senderNameBytes,
            nonce = 7,
        )
        assertTrue(channelData.text.startsWith("im4:"))
        assertEquals(MCOImageTransport.dataField(channelData.text, senderName).size, channelData.wireByteCount)
        val doc = assertIs<MCOImageContent.Document>(MCOImageCodec.content(channelData.text))
        val embedded = assertIs<MCOImageFigure.Raster>(doc.document.figures.single())
        assertEquals(raster, embedded.image)

        val refreshed = MCOImageCodec.refreshNonce(direct.text, randomByte = { 7 })
        assertNotEquals(direct.text, refreshed)
        val refreshedDecoded = assertIs<MCOImageContent.Raster>(MCOImageCodec.content(refreshed))
        assertEquals(raster, refreshedDecoded.image)
    }

    @Test
    fun encodeRasterRejectsInvalidGeometryAndProfile() {
        val invalid = listOf(
            MCOImageRaster(width = 0, height = 1, profile = 0, pixels = ShortArray(0)),
            MCOImageRaster(width = 257, height = 1, profile = 0, pixels = ShortArray(257)),
            MCOImageRaster(width = 1, height = 1, profile = 16, pixels = shortArrayOf(0)),
            MCOImageRaster(width = 2, height = 2, profile = 0, pixels = shortArrayOf(0)),
        )
        for (image in invalid) {
            assertFailsWith<MCOImageCodecException.Damaged> {
                MCOImageCodec.encodeRaster(image, MCOImageRasterTransport.DIRECT, nonce = 0)
            }
        }
    }

    @Test
    fun paletteUnpacksChromaticRgb24ChannelOrderAndCountsAcrossAllProfiles() {
        val expectedCounts = listOf(2, 4, 8, 16, 32, 64, 16, 32, 8, 8, 16, 32, 64, 128, 256, 512)
        for (profile in 0 until MCOImagePalette.PROFILE_COUNT) {
            assertEquals(expectedCounts[profile], MCOImagePalette.count(profile), "profile=$profile")
            assertEquals(0xFFFFFFFF.toInt(), MCOImagePalette.color(MCOImagePalette.WHITE, profile))
        }
        assertEquals(0, MCOImagePalette.count(-1))
        assertEquals(0, MCOImagePalette.count(MCOImagePalette.PROFILE_COUNT))

        assertEquals(0xFFFE2400.toInt(), MCOImagePalette.color(3, profile = 2))
        assertEquals(0xFFF1D100.toInt(), MCOImagePalette.color(4, profile = 2))
        assertEquals(0xFF3D69FF.toInt(), MCOImagePalette.color(6, profile = 2))
        assertEquals(0xFF7900FF.toInt(), MCOImagePalette.color(7, profile = 2))
        assertEquals(0xFFD11E01.toInt(), MCOImagePalette.color(3, profile = 3))
        assertEquals(0xFF7FDCFF.toInt(), MCOImagePalette.color(11, profile = 3))

        assertEquals(0xFFF1D3B3.toInt(), MCOImagePalette.color(1, profile = 15))
        assertEquals(0xFFFE2400.toInt(), MCOImagePalette.color(91, profile = 9))
        assertEquals(0xFF3D69FF.toInt(), MCOImagePalette.color(401, profile = 12))
        assertEquals(0xFF2F0064.toInt(), MCOImagePalette.color(511, profile = 15))

        assertEquals(0xFF000000.toInt(), MCOImagePalette.color(-1, profile = 2))
        assertEquals(0xFF000000.toInt(), MCOImagePalette.color(512, profile = 15))
        assertEquals(0xFF000000.toInt(), MCOImagePalette.color(0, profile = 16))
    }
}
