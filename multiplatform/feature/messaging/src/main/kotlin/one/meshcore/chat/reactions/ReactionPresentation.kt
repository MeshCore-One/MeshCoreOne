package one.meshcore.chat.reactions

import one.meshcore.backup.ReactionDto
import one.meshcore.backup.ReactionSummary
import one.meshcore.runExceptionFallback
import one.meshcore.text.codePointAt

data class ReactionSummaryItem(val emoji: String, val count: Int, val reactedByMe: Boolean)

data class ReactionBadges(val visible: List<ReactionSummaryItem>, val overflowCount: Int)

data class ReactionDetailEntry(val senderName: String, val receivedAt: Double)

data class ReactionDetailGroup(val emoji: String, val count: Int, val entries: List<ReactionDetailEntry>)

data class ReactionDetail(val emoji: String, val senderName: String, val receivedAt: Double)

object ReactionAggregation {
    fun summaryItems(entries: List<ReactionSummary>, ownEmojis: Set<String> = emptySet()): List<ReactionSummaryItem> =
        entries.map { entry ->
            ReactionSummaryItem(emoji = entry.emoji, count = entry.count, reactedByMe = entry.emoji in ownEmojis)
        }

    fun badges(entries: List<ReactionSummary>, ownEmojis: Set<String> = emptySet()): ReactionBadges {
        val items = summaryItems(entries, ownEmojis)
        val visible = items.take(ReactionConstants.BADGE_PREFIX_COUNT)
        return ReactionBadges(visible = visible, overflowCount = (items.size - visible.size).coerceAtLeast(0))
    }

    fun details(reactions: List<ReactionDetail>): List<ReactionDetailGroup> = reactions.groupBy { it.emoji }
        .map { (emoji, rows) ->
            ReactionDetailGroup(
                emoji = emoji,
                count = rows.size,
                entries = rows.map { ReactionDetailEntry(it.senderName, it.receivedAt) },
            )
        }
        .sortedWith(
            compareByDescending<ReactionDetailGroup> { it.count }
                .thenBy { group -> group.entries.minOf { it.receivedAt } },
        )
}

object ReactionConstants {
    const val BADGE_PREFIX_COUNT: Int = 3
}

suspend fun loadReactionDetails(fetch: suspend () -> List<ReactionDto>): List<ReactionDto> =
    runExceptionFallback({ emptyList() }, fetch)

suspend fun loadReactionDetailGroups(fetch: suspend () -> List<ReactionDto>): List<ReactionDetailGroup> {
    val details = loadReactionDetails(fetch).map { row ->
        ReactionDetail(emoji = row.emoji, senderName = row.senderName, receivedAt = row.receivedAt)
    }
    return ReactionAggregation.details(details)
}

fun emojiAccessibilityName(emoji: String): String {
    if (emoji.isEmpty()) return emoji
    val parts = mutableListOf<String>()
    var index = 0
    while (index < emoji.length) {
        val codePoint = codePointAt(emoji, index)
        val name = unicodeCharacterName(codePoint)
        if (name != null) {
            parts.add(name.lowercase())
        }
        index += codePointCharCount(codePoint)
    }
    return if (parts.isEmpty()) emoji else parts.joinToString(" ")
}
