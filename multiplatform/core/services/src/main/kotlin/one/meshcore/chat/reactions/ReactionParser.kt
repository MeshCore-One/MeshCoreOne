package one.meshcore.chat.reactions

import one.meshcore.backup.ReactionSummary
import uniffi.mc1_ffi.generateReactionMessageHash
import uniffi.mc1_ffi.parseChannelReaction
import uniffi.mc1_ffi.parseDmReaction
import uniffi.mc1_ffi.parseReactionSummary

data class ParsedReaction(val emoji: String, val targetSender: String, val messageHash: String)

data class ParsedDmReaction(val emoji: String, val messageHash: String)

data class ReactionRow(val emoji: String, val receivedAt: Double)

data class ChannelReactionTarget(val senderName: String, val messageHash: String) {
    constructor(senderName: String, text: String, timestamp: Long) : this(
        senderName = senderName,
        messageHash = ReactionParser.generateMessageHash(text = text, timestamp = timestamp),
    )
}

object ReactionParser {
    fun isReactionText(text: String, isDM: Boolean): Boolean = uniffi.mc1_ffi.isReactionText(text, isDM)

    fun isSentReactionText(text: String, isDM: Boolean): Boolean =
        if (isDM) parseDM(text) != null else parse(text) != null

    fun parse(text: String): ParsedReaction? =
        parseChannelReaction(text)?.let { ParsedReaction(it.emoji, it.targetSender, it.messageHash) }

    fun parseDM(text: String): ParsedDmReaction? =
        parseDmReaction(text)?.let { ParsedDmReaction(it.emoji, it.messageHash) }

    fun buildReactionText(emoji: String, targetSender: String, targetText: String, targetTimestamp: Long): String =
        buildReactionText(emoji, ChannelReactionTarget(targetSender, targetText, targetTimestamp))

    fun buildReactionText(emoji: String, target: ChannelReactionTarget): String =
        "@[${target.senderName}]$emoji\n${target.messageHash}"

    fun buildDmReactionText(emoji: String, targetText: String, targetTimestamp: Long): String =
        "$emoji\n${generateMessageHash(targetText, targetTimestamp)}"

    fun generateMessageHash(text: String, timestamp: Long): String =
        generateReactionMessageHash(text, (timestamp and UINT32_MASK).toUInt())

    fun buildSummary(counts: List<Pair<String, Int>>): String =
        counts.sortedByDescending { it.second }.joinToString(",") { "${it.first}:${it.second}" }

    fun parseSummaryEntries(summary: String?): List<ReactionSummary> {
        if (summary.isNullOrEmpty()) return emptyList()
        return parseReactionSummary(summary).map { ReactionSummary(emoji = it.emoji, count = it.count.toInt()) }
    }

    fun parseSummary(summary: String?): List<Pair<String, Int>> =
        parseSummaryEntries(summary).map { it.emoji to it.count }

    private const val UINT32_MASK = 0xFFFFFFFFL
}
