package one.meshcore.crypto

import one.meshcore.model.decodeHex
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class CryptoPrimitivesTest {
    @Test
    fun sha256MatchesNistVector() {
        val digest = sha256("abc".encodeToByteArray())
        assertContentEquals(
            requireNotNull(decodeHex("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")),
            digest,
        )
    }

    @Test
    fun secureRandomBytesReturnsRequestedLength() {
        assertEquals(0, secureRandomBytes(0).size)
        assertEquals(32, secureRandomBytes(32).size)
    }
}
