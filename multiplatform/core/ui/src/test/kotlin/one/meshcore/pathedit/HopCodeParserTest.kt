package one.meshcore.pathedit

import one.meshcore.map.LatLng
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HopCodeParserTest {
    private fun resolveAx(hash: ByteArray): ResolvedNode? =
        if (hash.isNotEmpty() && (hash[0].toInt() and 0xF0) == 0xA0) {
            ResolvedNode(publicKey = PathEditFixtures.key(hash[0].toInt() and 0xFF), name = "Node")
        } else {
            null
        }

    private fun classify(input: String, existing: Set<List<Byte>> = emptySet(), capacity: Int? = 5) =
        HopCodeParser.classify(input, hashSize = 1, existingHashes = existing, remainingCapacity = capacity) {
            resolveAx(it)
        }

    @Test
    fun parseHexRequiresExactLength() {
        assertNull(HopCodeParser.parseHex("A1B2", hashSize = 1))
        assertNull(HopCodeParser.parseHex("A", hashSize = 1))
        assertNull(HopCodeParser.parseHex("GG", hashSize = 1))
        val ok = HopCodeParser.parseHex("A1", hashSize = 1)
        assertTrue(ok != null && ok.size == 1 && ok[0] == 0xA1.toByte())
    }

    @Test
    fun willAddForValidResolvableCode() {
        val result = classify("A1")
        assertEquals(1, result.size)
        val status = assertIs<HopCodeStatus.WillAdd>(result[0].status)
        assertEquals("A1", result[0].code)
        assertTrue(result[0].willBeAdded)
        assertContentEquals(byteArrayOf(0xA1.toByte()), status.hop.hashBytes)
    }

    @Test
    fun invalidFormatForWrongLengthOrNonHex() {
        assertIs<HopCodeStatus.InvalidFormat>(classify("ZZ")[0].status)
    }

    @Test
    fun notFoundForValidHexWithNoNode() {
        assertIs<HopCodeStatus.NotFound>(classify("B1")[0].status)
    }

    @Test
    fun alreadyInPathWhenPrefixExists() {
        val existing = setOf(byteArrayOf(0xA1.toByte()).toList())
        assertIs<HopCodeStatus.AlreadyInPath>(classify("A1", existing = existing)[0].status)
    }

    @Test
    fun pathFullOnceCapacityExhausted() {
        val result = classify("A1, A2", capacity = 1)
        assertIs<HopCodeStatus.WillAdd>(result[0].status)
        assertIs<HopCodeStatus.PathFull>(result[1].status)
    }

    @Test
    fun deDupPreservesFirstOccurrenceAndUppercases() {
        val result = classify(" a1 , A1 ")
        assertEquals(1, result.size)
        assertEquals("A1", result[0].code)
    }

    @Test
    fun runningPathSetGrowsAsCodesAdd() {
        val result = classify("A1, A2, A3", capacity = null)
        assertEquals(3, result.size)
        assertTrue(result.all { it.status is HopCodeStatus.WillAdd })
    }

    @Test
    fun unlimitedCapacityNeverReportsPathFull() {
        val result = classify("A1, A2", capacity = null)
        assertTrue(result.all { it.status is HopCodeStatus.WillAdd })
    }

    @Test
    fun bucketHopCodesSplitsEveryStatus() {
        val key = byteArrayOf(1, 2, 3)
        val withKey = PathHop(byteArrayOf(0xA1.toByte()), publicKey = key, resolvedName = "Node")
        val withoutKey = PathHop(byteArrayOf(0xA2.toByte()))
        val bucket = bucketHopCodes(
            listOf(
                HopCodeClassification("A1", HopCodeStatus.WillAdd(withKey)),
                HopCodeClassification("A2", HopCodeStatus.WillAdd(withoutKey)),
                HopCodeClassification("B1", HopCodeStatus.NotFound),
                HopCodeClassification("C1", HopCodeStatus.AlreadyInPath),
                HopCodeClassification("ZZ", HopCodeStatus.InvalidFormat),
                HopCodeClassification("D1", HopCodeStatus.PathFull),
            ),
        )
        assertEquals(listOf("A1", "A2"), bucket.result.added)
        assertEquals(listOf("B1"), bucket.result.notFound)
        assertEquals(listOf("C1"), bucket.result.alreadyInPath)
        assertEquals(listOf("ZZ"), bucket.result.invalidFormat)
        assertEquals(listOf(withKey, withoutKey), bucket.hops)
        assertEquals(1, bucket.recordKeys.size)
        assertContentEquals(key, bucket.recordKeys[0])
    }
}

