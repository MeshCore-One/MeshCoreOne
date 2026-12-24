package one.meshcore.chat.reactions

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeshCoreOpenReactionParserTest {

    @Test
    fun parsesThumbsUpIndex00() {
        val result = MeshCoreOpenReactionParser.parse("r:a1b2:00")
        assertNotNull(result)
        assertEquals("👍", result.emoji)
        assertEquals("a1b2", result.dartHash)
    }

    @Test
    fun parsesFireIndex05() {
        assertEquals("🔥", MeshCoreOpenReactionParser.parse("r:ff00:05")?.emoji)
    }

    @Test
    fun parsesHeartIndex01() {
        assertEquals("❤️", MeshCoreOpenReactionParser.parse("r:1234:01")?.emoji)
    }

    @Test
    fun parsesMaxValidIndex0xb7() {
        assertEquals("🚀", MeshCoreOpenReactionParser.parse("r:abcd:b7")?.emoji)
    }

    @Test fun rejectsPlainText() = assertNull(MeshCoreOpenReactionParser.parse("hello world"))

    @Test fun rejectsWrongPrefix() = assertNull(MeshCoreOpenReactionParser.parse("x:a1b2:00"))

    @Test fun rejectsUppercaseHexInHash() = assertNull(MeshCoreOpenReactionParser.parse("r:A1B2:00"))

    @Test fun rejectsUppercaseHexInIndex() = assertNull(MeshCoreOpenReactionParser.parse("r:a1b2:0A"))

    @Test fun rejectsTooShort() = assertNull(MeshCoreOpenReactionParser.parse("r:a1b:00"))

    @Test fun rejectsTooLong() = assertNull(MeshCoreOpenReactionParser.parse("r:a1b2c:00"))

    @Test fun rejectsMissingColons() = assertNull(MeshCoreOpenReactionParser.parse("r-a1b2-00"))

    @Test fun rejectsIndexBeyondTable() = assertNull(MeshCoreOpenReactionParser.parse("r:a1b2:b8"))

    @Test fun rejectsLegacyChannelFormat() = assertNull(MeshCoreOpenReactionParser.parse("👍@[AlphaNode]\n7f3a9c12"))

    @Test fun rejectsLegacyDmFormat() = assertNull(MeshCoreOpenReactionParser.parse("👍\n7f3a9c12"))

    @Test fun rejectsEmptyString() = assertNull(MeshCoreOpenReactionParser.parse(""))

    @Test
    fun spotChecksEmojiIndicesAcrossCategories() {
        assertEquals("👍", MeshCoreOpenReactionParser.parse("r:0000:00")?.emoji)
        assertEquals("😂", MeshCoreOpenReactionParser.parse("r:0000:02")?.emoji)
        assertEquals("🎉", MeshCoreOpenReactionParser.parse("r:0000:03")?.emoji)
        assertEquals("😀", MeshCoreOpenReactionParser.parse("r:0000:06")?.emoji)
        assertEquals("😶", MeshCoreOpenReactionParser.parse("r:0000:45")?.emoji)
        assertEquals("👍", MeshCoreOpenReactionParser.parse("r:0000:46")?.emoji)
        assertEquals("💪", MeshCoreOpenReactionParser.parse("r:0000:66")?.emoji)
        assertEquals("❤️", MeshCoreOpenReactionParser.parse("r:0000:67")?.emoji)
        assertEquals("🎉", MeshCoreOpenReactionParser.parse("r:0000:87")?.emoji)
    }

    @Test
    fun computeReactionHashReturns4CharLowercaseHex() {
        val hash = MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, "AlphaNode", "Hello world")
        assertEquals(4, hash.length)
        assertTrue(hash.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun computeReactionHashIsDeterministic() {
        assertEquals(
            MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, "AlphaNode", "Hello world"),
            MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, "AlphaNode", "Hello world"),
        )
    }

    @Test
    fun computeReactionHashChangesWithTimestamp() {
        assertTrue(
            MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, "Node", "Hello") !=
                MeshCoreOpenReactionParser.computeReactionHash(1_700_000_001, "Node", "Hello"),
        )
    }

    @Test
    fun computeReactionHashChangesWithSender() {
        assertTrue(
            MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, "AlphaNode", "Hello") !=
                MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, "BetaNode", "Hello"),
        )
    }

    @Test
    fun computeReactionHashChangesWithText() {
        assertTrue(
            MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, "Node", "Hello") !=
                MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, "Node", "World"),
        )
    }

    @Test
    fun computeReactionHashNilSenderDmMode() {
        val dm = MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, null, "Hello world")
        assertEquals(4, dm.length)
        assertTrue(dm != MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, "Node", "Hello world"))
        assertEquals("b95a", dm)
    }

    @Test
    fun computeReactionHashTruncatesTextTo5Utf16CodeUnits() {
        assertEquals(
            MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, "Node", "Hello"),
            MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, "Node", "Hello world"),
        )
    }

    @Test
    fun computeReactionHashHandlesNonBmpEmojiOverUtf16() {
        val a = MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, null, "🎉abc")
        val b = MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, null, "🎉abcdef")
        assertEquals(a, b)
        assertEquals("486c", a)
    }

    @Test
    fun computeReactionHashMatchesCrossCheckVector() {
        assertEquals("036f", MeshCoreOpenReactionParser.computeReactionHash(1_700_000_000, "A", "Hello"))
    }

    @Test
    fun rejectsLegacyV1WireCapture() {
        val text = "r:1772600903000_951919033_868488711:👍"
        assertNull(MeshCoreOpenReactionParser.parse(text))
        assertFalse(ReactionParser.isReactionText(text, isDM = false))
        assertFalse(ReactionParser.isReactionText(text, isDM = true))
    }

    @Test
    fun rejectsLegacyV1WithHeart() {
        val text = "r:1700000000000_12345_67890:❤️"
        assertNull(MeshCoreOpenReactionParser.parse(text))
        assertFalse(ReactionParser.isReactionText(text, isDM = false))
        assertFalse(ReactionParser.isReactionText(text, isDM = true))
    }

    @Test
    fun rejectsLegacyV1WithNonNumericOrMalformedFields() {
        assertNull(MeshCoreOpenReactionParser.parse("x:1700000000000_100_200:👍"))
        assertFalse(ReactionParser.isReactionText("x:1700000000000_100_200:👍", isDM = false))
        assertNull(MeshCoreOpenReactionParser.parse("r:1700000000000_100:👍"))
        assertFalse(ReactionParser.isReactionText("r:1700000000000_100:👍", isDM = false))
        assertNull(MeshCoreOpenReactionParser.parse("r:1700000000000_100_200_300:👍"))
        assertFalse(ReactionParser.isReactionText("r:1700000000000_100_200_300:👍", isDM = false))
        assertNull(MeshCoreOpenReactionParser.parse("r:abc_100_200:👍"))
        assertFalse(ReactionParser.isReactionText("r:abc_100_200:👍", isDM = false))
        assertNull(MeshCoreOpenReactionParser.parse("r:1700000000000_abc_200:👍"))
        assertNull(MeshCoreOpenReactionParser.parse("r:1700000000000_100_xyz:👍"))
        assertFalse(ReactionParser.isReactionText("r:1700000000000_abc_200:👍", isDM = false))
        assertFalse(ReactionParser.isReactionText("r:1700000000000_100_xyz:👍", isDM = false))
        assertNull(MeshCoreOpenReactionParser.parse("r:1700000000000_100_200:"))
        assertFalse(ReactionParser.isReactionText("r:1700000000000_100_200:", isDM = false))
        assertNull(MeshCoreOpenReactionParser.parse("r:1700000000500_100_200:👍"))
        assertFalse(ReactionParser.isReactionText("r:1700000000500_100_200:👍", isDM = false))
        assertFalse(ReactionParser.isReactionText("r:1700000000500_100_200:👍", isDM = true))
    }

    @Test
    fun rejectsLegacyV1WithRealAvn1Shape() {
        val reactionText = "r:1700000000000_123456_789012:👍"
        assertNull(MeshCoreOpenReactionParser.parse(reactionText))
        assertFalse(ReactionParser.isReactionText(reactionText, isDM = false))
        assertFalse(ReactionParser.isReactionText(reactionText, isDM = true))
    }
}
