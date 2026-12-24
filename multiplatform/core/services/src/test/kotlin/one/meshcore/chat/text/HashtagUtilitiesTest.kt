package one.meshcore.chat.text

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HashtagUtilitiesTest {
    @Test fun `normalizeHashtagName lowercases and drops the hash`() {
        assertEquals("general", HashtagUtilities.normalizeHashtagName("#General"))
        assertEquals("general", HashtagUtilities.normalizeHashtagName("General"))
    }

    @Test fun `isValidHashtagName accepts alphanumeric and hyphen but not leading hyphen`() {
        assertTrue(HashtagUtilities.isValidHashtagName("general"))
        assertTrue(HashtagUtilities.isValidHashtagName("weather-sf"))
        assertTrue(HashtagUtilities.isValidHashtagName("1abc"))
        assertFalse(HashtagUtilities.isValidHashtagName("-bad"))
        assertFalse(HashtagUtilities.isValidHashtagName("bad_char"))
        assertFalse(HashtagUtilities.isValidHashtagName(""))
    }

    @Test fun `isValidHashtagName accepts an uppercase name`() {
        assertTrue(HashtagUtilities.isValidHashtagName("General"))
    }

    @Test fun `isValidHashtagName accepts an all-caps name`() {
        assertTrue(HashtagUtilities.isValidHashtagName("TEST"))
    }

    @Test fun `isValidHashtagName accepts a one-character name`() {
        assertTrue(HashtagUtilities.isValidHashtagName("a"))
    }

    @Test fun `sanitizeHashtagNameInput lowercases keeps alphanumeric hyphen and strips leading hyphens`() {
        assertEquals("hello-world", HashtagUtilities.sanitizeHashtagNameInput("--Hello-World!"))
        assertEquals("abc", HashtagUtilities.sanitizeHashtagNameInput("a b c"))
    }

    @Test fun `extractHashtags finds simple hashtags`() {
        val tags = HashtagUtilities.extractHashtags("join #weather and #news", emptyList())
        assertEquals(listOf("#weather", "#news"), tags.map { it.name })
    }

    @Test fun `extractHashtags keeps an uppercase name`() {
        val tags = HashtagUtilities.extractHashtags("Join #General today", emptyList())
        assertEquals(listOf("#General"), tags.map { it.name })
    }

    @Test fun `extractHashtags returns empty when the text has no hashtag`() {
        val tags = HashtagUtilities.extractHashtags("No hashtags here", emptyList())
        assertEquals(emptyList(), tags)
    }

    @Test fun `extractHashtags drops a trailing period`() {
        val tags = HashtagUtilities.extractHashtags("Join #general.", emptyList())
        assertEquals(listOf("#general"), tags.map { it.name })
    }

    @Test fun `extractHashtags splits adjacent hashtags`() {
        val tags = HashtagUtilities.extractHashtags("#one#two", emptyList())
        assertEquals(listOf("#one", "#two"), tags.map { it.name })
    }

    @Test fun `extractHashtags keeps a one-character hashtag`() {
        val tags = HashtagUtilities.extractHashtags("#a", emptyList())
        assertEquals(listOf("#a"), tags.map { it.name })
    }

    @Test fun `extractHashtags keeps a hyphenated hashtag`() {
        val tags = HashtagUtilities.extractHashtags("#test-channel", emptyList())
        assertEquals(listOf("#test-channel"), tags.map { it.name })
    }

    @Test fun `extractHashtags keeps a digit hashtag`() {
        val tags = HashtagUtilities.extractHashtags("#abc123", emptyList())
        assertEquals(listOf("#abc123"), tags.map { it.name })
    }

    @Test fun `whole-string hashtag pattern rejects an underscore`() {
        val wholeString = Regex("^" + HashtagUtilities.PATTERN + "$")
        assertFalse(wholeString.matches("#test_underscore"))
    }

    @Test fun `whole-string hashtag pattern rejects a dot`() {
        val wholeString = Regex("^" + HashtagUtilities.PATTERN + "$")
        assertFalse(wholeString.matches("#test.dot"))
    }

    @Test fun `whole-string hashtag pattern rejects a lone hash`() {
        val wholeString = Regex("^" + HashtagUtilities.PATTERN + "$")
        assertFalse(wholeString.matches("#"))
    }

    @Test fun `whole-string hashtag pattern rejects a leading hyphen`() {
        val wholeString = Regex("^" + HashtagUtilities.PATTERN + "$")
        assertFalse(wholeString.matches("#-bad"))
    }

    @Test fun `whole-string hashtag pattern rejects a bang`() {
        val wholeString = Regex("^" + HashtagUtilities.PATTERN + "$")
        assertFalse(wholeString.matches("#bad!"))
    }

    @Test fun `whole-string hashtag pattern rejects a space`() {
        val wholeString = Regex("^" + HashtagUtilities.PATTERN + "$")
        assertFalse(wholeString.matches("#white space"))
    }

    @Test fun `extractHashtags skips a fragment inside a url`() {
        val text = "visit http://example.com#section and #real"
        val urlRanges = UrlDetector.detect(text).map { it.range }
        val tags = HashtagUtilities.extractHashtags(text, urlRanges)
        assertEquals(listOf("#real"), tags.map { it.name })
    }

    @Test fun `extractHashtags stops at the first non-ascii character`() {
        val tags = HashtagUtilities.extractHashtags("tag #abc日本 here", emptyList())
        assertEquals(listOf("#abc"), tags.map { it.name })
    }

    @Test fun `extractHashtags returns the exact char range`() {
        val text = "hi #tag"
        val tag = HashtagUtilities.extractHashtags(text, emptyList()).single()
        assertEquals("#tag", text.substring(tag.range.first, tag.range.last + 1))
    }
}