class HopResolutionTest {
    @Test
    fun resolvePublicKeyReturnsNullWhenMultipleContactsSharePrefix() {
        val contacts = listOf(
            PathEditFixtures.contact(name = "A", publicKey = PathEditFixtures.key(0xA1, 0x00)),
            PathEditFixtures.contact(name = "B", publicKey = PathEditFixtures.key(0xA1, 0x01)),
        )
        assertNull(HopResolution.resolvePublicKey(byteArrayOf(0xA1.toByte()), contacts, emptyList()))
    }

    @Test
    fun resolvePublicKeyFallsThroughToDiscoveredWhenContactsHaveNoMatch() {
        val fullKey = PathEditFixtures.key(0xDD, 0xEE)
        val resolved = HopResolution.resolvePublicKey(
            byteArrayOf(0xDD.toByte()),
            contacts = emptyList(),
            discovered = listOf(PathEditFixtures.discovered(publicKey = fullKey)),
        )
        assertContentEquals(fullKey, resolved)
    }

    @Test
    fun resolvePublicKeyIgnoresDiscoveredWhenContactsAreAmbiguous() {
        val contacts = listOf(
            PathEditFixtures.contact(name = "A", publicKey = PathEditFixtures.key(0xA1, 0x00)),
            PathEditFixtures.contact(name = "B", publicKey = PathEditFixtures.key(0xA1, 0x01)),
        )
        val discovered = listOf(PathEditFixtures.discovered(publicKey = PathEditFixtures.key(0xA1, 0x02)))
        assertNull(HopResolution.resolvePublicKey(byteArrayOf(0xA1.toByte()), contacts, discovered))
    }

    @Test
    fun resolveNameReturnsDisplayNameOfUniqueMatch() {
        val contacts = listOf(PathEditFixtures.contact(name = "Hop1", publicKey = PathEditFixtures.key(0xA1)))
        assertEquals("Hop1", HopResolution.resolveName(byteArrayOf(0xA1.toByte()), contacts, emptyList()))
    }

    @Test
    fun resolveNameFallsThroughToDiscovered() {
        val discovered = listOf(PathEditFixtures.discovered(name = "Disc1", publicKey = PathEditFixtures.key(0xBB)))
        assertEquals("Disc1", HopResolution.resolveName(byteArrayOf(0xBB.toByte()), emptyList(), discovered))
    }

    @Test
    fun createPathHopResolvesPublicKeyAndNameForUniqueContact() {
        val fullKey = PathEditFixtures.key(0xA1, 0xB2, 0xC3)
        val contacts = listOf(PathEditFixtures.contact(name = "Hop1", publicKey = fullKey))
        val hop = HopResolution.createPathHop(byteArrayOf(0xA1.toByte()), contacts, emptyList())
        assertContentEquals(fullKey, hop.publicKey)
        assertEquals("Hop1", hop.resolvedName)
    }

    @Test
    fun createPathHopThenNormalizeReslicesResolvedHopToDeviceHashSize() {
        val fullKey = PathEditFixtures.key(0xA1, 0xB2, 0xC3)
        val contacts = listOf(PathEditFixtures.contact(name = "Hop1", publicKey = fullKey))
        val hop = HopResolution.createPathHop(byteArrayOf(0xA1.toByte(), 0xB2.toByte()), contacts, emptyList())
        val normalized = PathEditLogic.normalizeHop(hop, targetHashSize = 1)
        assertContentEquals(fullKey, normalized.publicKey)
        assertContentEquals(byteArrayOf(0xA1.toByte()), normalized.hashBytes)
    }

    @Test
    fun resolveLocationUsesADiscoveredOnlyNodesPosition() {
        val key = PathEditFixtures.key(0xC7)
        val discovered = listOf(PathEditFixtures.discovered(publicKey = key, location = LatLng(52.5, 13.4)))

        val located = HopResolution.resolveLocation(byteArrayOf(0xC7.toByte()), emptyList(), discovered)

        assertEquals(52.5, located?.latitude)
        assertEquals(13.4, located?.longitude)
    }

    @Test
    fun resolveLocationIgnoresADiscoveredNodeWithNoFix() {
        val key = PathEditFixtures.key(0xC8)
        val discovered = listOf(PathEditFixtures.discovered(publicKey = key))

        assertNull(HopResolution.resolveLocation(byteArrayOf(0xC8.toByte()), emptyList(), discovered))
    }
}
