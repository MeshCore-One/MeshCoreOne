package one.meshcore.chat

import androidx.compose.runtime.Immutable
import one.meshcore.chat.text.MessageTextLinkifier
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import one.meshcore.map.foldDiacritics
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.mecp.MECPCatalog
import one.meshcore.mecp.deviceMecpLanguage
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.model.Uuid

@Immutable
data class ConversationSearchHit(
    val id: Uuid,
    val sortDate: Double,
    val timestamp: Long,
    val text: String,
    val senderName: String?,
    val authorKeyPrefix: ByteArray?,
    val isOutgoing: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ConversationSearchHit) return false
        return id == other.id &&
            sortDate == other.sortDate &&
            timestamp == other.timestamp &&
            text == other.text &&
            senderName == other.senderName &&
            authorKeyPrefix.contentEqualsNullable(other.authorKeyPrefix) &&
            isOutgoing == other.isOutgoing
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + sortDate.hashCode()
        result = 31 * result + timestamp.hashCode()
        result = 31 * result + text.hashCode()
        result = 31 * result + (senderName?.hashCode() ?: 0)
        result = 31 * result + (authorKeyPrefix?.contentHashCode() ?: 0)
        result = 31 * result + isOutgoing.hashCode()
        return result
    }
}

enum class SearchConversationKind {
    DIRECT,
    CHANNEL,
    ROOM,
}

@Immutable
data class GlobalMessageSearchHit(
    val id: Uuid,
    val conversationID: Uuid,
    val conversationKind: SearchConversationKind,
    val channelIndex: Int?,
    val conversationTitle: String,
    val senderName: String?,
    val authorKeyPrefix: ByteArray?,
    val isOutgoing: Boolean,
    val text: String,
    val sortDate: Double,
    val timestamp: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GlobalMessageSearchHit) return false
        return id == other.id &&
            conversationID == other.conversationID &&
            conversationKind == other.conversationKind &&
            channelIndex == other.channelIndex &&
            conversationTitle == other.conversationTitle &&
            senderName == other.senderName &&
            authorKeyPrefix.contentEqualsNullable(other.authorKeyPrefix) &&
            isOutgoing == other.isOutgoing &&
            text == other.text &&
            sortDate == other.sortDate &&
            timestamp == other.timestamp
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + conversationID.hashCode()
        result = 31 * result + conversationKind.hashCode()
        result = 31 * result + (channelIndex ?: 0)
        result = 31 * result + conversationTitle.hashCode()
        result = 31 * result + (senderName?.hashCode() ?: 0)
        result = 31 * result + (authorKeyPrefix?.contentHashCode() ?: 0)
        result = 31 * result + isOutgoing.hashCode()
        result = 31 * result + text.hashCode()
        result = 31 * result + sortDate.hashCode()
        result = 31 * result + timestamp.hashCode()
        return result
    }
}

private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean = when {
    this == null && other == null -> true
    this != null && other != null -> this.contentEquals(other)
    else -> false
}

class ChatSearchQuery(rawQuery: String) {
    val rawQuery: String
    val tokens: List<String>

    init {
        val bounded = rawQuery.trim().take(MAX_RAW_LENGTH)
        this.rawQuery = bounded
        if (bounded.isEmpty()) {
            tokens = emptyList()
        } else {
            val seen = HashSet<String>()
            val collected = mutableListOf<String>()
            for (part in splitWhitespaceTokens(bounded)) {
                val lowered = part.lowercase()
                if (seen.add(lowered) && collected.size < MAX_TOKENS) {
                    collected += part
                }
            }
            tokens = collected
        }
    }

    val isEmpty: Boolean get() = tokens.isEmpty()

    val sqlFilterTokens: List<String>
        get() = tokens
            .map { token -> if (token.startsWith("@") && token.length > 1) token.drop(1) else token }
            .sortedByDescending { it.length }
            .take(MAX_SQL_FILTER_TOKENS)

    val matchesAnyMecpPhrase: Boolean
        get() = MECPCatalog.containsMatchingPhrase(tokens)

    fun matches(rawText: String, senderName: String? = null, fallbackHexPrefix: String? = null): Boolean {
        if (tokens.isEmpty() || MCOImageCodec.isMCOImageText(rawText)) return false
        val prose = stripSequenceTokensIfPresent(rawText) ?: return false
        val normalized = normalizeSearchableText(prose)
        val hasSeparateNormalized = normalized != prose

        return tokens.all { token ->
            prose.containsIgnoringCaseAndDiacritics(token) ||
                (hasSeparateNormalized && normalized.containsIgnoringCaseAndDiacritics(token)) ||
                (senderName?.containsIgnoringCaseAndDiacritics(token) == true) ||
                (fallbackHexPrefix?.containsIgnoringCaseAndDiacritics(token) == true)
        }
    }

    override fun equals(other: Any?): Boolean = this === other || (other is ChatSearchQuery && tokens == other.tokens)

