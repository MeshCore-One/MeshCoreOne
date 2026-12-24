package one.meshcore.text

import java.text.BreakIterator
import java.util.Locale

fun codePointAt(text: String, index: Int): Int = text.codePointAt(index)

fun scalarWidth(codePoint: Int): Int = Character.charCount(codePoint)

fun isEmojiScalar(codePoint: Int): Boolean = EMOJI_RANGES.any { codePoint in it }

private val EMOJI_RANGES = listOf(
    0x1F000..0x1FAFF,
    0x2600..0x27BF,
    0x2B00..0x2BFF,
    0x2194..0x21AA,
    0x231A..0x231B,
    0x2328..0x2328,
    0x23CF..0x23CF,
    0x23E9..0x23FA,
    0x24C2..0x24C2,
    0x25AA..0x25FE,
    0x2934..0x2935,
    0x00A9..0x00A9,
    0x00AE..0x00AE,
    0x203C..0x203C,
    0x2049..0x2049,
    0x2122..0x2122,
    0x2139..0x2139,
    0x3030..0x3030,
    0x303D..0x303D,
    0x3297..0x3297,
    0x3299..0x3299,
)

fun prefixExtendedGraphemes(text: String, count: Int): String {
    if (text.isEmpty() || count <= 0) return ""
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    iterator.setText(text)
    var taken = 0
    var end = 0
    while (taken < count) {
        val next = iterator.next()
        if (next == BreakIterator.DONE) break
        end = next
        taken += 1
    }
    return text.substring(0, end)
}

fun firstGrapheme(text: String): String = prefixExtendedGraphemes(text, 1)

fun extendedGraphemeCount(text: String): Int {
    if (text.isEmpty()) return 0
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    iterator.setText(text)
    var count = 0
    while (iterator.next() != BreakIterator.DONE) {
        count += 1
    }
    return count
}

fun graphemeEndOffsets(text: String): IntArray {
    if (text.isEmpty()) return IntArray(0)
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    iterator.setText(text)
    val ends = ArrayList<Int>()
    var next = iterator.next()
    while (next != BreakIterator.DONE) {
        ends.add(next)
        next = iterator.next()
    }
    return ends.toIntArray()
}

fun percentDecodeUtf8(text: String): String? {
    if ('%' !in text) return text
    return unescapeUtf8(text)
}

@Suppress("ReturnCount")
private fun unescapeUtf8(text: String): String? {
    val builder = StringBuilder(text.length)
    val bytes = mutableListOf<Byte>()

    fun flushBytes(): Boolean {
        if (bytes.isEmpty()) return true
        return try {
            builder.append(bytes.toByteArray().decodeToString(throwOnInvalidSequence = true))
            bytes.clear()
            true
        } catch (_: CharacterCodingException) {
            false
        }
    }

    var index = 0
    while (index < text.length) {
        if (text[index] != '%') {
            if (!flushBytes()) return null
            builder.append(text[index])
            index += 1
            continue
        }
        if (index + HEX_PAIR_OFFSET >= text.length) return null
        val hi = text[index + 1].digitToIntOrNull(HEX_RADIX) ?: return null
        val lo = text[index + HEX_PAIR_OFFSET].digitToIntOrNull(HEX_RADIX) ?: return null
        bytes.add(((hi * HEX_RADIX) + lo).toByte())
        index += ESCAPE_LENGTH
    }
    return if (flushBytes()) builder.toString() else null
}

private const val HEX_RADIX = 16
private const val ESCAPE_LENGTH = 3
private const val HEX_PAIR_OFFSET = 2
