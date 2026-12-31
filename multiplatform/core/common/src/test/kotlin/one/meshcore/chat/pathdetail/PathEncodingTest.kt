package one.meshcore.chat.pathdetail

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PathEncodingTest {
    @Test
    fun decodeModeZeroIsOneByteHashes() {
        val decoded = PathEncoding.decodePathLen(0x05)
        assertEquals(1, decoded?.hashSize)
        assertEquals(5, decoded?.hopCount)
        assertEquals(5, decoded?.byteLength)
    }

    @Test
    fun decodeModeOneIsTwoByteHashes() {
        val decoded = PathEncoding.decodePathLen(0x43)
        assertEquals(2, decoded?.hashSize)
        assertEquals(3, decoded?.hopCount)
        assertEquals(6, decoded?.byteLength)
    }

    @Test
    fun decodeModeTwoIsThreeByteHashes() {
        val decoded = PathEncoding.decodePathLen(0x82)
        assertEquals(3, decoded?.hashSize)
        assertEquals(2, decoded?.hopCount)
        assertEquals(6, decoded?.byteLength)
    }

    @Test
    fun reservedModeThreeDecodesToNull() {
        assertNull(PathEncoding.decodePathLen(0xC0))
        assertNull(PathEncoding.decodePathLen(0xFF))
    }

    @Test
    fun encodeIsTheInverseOfDecode() {
        for (hashSize in 1..3) {
            val maxHops = minOf(PathEncoding.MAX_HOP_COUNT, PathEncoding.MAX_PATH_BYTES / hashSize)
            for (hopCount in intArrayOf(0, 1, 7, maxHops)) {
                val encoded = PathEncoding.encodePathLen(hashSize, hopCount)
                val decoded = PathEncoding.decodePathLen(encoded)
                assertEquals(hashSize, decoded?.hashSize)
                assertEquals(hopCount, decoded?.hopCount)
            }
        }
    }

    @Test
    fun pathEncodingEnforcesSixtyFourByteCap() {
        val accepted = PathEncoding.encodePathLen(hashSize = 3, hopCount = 21)
        assertEquals(PathLenDecoded(hashSize = 3, hopCount = 21, byteLength = 63), PathEncoding.decodePathLen(accepted))
        assertEquals(
            PathLenDecoded(hashSize = 3, hopCount = 21, byteLength = 63),
            PathEncoding.decodePathLen(PathEncoding.encodePathLen(hashSize = 3, hopCount = 22)),
        )
        assertFailsWith<uniffi.mc1_codecs.PathEncodingException.TooManyHops> {
            PathEncoding.tryEncodePathLen(hashSize = 3, hopCount = 22)
        }
        assertNull(PathEncoding.decodePathLen((2 shl 6) or 22))
        assertEquals(2, PathEncoding.pathHashMode((2 shl 6) or 22))
        assertEquals(PathEncoding.RESERVED_HASH_MODE, PathEncoding.pathHashMode(0xC0))
    }

    @Test
    fun encodeClampsHopCountToMax() {
        val encoded = PathEncoding.encodePathLen(hashSize = 1, hopCount = 100)
        assertEquals(PathEncoding.MAX_HOP_COUNT, PathEncoding.decodePathLen(encoded)?.hopCount)
    }

    @Test
    fun pathHopsChunksByHashSize() {
        val bytes = byteArrayOf(0xA3.toByte(), 0x7F, 0x42)
        val hops = PathEncoding.pathHops(bytes, hashSize = 1)
        assertEquals(listOf("A3", "7F", "42"), hops.map { it.hex })
        assertTrue(hops[0].raw.contentEquals(byteArrayOf(0xA3.toByte())))
    }

    @Test
    fun pathHopsChunksTwoByteHashes() {
        val bytes = byteArrayOf(0xA3.toByte(), 0x7F, 0x42, 0x11)
        val hops = PathEncoding.pathHops(bytes, hashSize = 2)
        assertEquals(listOf("A37F", "4211"), hops.map { it.hex })
    }

    @Test
    fun pathHopsReturnsEmptyForNonPositiveHashSize() {
        assertTrue(PathEncoding.pathHops(byteArrayOf(1, 2, 3), hashSize = 0).isEmpty())
    }

    @Test
    fun pathHopsEmitsTrailingPartialChunk() {
        val bytes = byteArrayOf(0xA3.toByte(), 0x7F, 0x42)
        val hops = PathEncoding.pathHops(bytes, hashSize = 2)
        assertEquals(listOf("A37F", "42"), hops.map { it.hex })
    }

    @Test
    fun constantsMatchTheProtocol() {
        assertEquals(2, PathEncoding.MAX_PATH_HASH_MODE)
        assertEquals(63, PathEncoding.MAX_HOP_COUNT)
        assertEquals(64, PathEncoding.MAX_PATH_BYTES)
    }

    @Test
    fun matchesCheckedInPathLenVectorsFixture() {
        val root = Json.parseToJsonElement(loadPathFixture("path/path-len-vectors.json")).jsonObject
        val decodeRows = root.getValue("decode").jsonArray
        assertTrue(decodeRows.isNotEmpty())
        for (row in decodeRows) {
            val obj = row.jsonObject
            val encoded = obj.getValue("encoded").jsonPrimitive.int
            val decoded = PathEncoding.decodePathLen(encoded)
            val expectedValid = obj.containsKey("hashSize") &&
                obj.getValue("byteLength").jsonPrimitive.int <= PathEncoding.MAX_PATH_BYTES
            if (expectedValid) {
                val actual = assertNotNull(decoded, "expected decode for ${obj["label"]}")
                assertEquals(obj.getValue("hashSize").jsonPrimitive.int, actual.hashSize)
                assertEquals(obj.getValue("hopCount").jsonPrimitive.int, actual.hopCount)
                assertEquals(obj.getValue("byteLength").jsonPrimitive.int, actual.byteLength)
            } else {
                assertNull(decoded, "expected null decode for ${obj["label"]}")
            }
        }
        val encodeRows = root.getValue("encode").jsonArray
        assertTrue(encodeRows.isNotEmpty())
        for (row in encodeRows) {
            val obj = row.jsonObject
            val hashSize = obj.getValue("hashSize").jsonPrimitive.int
            val rawHops = obj.getValue("hopCount").jsonPrimitive.int
            val hopCount = minOf(rawHops, PathEncoding.MAX_HOP_COUNT)
            if (hashSize * hopCount > PathEncoding.MAX_PATH_BYTES) {
                assertFailsWith<uniffi.mc1_codecs.PathEncodingException.TooManyHops>(
                    "expected reject for ${obj["label"]}",
                ) {
                    PathEncoding.tryEncodePathLen(hashSize = hashSize, hopCount = rawHops)
                }
                val expectedClamped = ((hashSize - 1) shl 6) or (PathEncoding.MAX_PATH_BYTES / hashSize)
                assertEquals(
                    expectedClamped,
                    PathEncoding.encodePathLen(hashSize = hashSize, hopCount = rawHops),
                    "clamped mismatch for ${obj["label"]}",
                )
            } else {
                val actual = PathEncoding.encodePathLen(
                    hashSize = hashSize,
                    hopCount = rawHops,
                )
                assertEquals(obj.getValue("encoded").jsonPrimitive.int, actual, "mismatch for ${obj["label"]}")
            }
        }
    }

    @Test
    fun matchesCheckedInPathLenTableFixture() {
        val root = Json.parseToJsonElement(loadPathFixture("path/path-len-table.json")).jsonObject
        assertEquals(root.getValue("maxPathHashMode").jsonPrimitive.int, PathEncoding.MAX_PATH_HASH_MODE)
        assertEquals(root.getValue("maxHopCount").jsonPrimitive.int, PathEncoding.MAX_HOP_COUNT)
        assertEquals(root.getValue("maxPathBytes").jsonPrimitive.int, PathEncoding.MAX_PATH_BYTES)

        val decodeRows = root.getValue("decode").jsonArray
        assertTrue(decodeRows.isNotEmpty())
        for (row in decodeRows) {
            val obj = row.jsonObject
            val encoded = obj.getValue("encoded").jsonPrimitive.int
            val decoded = PathEncoding.decodePathLen(encoded)
            val expectedValid = obj.containsKey("hashSize") &&
                obj.getValue("byteLength").jsonPrimitive.int <= PathEncoding.MAX_PATH_BYTES
            if (expectedValid) {
                val actual = assertNotNull(decoded, "expected decode for encoded=$encoded")
                assertEquals(obj.getValue("hashSize").jsonPrimitive.int, actual.hashSize)
                assertEquals(obj.getValue("hopCount").jsonPrimitive.int, actual.hopCount)
                assertEquals(obj.getValue("byteLength").jsonPrimitive.int, actual.byteLength)
            } else {
                assertNull(decoded, "expected null decode for encoded=$encoded")
            }
        }

        val encodeRows = root.getValue("encode").jsonArray
        assertTrue(encodeRows.isNotEmpty())
        for (row in encodeRows) {
            val obj = row.jsonObject
            val hashSize = obj.getValue("hashSize").jsonPrimitive.int
            val rawHops = obj.getValue("hopCount").jsonPrimitive.int
            val hopCount = minOf(rawHops, PathEncoding.MAX_HOP_COUNT)
            if (hashSize * hopCount > PathEncoding.MAX_PATH_BYTES) {
                assertFailsWith<uniffi.mc1_codecs.PathEncodingException.TooManyHops> {
                    PathEncoding.tryEncodePathLen(hashSize = hashSize, hopCount = rawHops)
                }
                val expectedClamped = ((hashSize - 1) shl 6) or (PathEncoding.MAX_PATH_BYTES / hashSize)
                assertEquals(
                    expectedClamped,
                    PathEncoding.encodePathLen(hashSize = hashSize, hopCount = rawHops),
                )
            } else {
                val actual = PathEncoding.encodePathLen(
                    hashSize = hashSize,
                    hopCount = rawHops,
                )
                assertEquals(obj.getValue("encoded").jsonPrimitive.int, actual)
            }
        }
    }

    private fun loadPathFixture(relativePath: String): String {
        val fromProp = System.getProperty("mc1.repoFixturesDir")
            ?.let { File(it, relativePath) }
            ?.takeIf { it.isFile }
        val candidates = listOf(
            File("fixtures/$relativePath"),
            File("../fixtures/$relativePath"),
            File("../../fixtures/$relativePath"),
            File("../../../fixtures/$relativePath"),
        )
        val file = fromProp
            ?: candidates.firstOrNull { it.isFile }
            ?: error("Could not locate fixtures/$relativePath from ${File(".").absolutePath}")
        return file.readText()
    }
}