    override fun hashCode(): Int = tokens.hashCode()

    companion object {
        const val MAX_RAW_LENGTH: Int = 200
        const val MAX_TOKENS: Int = 8
        const val MAX_SQL_FILTER_TOKENS: Int = 4
        private const val MAX_MECP_DECODE_BYTES: Int = 512
        private const val MESH_SEQ_PREFIX: String = "sq1:"

        fun normalizeSearchableText(raw: String): String {
            if (raw.encodeToByteArray().size <= MAX_MECP_DECODE_BYTES) {
                val presented = MECPCatalog.presentedReading(raw, deviceMecpLanguage())
                if (presented.reading != null) return presented.display
            }
            if (!raw.contains('<') && !raw.contains("@[")) return raw
            return MessageTextLinkifier.linkify(raw, currentUserName = null).formatted.displayString
        }

        private fun stripSequenceTokensIfPresent(raw: String): String? {
            if (!raw.contains(MESH_SEQ_PREFIX)) return raw
            MeshSeqCodec.fastDisplaySummaryText(raw, fallbackTitle = "\u266A")?.let { summary ->
                return summary.trim().ifEmpty { null }
            }
            val prose = splitWhitespaceTokens(raw)
                .filterNot { it.startsWith(MESH_SEQ_PREFIX) }
                .joinToString(" ")
            return prose.ifEmpty { null }
        }

        private fun splitWhitespaceTokens(text: String): List<String> {
            val tokens = mutableListOf<String>()
            var start = -1
            for (i in text.indices) {
                if (text[i].isWhitespace()) {
                    if (start >= 0) {
                        tokens += text.substring(start, i)
                        start = -1
                    }
                } else if (start < 0) {
                    start = i
                }
            }
            if (start >= 0) {
                tokens += text.substring(start)
            }
            return tokens
        }

        fun highlightRanges(tokens: List<String>, text: String): List<IntRange> {
            if (tokens.isEmpty() || text.isEmpty()) return emptyList()
            val foldedBuilder = StringBuilder(text.length)
            val charStarts = mutableListOf<Int>()
            val charEnds = mutableListOf<Int>()
            var index = 0
            while (index < text.length) {
                val codePoint = text.codePointAt(index)
                val charCount = Character.charCount(codePoint)
                val segment = text.substring(index, index + charCount)
                val stripped = foldDiacritics(segment).lowercase()
                for (ch in stripped) {
                    foldedBuilder.append(ch)
                    charStarts += index
                    charEnds += index + charCount - 1
                }
                index += charCount
            }
            val foldedText = foldedBuilder.toString()
            if (foldedText.isEmpty()) return emptyList()

            val rawRanges = collectMatchRanges(tokens, foldedText, charStarts, charEnds)
            if (rawRanges.isEmpty()) return emptyList()
            return mergeOverlappingRanges(rawRanges)
        }

        private fun collectMatchRanges(
            tokens: List<String>,
            foldedText: String,
            charStarts: List<Int>,
            charEnds: List<Int>,
        ): List<IntRange> {
            val rawRanges = mutableListOf<IntRange>()
            for (token in tokens) {
                val foldedToken = foldDiacritics(token.lowercase())
                if (foldedToken.isEmpty()) continue
                var searchFrom = 0
                while (searchFrom < foldedText.length) {
                    val found = foldedText.indexOf(foldedToken, startIndex = searchFrom)
                    if (found < 0) break
                    val lastFoldedIndex = found + foldedToken.length - 1
                    rawRanges += charStarts[found]..charEnds[lastFoldedIndex]
                    searchFrom = found + foldedToken.length
                }
            }
            return rawRanges
        }

        private fun mergeOverlappingRanges(rawRanges: List<IntRange>): List<IntRange> {
            val sorted = rawRanges.sortedWith(compareBy<IntRange> { it.first }.thenBy { it.last })
            val merged = mutableListOf(sorted[0])
            for (i in 1 until sorted.size) {
                val next = sorted[i]
                val prev = merged.last()
                if (next.first <= prev.last + 1) {
                    merged[merged.lastIndex] = prev.first..maxOf(prev.last, next.last)
                } else {
                    merged += next
                }
            }
            return merged
        }
    }
}

fun ByteArray.toHexPrefix(): String = joinToString("") { "%02x".format(it) }

fun List<ConversationSearchHit>.postFilterSearchHits(query: ChatSearchQuery): List<ConversationSearchHit> =
    filter { hit ->
        query.matches(
            rawText = hit.text,
            senderName = hit.senderName,
            fallbackHexPrefix = hit.authorKeyPrefix?.toHexPrefix(),
        )
    }

fun List<GlobalMessageSearchHit>.postFilterGlobalSearchHits(query: ChatSearchQuery): List<GlobalMessageSearchHit> =
    filter { hit ->
        query.matches(
            rawText = hit.text,
            senderName = hit.senderName,
            fallbackHexPrefix = hit.authorKeyPrefix?.toHexPrefix(),
        )
    }
