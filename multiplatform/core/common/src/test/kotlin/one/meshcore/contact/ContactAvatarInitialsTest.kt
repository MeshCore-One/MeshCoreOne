package one.meshcore.contact

import kotlin.test.Test
import kotlin.test.assertEquals

class ContactAvatarInitialsTest {
    @Test
    fun letterNamesUseWordInitials() {
        assertEquals("JM", avatarInitials("José Mesa"))
        assertEquals("A", avatarInitials("alice"))
        assertEquals("", avatarInitials(""))
        assertEquals("1A", avatarInitials("1 Alice"))
    }

    @Test
    fun letterInitialKeepsTheFirstGrapheme() {
        val acute = scalar(0x0065) + scalar(0x0301)
        assertEquals(scalar(0x0045) + scalar(0x0301) + "M", avatarInitials("${acute}lice Mesa"))
        assertEquals(scalar(0x0045) + scalar(0x0301), avatarInitials("${acute}lice"))
        val tilde = scalar(0x006E) + scalar(0x0303)
        assertEquals("A" + scalar(0x004E) + scalar(0x0303), avatarInitials("Ada ${tilde}u"))
        val deseret = scalar(0x10400)
        assertEquals(deseret + "M", avatarInitials("${deseret}lice Mesa"))
    }

    @Test
    fun flagKeepsBothRegionalIndicators() {
        val flag = scalar(0x1F1FA) + scalar(0x1F1F8)
        assertEquals(flag, avatarInitials(flag))
        assertEquals(flag, avatarInitials("$flag Ada"))
        assertEquals(flag, avatarInitials("Ada $flag"))
        assertEquals(scalar(0x1F1FA), avatarInitials(scalar(0x1F1FA)))
    }

    @Test
    fun skinToneStaysWithTheBase() {
        val thumbsUp = scalar(0x1F44D) + scalar(0x1F3FB)
        assertEquals(thumbsUp, avatarInitials(thumbsUp))
        assertEquals(thumbsUp, avatarInitials("$thumbsUp Ada"))
        assertEquals(scalar(0x1F44D), avatarInitials(scalar(0x1F44D)))
    }

    @Test
    fun keycapKeepsTheBaseSelectorAndMark() {
        val keycap = "1" + scalar(VARIATION_SELECTOR_16) + scalar(COMBINING_KEYCAP)
        assertEquals(keycap, avatarInitials(keycap))
        assertEquals(keycap, avatarInitials("$keycap Ada"))
        assertEquals(keycap, avatarInitials("Ada $keycap"))
        val hashKeycap = "#" + scalar(COMBINING_KEYCAP)
        assertEquals(hashKeycap, avatarInitials(hashKeycap))
    }

    @Test
    fun zwjFamilyStaysOneGlyph() {
        val family = scalar(0x1F468) + scalar(ZERO_WIDTH_JOINER) +
            scalar(0x1F469) + scalar(ZERO_WIDTH_JOINER) + scalar(0x1F467)
        assertEquals(family, avatarInitials(family))
        assertEquals(family, avatarInitials("Ada $family"))
    }

    @Test
    fun variationSelectorStaysOnTheSun() {
        val sun = scalar(0x2600) + scalar(VARIATION_SELECTOR_16)
        assertEquals(sun, avatarInitials(sun))
        assertEquals(sun, avatarInitials("$sun Ada"))
        val selectorThenWord = scalar(VARIATION_SELECTOR_16) + " Ada"
        assertEquals(scalar(VARIATION_SELECTOR_16) + "A", avatarInitials(selectorThenWord))
    }

    @Test
    fun tagSequenceStaysWithTheBlackFlag() {
        val england = scalar(0x1F3F4) +
            scalar(0xE0067) + scalar(0xE0062) + scalar(0xE0065) +
            scalar(0xE006E) + scalar(0xE0067) + scalar(0xE007F)
        assertEquals(england, avatarInitials(england))
        assertEquals(england, avatarInitials("Ada $england"))
    }
}

private fun scalar(codePoint: Int): String {
    if (codePoint <= BMP_MAX) return codePoint.toChar().toString()
    val offset = codePoint - SUPPLEMENTARY_OFFSET
    val high = HIGH_SURROGATE_BASE + (offset shr SURROGATE_SHIFT)
    val low = LOW_SURROGATE_BASE + (offset and SURROGATE_LOW_MASK)
    return charArrayOf(high.toChar(), low.toChar()).concatToString()
}

private const val BMP_MAX = 0xFFFF
private const val SUPPLEMENTARY_OFFSET = 0x10000
private const val HIGH_SURROGATE_BASE = 0xD800
private const val LOW_SURROGATE_BASE = 0xDC00
private const val SURROGATE_SHIFT = 10
private const val SURROGATE_LOW_MASK = 0x3FF
private const val VARIATION_SELECTOR_16 = 0xFE0F
private const val ZERO_WIDTH_JOINER = 0x200D
private const val COMBINING_KEYCAP = 0x20E3
