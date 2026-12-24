package one.meshcore.mcoimg

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class MCOImageTransportTest {
    private val appPayload = Base64.getDecoder().decode("E3oBjQBCvgE=")
    private val sampleText = "im3:g/5WjAL`NA"

    @Test
    fun textAndPayloadRoundTripAcrossVersionsAndEncodeDataField() {
        assertContentEquals(appPayload, MCOImageCodec.appPayload(sampleText))
        assertEquals(sampleText, MCOImageCodec.text(appPayload))
        assertEquals(MCOImageContent.Unsupported, MCOImageCodec.content("im5:AAAA"))

        val nameBytes = "Peer:名".encodeToByteArray()
        val expected = byteArrayOf(nameBytes.size.toByte()) + nameBytes + appPayload
        assertContentEquals(expected, MCOImageTransport.dataField(sampleText, "Peer:名"))
        assertTrue(MCOImageTransport.encode(sampleText, "Peer:名").size > nameBytes.size)
    }

    @Test
    fun channelAppPayloadWrapsV3IntoV4AndRefreshNonceChangesByte() {
        val v4Payload = MCOImageCodec.channelAppPayload(sampleText)
        assertEquals(MCOImageCodec.V4_SUBTYPE, v4Payload[0].toInt() and 0xFF)
        val v4Text = MCOImageCodec.text(v4Payload)
        assertTrue(v4Text.startsWith("im4:"))
        val content = MCOImageCodec.content(v4Text)
        val doc = assertIs<MCOImageContent.Document>(content)
        val raster = assertIs<MCOImageFigure.Raster>(doc.document.figures.single())
        assertEquals(
            MCOImageV3Codec.decodeBody(appPayload.copyOfRange(1, appPayload.size)),
            raster.image,
        )

        val originalNonce = appPayload[1].toInt() and 0xFF
        val refreshedText = MCOImageCodec.refreshNonce(sampleText, randomByte = { originalNonce })
        val refreshedPayload = MCOImageCodec.appPayload(refreshedText)
        assertNotEquals(originalNonce, refreshedPayload[1].toInt() and 0xFF)
    }
}

class MCOImageV3CodecTest {
    private val profileNames =
        listOf(
            "mono",
            "master4",
            "master8",
            "master16",
            "master32",
            "master64",
            "grayscale16",
            "grayscale32",
            "grayscale8",
            "dynamicGlobal8",
            "dynamicGlobal16",
            "dynamicGlobal32",
            "dynamicGlobal64",
            "dynamicGlobal128",
            "dynamicGlobal256",
            "dynamicGlobal512",
        )

    private data class V3Fixture(val name: String, val bodyBase64: String, val text: String, val image: MCOImageRaster)

    private fun loadFixtures(): List<V3Fixture> {
        val fixturesDir = File(requireNotNull(System.getProperty("mc1.mcoimgFixturesDir")))
        val file = fixturesDir.resolve("v3-upstream-decoder.json")
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        return root.getValue("fixtures").jsonArray.map { element ->
            val obj = element.jsonObject
            val profileName = obj.getValue("paletteProfile").jsonPrimitive.content
            val profile = profileNames.indexOf(profileName)
            val transparent = obj["transparentColor"]?.jsonPrimitive?.intOrNull
            val pixels = obj.getValue("pixels").jsonArray.map { it.jsonPrimitive.int }
            V3Fixture(
                name = obj.getValue("name").jsonPrimitive.content,
                bodyBase64 = obj.getValue("bodyBase64").jsonPrimitive.content,
                text = obj.getValue("text").jsonPrimitive.content,
                image =
                MCOImageRaster(
                    width = obj.getValue("width").jsonPrimitive.int,
                    height = obj.getValue("height").jsonPrimitive.int,
                    profile = profile,
                    pixels = pixels,
                    transparentColor = transparent,
                ),
            )
        }
    }

    @Test
    fun decodesAllUpstreamContainersAndAlgorithms() {
        val fixtures = loadFixtures()
        assertEquals(39, fixtures.size)
        for (fixture in fixtures) {
            val body = Base64.getDecoder().decode(fixture.bodyBase64)
            assertEquals(fixture.image, MCOImageV3Codec.decodeBody(body), fixture.name)
            assertEquals(
                fixture.image,
                MCOImageV3Codec.decodeBodyWithoutPacketNonce(body.copyOfRange(1, body.size)),
                fixture.name,
            )
            assertContentEquals(
                byteArrayOf(0x13) + body,
                MCOImageCodec.appPayload(fixture.text),
                fixture.name,
            )
        }
    }

    @Test
    fun encodingPreservesPixelsAcrossProfilesAndNonces() {
        for (profile in 0 until MCOImagePalette.PROFILE_COUNT) {
            val refs = MCOImagePalette.profileReferences(profile)
            val pixels = List(256) { i -> refs[(i % 16 + i / 16) % refs.size] }
            val image =
                MCOImageRaster(
                    width = 16,
                    height = 16,
                    profile = profile,
                    pixels = pixels,
                    transparentColor = refs.first(),
                )
            val first = MCOImageV3Codec.encode(image, nonce = 0)
            val second = MCOImageV3Codec.encode(image, nonce = 255)
            assertEquals(0, first[0].toInt() and 0xFF)
            assertEquals(255, second[0].toInt() and 0xFF)
            assertEquals(image, MCOImageV3Codec.decodeBody(first))
            assertEquals(image, MCOImageV3Codec.decodeBody(second))
        }
    }

