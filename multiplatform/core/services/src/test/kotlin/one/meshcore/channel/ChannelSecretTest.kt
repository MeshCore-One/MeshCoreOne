package one.meshcore.channel

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import one.meshcore.model.decodeHex
import one.meshcore.model.toUppercaseHex
import one.meshcore.room.RoomMessageDedup
import one.meshcore.testing.fixtures.loadRepoFixture
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ChannelSecretTest {
    private companion object {
        const val ZERO_SECRET_HEX = "00000000000000000000000000000000"
        const val PUBLIC_SECRET_HEX = "8B3387E9C5CDEA6AC9E5EDBAA115CD72"

        const val TEST_PASSPHRASE_HEX = "DD07B663EC5851EBE92C71FB0AD9BEF0"
        const val UNICODE_PASSPHRASE = "🔐 secure 密码"
        const val UNICODE_SECRET_HEX = "BA44E9D48F603D5B93F213B650F341F3"
        const val HASHTAG_TESTING_HEX = "FD5BFFBF2DDB9F85D0999C5036D7785B"

        fun bytes(hex: String): ByteArray = assertNotNull(decodeHex(hex))
    }

    @Test
    fun hashSecretProduces16ByteOutput() {
        assertEquals(ChannelSecret.SIZE_BYTES, ChannelSecret.hashSecret("test passphrase").size)
    }

    @Test
    fun hashSecretIsDeterministic() {
        assertContentEquals(ChannelSecret.hashSecret("same passphrase"), ChannelSecret.hashSecret("same passphrase"))
    }

    @Test
    fun hashSecretDiffersForDifferentInputs() {
        val one = ChannelSecret.hashSecret("passphrase one")
        val two = ChannelSecret.hashSecret("passphrase two")
        assertFalse(one.contentEquals(two))
    }

    @Test
    fun hashSecretHandlesEmptyStringWith16Zeros() {
        val secret = ChannelSecret.hashSecret("")
        assertEquals(ChannelSecret.SIZE_BYTES, secret.size)
        assertContentEquals(bytes(ZERO_SECRET_HEX), secret)
    }

    @Test
    fun hashSecretHandlesUnicode() {
        val secret = ChannelSecret.hashSecret(UNICODE_PASSPHRASE)
        assertEquals(ChannelSecret.SIZE_BYTES, secret.size)
        assertEquals(UNICODE_SECRET_HEX, secret.toUppercaseHex())
    }

    @Test
    fun hashSecretMatchesFrozenVector() {
        assertEquals(TEST_PASSPHRASE_HEX, ChannelSecret.hashSecret("test passphrase").toUppercaseHex())
    }

    @Test
    fun validateSecretAccepts16ByteSecrets() {
        assertTrue(ChannelSecret.validateSecret(ByteArray(ChannelSecret.SIZE_BYTES)))
    }

    @Test
    fun validateSecretRejectsWrongSizedSecrets() {
        assertFalse(ChannelSecret.validateSecret(ByteArray(ChannelSecret.SIZE_BYTES - 1)))
        assertFalse(ChannelSecret.validateSecret(ByteArray(ChannelSecret.SIZE_BYTES + 1)))
    }

    @Test
    fun isChannelConfiguredTrueForEmptyNameWithNonZeroSecret() {
        assertTrue(ChannelSecret.isChannelConfigured(name = "", secret = ByteArray(ChannelSecret.SIZE_BYTES) { 0x42 }))
    }

    @Test
    fun isChannelConfiguredFalseForEmptyNameWithZeroSecret() {
        assertFalse(ChannelSecret.isChannelConfigured(name = "", secret = ByteArray(ChannelSecret.SIZE_BYTES)))
    }

    @Test
    fun isChannelConfiguredTrueForNamedZeroSecretChannel() {
        assertTrue(ChannelSecret.isChannelConfigured(name = "Public", secret = ByteArray(ChannelSecret.SIZE_BYTES)))
    }

    @Test
    fun publicChannelSecretMatchesFrozenConstant() {
        assertEquals(PUBLIC_SECRET_HEX, ChannelSecret.publicChannelSecret().toUppercaseHex())
        assertEquals(ChannelSecret.SIZE_BYTES, ChannelSecret.publicChannelSecret().size)
        assertTrue(ChannelSecret.validateSecret(ChannelSecret.publicChannelSecret()))
    }

    @Test
    fun publicChannelSecretReturnsADefensiveCopy() {
        val first = ChannelSecret.publicChannelSecret()
        first[0] = 0
        assertEquals(PUBLIC_SECRET_HEX, ChannelSecret.publicChannelSecret().toUppercaseHex())
    }

    @Test
    fun hashtagChannelStringPrependsHash() {
        assertEquals("#mesh-testing", ChannelSecret.hashtagChannelString("mesh-testing"))
    }

    @Test
    fun hashtagSecretHashesTheHashPrefixedString() {
        assertContentEquals(
            ChannelSecret.hashSecret("#mesh-testing"),
            ChannelSecret.hashtagChannelSecret("mesh-testing"),
        )
        assertEquals(HASHTAG_TESTING_HEX, ChannelSecret.hashtagChannelSecret("mesh-testing").toUppercaseHex())
    }

    @Test
    fun hasStableSecretOnlyForNonEmptyNonZero() {
        assertTrue(ChannelSecret.hasStableSecret(ByteArray(ChannelSecret.SIZE_BYTES) { 0xCD.toByte() }))
        assertFalse(ChannelSecret.hasStableSecret(ByteArray(ChannelSecret.SIZE_BYTES)))
        assertFalse(ChannelSecret.hasStableSecret(ByteArray(0)))
        assertTrue(ChannelSecret.hasStableSecret(ChannelSecret.publicChannelSecret()))
    }

    @Test
    fun matchesCheckedInChannelSecretVectors() {
        val rows = Json.parseToJsonElement(loadRepoFixture("channel/secret-vectors.json")).jsonArray
        assertTrue(rows.isNotEmpty())
        for (row in rows) {
            val obj = row.jsonObject
            val passphrase = obj.getValue("passphrase").jsonPrimitive.content
            val expectedHex = obj.getValue("secretHex").jsonPrimitive.content
            assertEquals(expectedHex, ChannelSecret.hashSecret(passphrase).toUppercaseHex(), "label=${obj["label"]}")
        }
    }

    @Test
    fun matchesCheckedInHashtagVectors() {
        val rows = Json.parseToJsonElement(loadRepoFixture("channel/hashtag-vectors.json")).jsonArray
        assertTrue(rows.isNotEmpty())
        for (row in rows) {
            val obj = row.jsonObject
            val cleanName = obj.getValue("cleanName").jsonPrimitive.content
            val hashedString = obj.getValue("hashedString").jsonPrimitive.content
            val expectedHex = obj.getValue("secretHex").jsonPrimitive.content
            assertEquals(hashedString, ChannelSecret.hashtagChannelString(cleanName), "label=${obj["label"]}")
            assertEquals(
                expectedHex,
                ChannelSecret.hashtagChannelSecret(cleanName).toUppercaseHex(),
                "label=${obj["label"]}",
            )
        }
    }

    @Test
    fun matchesCheckedInChannelUriVectors() {
        val rows = Json.parseToJsonElement(loadRepoFixture("channel/uri-vectors.json")).jsonArray
        assertTrue(rows.isNotEmpty())
        for (row in rows) {
            val obj = row.jsonObject
            val name = obj.getValue("name").jsonPrimitive.content
            val secretHex = obj.getValue("secretHex").jsonPrimitive.content
            val expectedUri = obj.getValue("uri").jsonPrimitive.content
            val secret = bytes(secretHex)
            assertEquals(expectedUri, ChannelUri.export(name = name, secret = secret), "export label=${obj["label"]}")
            val parsed = assertNotNull(ChannelUri.parse(expectedUri), "parse label=${obj["label"]}")
            assertEquals(name, parsed.name, "parsed name label=${obj["label"]}")
            assertEquals(secretHex, parsed.secret.toUppercaseHex(), "parsed secret label=${obj["label"]}")
        }
    }

    @Test
    fun matchesCheckedInRoomDedupVectors() {
        val rows = Json.parseToJsonElement(loadRepoFixture("channel/dedup-vectors.json")).jsonArray
        assertTrue(rows.isNotEmpty())
        for (row in rows) {
            val obj = row.jsonObject
            val timestamp = obj.getValue("timestamp").jsonPrimitive.long.toUInt()
            val authorPrefix = bytes(obj.getValue("authorHex").jsonPrimitive.content)
            val text = obj.getValue("text").jsonPrimitive.content
            val expectedKey = obj.getValue("key").jsonPrimitive.content
            assertEquals(
                expectedKey,
                RoomMessageDedup.generateDeduplicationKey(timestamp, authorPrefix, text),
                "label=${obj["label"]}",
            )
        }
    }
}