    @Test
    fun truncationAndTrailingBytesDoNotRenderPartialImage() {
        for (fixture in loadFixtures()) {
            val body = Base64.getDecoder().decode(fixture.bodyBase64)
            for (count in 0 until body.size) {
                assertFailsWith<MCOImageCodecException>(fixture.name) {
                    MCOImageV3Codec.decodeBody(body.copyOfRange(0, count))
                }
            }
            assertFailsWith<MCOImageCodecException.Damaged>(fixture.name) {
                MCOImageV3Codec.decodeBody(body + byteArrayOf(0))
            }
        }
    }

    @Test
    fun distinguishesUnknownAlgorithmsFromDamagedGeometryAndPadding() {
        assertFailsWith<MCOImageCodecException.Unsupported> {
            MCOImageV3Codec.decodeBody(byteArrayOf(0, 0, 0, 31))
        }
        val noncanonical = MCOImageBitWriter()
        noncanonical.write(0, 8)
        noncanonical.write(0, 8)
        noncanonical.write(1, 2)
        noncanonical.write(3, 5)
        noncanonical.write(3, 5)
        noncanonical.write(192, 8)
        assertFailsWith<MCOImageCodecException.Damaged> {
            MCOImageV3Codec.decodeBody(noncanonical.data)
        }
        val solid = MCOImageRaster(width = 1, height = 1, profile = 15, pixels = listOf(511))
        val corruptPadding = MCOImageV3Codec.encode(solid, nonce = 0).copyOf()
        corruptPadding[corruptPadding.lastIndex] =
            (corruptPadding[corruptPadding.lastIndex].toInt() or 128).toByte()
        assertFailsWith<MCOImageCodecException.Damaged> {
            MCOImageV3Codec.decodeBody(corruptPadding)
        }
    }

    @Test
    fun rejectsInvalidPixelReferencesAndDimensions() {
        val invalid =
            listOf(
                MCOImageRaster(width = 0, height = 1, profile = 0, pixels = emptyList()),
                MCOImageRaster(width = 257, height = 1, profile = 0, pixels = List(257) { 0 }),
                MCOImageRaster(width = 1, height = 1, profile = 16, pixels = listOf(0)),
                MCOImageRaster(width = 1, height = 1, profile = 9, pixels = listOf(1)),
                MCOImageRaster(width = 2, height = 2, profile = 0, pixels = listOf(0)),
            )
        for (image in invalid) {
            assertFailsWith<MCOImageCodecException.Damaged> {
                MCOImageV3Codec.encode(image, nonce = 0)
            }
        }
        assertFailsWith<MCOImageCodecException.Damaged> {
            MCOImageCodec.appPayload("im3:A\\")
        }
    }

    @Test
    fun dynamicProfilesUseGlobal512ReferencesAndExactPaletteColors() {
        for (profile in 0 until MCOImagePalette.PROFILE_COUNT) {
            val references = MCOImagePalette.profileReferences(profile)
            assertEquals(references.size, MCOImagePalette.colors(profile).size)
            references.forEachIndexed { stored, ref ->
                assertEquals(ref, MCOImagePalette.refFromStored(stored, profile))
                assertEquals(stored, MCOImagePalette.storedFromRef(ref, profile))
            }
            assertEquals(0xFFFFFF, MCOImagePalette.color(MCOImagePalette.WHITE, profile))
            assertEquals(0, MCOImagePalette.color(MCOImagePalette.black(profile), profile))
        }
        assertContentEquals(MCOImagePalette.colors(2), MCOImagePalette.colors(9))
        assertContentEquals(MCOImagePalette.colors(3), MCOImagePalette.colors(10))
        assertContentEquals(MCOImagePalette.colors(4), MCOImagePalette.colors(11))
        assertContentEquals(MCOImagePalette.colors(5), MCOImagePalette.colors(12))
    }
}

class MCOTextCodecTest {
    @Test
    fun frozenGenerationZeroReferenceVectors() {
        val fixturesDir = File(requireNotNull(System.getProperty("mc1.servicesFixturesDir")))
        val file = fixturesDir.resolve("MCOTextFixtures.json")
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        val fixtures = root.getValue("fixtures").jsonArray
        assertEquals(17, fixtures.size)
        for (element in fixtures) {
            val fixture = element.jsonObject
            val encoded = fixture.getValue("dataBase64").jsonPrimitive.content
            val data = Base64.getDecoder().decode(encoded)
            val bitLength = fixture.getValue("bitLength").jsonPrimitive.int
            val expected = fixture.getValue("text").jsonPrimitive.content
            assertEquals(expected, MCOTextCodec.decode(data, bitLength))
        }
    }

    @Test
    fun rawUtf8DoesNotRequireKnownModelGeneration() {
        val bits = listOf(0, 0, 1, 0, 0, 1, 1, 1, 1, 0, 0, 1, 0, 0, 0, 0)
        val header = packBits(bits)
        val payload = header + "Help".encodeToByteArray()
        assertEquals("Help", MCOTextCodec.decode(payload, bitLength = 48))
    }

    @Test
    fun rejectsPendingShiftAndInvalidUtf8() {
        val shift = listOf(0, 0, 1, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 1, 1, 1, 0)
        assertFailsWith<MCOImageCodecException.Damaged> {
            MCOTextCodec.decode(packBits(shift), bitLength = shift.size)
        }
        assertFailsWith<MCOImageCodecException.Damaged> {
            MCOTextCodec.decode(byteArrayOf(0x23, 0x90.toByte(), 0xFF.toByte()), bitLength = 24)
        }
    }

    private fun packBits(bits: List<Int>): ByteArray {
        val bytes = ByteArray((bits.size + 7) / 8)
        bits.forEachIndexed { index, bit ->
            if (bit != 0) {
                val i = index / 8
                bytes[i] = (bytes[i].toInt() or (1 shl (7 - (index % 8)))).toByte()
            }
        }
        return bytes
    }
}
