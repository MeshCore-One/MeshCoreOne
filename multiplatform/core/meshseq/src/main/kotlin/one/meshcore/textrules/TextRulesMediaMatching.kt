package one.meshcore.textrules

import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.rustffi.toFfiBytes
import one.meshcore.rustffi.toMc1Uuid
import uniffi.mc1_ffi.matchTextRules
import uniffi.mc1_store.TextRule as RustTextRule
import uniffi.mc1_store.TextRuleHighlight as RustTextRuleHighlight
import uniffi.mc1_store.TextRuleLookIn as RustTextRuleLookIn
import uniffi.mc1_store.TextRuleMatch as RustTextRuleMatch
import uniffi.mc1_store.TextRuleMatchKind as RustTextRuleMatchKind
import uniffi.mc1_store.TextRulesKey as RustTextRulesKey
import uniffi.mc1_store.TextRulesKind as RustTextRulesKind
import uniffi.mc1_store.TextRulesPreference as RustTextRulesPreference
import uniffi.mc1_store.TextRulesSelection as RustTextRulesSelection

private const val UTF8_1BYTE_MAX = 0x7F
private const val UTF8_2BYTE_MAX = 0x7FF
private const val UTF8_3BYTE_MAX = 0xFFFF
private const val UTF8_2BYTE_LEN = 2
private const val UTF8_3BYTE_LEN = 3
private const val UTF8_4BYTE_LEN = 4

private fun utf8ByteLengthOfCodePoint(codePoint: Int): Int = when {
    codePoint <= UTF8_1BYTE_MAX -> 1
    codePoint <= UTF8_2BYTE_MAX -> UTF8_2BYTE_LEN
    codePoint <= UTF8_3BYTE_MAX -> UTF8_3BYTE_LEN
    else -> UTF8_4BYTE_LEN
}

fun utf8SpanToUtf16Highlight(
    text: String,
    byteOffset: Int,
    byteLength: Int,
): TextRulesPreference.RuleMatch.Highlight? {
    if (byteOffset < 0 || byteLength <= 0) return null
    val targetEnd = byteOffset + byteLength
    if (targetEnd < byteOffset) return null
    var curByte = 0
    var charIdx = 0
    var startChar = -1
    while (charIdx < text.length) {
        if (curByte == byteOffset) startChar = charIdx
        val cp = Character.codePointAt(text, charIdx)
        val charStep = Character.charCount(cp)
        curByte += utf8ByteLengthOfCodePoint(cp)
        charIdx += charStep
        if (curByte == targetEnd) {
            return if (startChar >= 0) {
                TextRulesPreference.RuleMatch.Highlight(startChar, charIdx - startChar)
            } else {
                null
            }
        }
        if (curByte > targetEnd) return null
    }
    return null
}

fun utf16HighlightToUtf8Span(
    text: String,
    highlight: TextRulesPreference.RuleMatch.Highlight,
): RustTextRuleHighlight? {
    val startChar = highlight.location
    if (startChar < 0 || highlight.length <= 0) return null
    val endChar = startChar + highlight.length
    if (endChar < startChar || endChar > text.length) return null
    var curByte = 0
    var charIdx = 0
    var startByte = -1
    while (charIdx < text.length) {
        if (charIdx == startChar) startByte = curByte
        val cp = Character.codePointAt(text, charIdx)
        val charStep = Character.charCount(cp)
        curByte += utf8ByteLengthOfCodePoint(cp)
        charIdx += charStep
        if (charIdx == endChar) {
            return if (startByte >= 0) {
                RustTextRuleHighlight(startByte.toUInt(), (curByte - startByte).toUInt())
            } else {
                null
            }
        }
        if (charIdx > endChar) return null
    }
    return null
}

fun TextRulesPreference.Kind.toFfiKind(): RustTextRulesKind = when (this) {
    TextRulesPreference.Kind.PUBLIC_CHANNEL -> RustTextRulesKind.PUBLIC_CHANNEL
    TextRulesPreference.Kind.HASHTAG_CHANNEL -> RustTextRulesKind.HASHTAG_CHANNEL
    TextRulesPreference.Kind.PRIVATE_CHANNEL -> RustTextRulesKind.PRIVATE_CHANNEL
    TextRulesPreference.Kind.DIRECT_MESSAGE -> RustTextRulesKind.DIRECT_MESSAGE
    TextRulesPreference.Kind.ROOM -> RustTextRulesKind.ROOM
}

fun TextRulesPreference.Rule.toFfiRule(): RustTextRule = RustTextRule(
    id.toFfiBytes(),
    phrase,
    when (lookIn) {
        TextRulesPreference.Rule.LookIn.MESSAGE -> RustTextRuleLookIn.MESSAGE
        TextRulesPreference.Rule.LookIn.SENDER -> RustTextRuleLookIn.SENDER
        TextRulesPreference.Rule.LookIn.MESSAGE_OR_SENDER -> RustTextRuleLookIn.MESSAGE_OR_SENDER
    },
    when (match) {
        TextRulesPreference.Rule.Match.CONTAINS -> RustTextRuleMatchKind.CONTAINS
        TextRulesPreference.Rule.Match.WHOLE_FIELD -> RustTextRuleMatchKind.WHOLE_FIELD
    },
)

fun TextRulesPreference.toFfiPreference(): RustTextRulesPreference = RustTextRulesPreference(
    selections = TextRulesPreference.Kind.entries.associate { kind ->
        kind.toFfiKind() to when (val s = selection(kind)) {
            TextRulesPreference.Selection.Off -> RustTextRulesSelection.Off
            TextRulesPreference.Selection.All -> RustTextRulesSelection.All
            is TextRulesPreference.Selection.Fixed -> RustTextRulesSelection.Fixed(
                s.keys.map {
                    RustTextRulesKey(it.radioId.toFfiBytes(), it.conversationId.toFfiBytes())
                },
            )
        }
    },
    rules = rules.map { it.toFfiRule() },
)

fun RustTextRuleMatch.toDomainRuleMatch(body: String?, sender: String?): TextRulesPreference.RuleMatch =
    TextRulesPreference.RuleMatch(
        rule = TextRulesPreference.Rule(
            id = rule.id.toMc1Uuid(),
            phrase = rule.phrase,
            lookIn = when (rule.lookIn) {
                RustTextRuleLookIn.MESSAGE -> TextRulesPreference.Rule.LookIn.MESSAGE
                RustTextRuleLookIn.SENDER -> TextRulesPreference.Rule.LookIn.SENDER
                RustTextRuleLookIn.MESSAGE_OR_SENDER -> TextRulesPreference.Rule.LookIn.MESSAGE_OR_SENDER
            },
            match = when (rule.matchKind) {
                RustTextRuleMatchKind.CONTAINS -> TextRulesPreference.Rule.Match.CONTAINS
                RustTextRuleMatchKind.WHOLE_FIELD -> TextRulesPreference.Rule.Match.WHOLE_FIELD
            },
        ),
        bodyHighlights = body?.let { text ->
            bodyHighlights.mapNotNull { h -> utf8SpanToUtf16Highlight(text, h.location.toInt(), h.length.toInt()) }
        }.orEmpty(),
        senderHighlights = sender?.let { text ->
            senderHighlights.mapNotNull { h -> utf8SpanToUtf16Highlight(text, h.location.toInt(), h.length.toInt()) }
        }.orEmpty(),
    )

fun TextRulesPreference.firstMatch(body: String?, sender: String?): TextRulesPreference.RuleMatch? {
    val rustMatch = matchTextRules(preference = toFfiPreference(), body = body, sender = sender) ?: return null
    val effectiveBody = body
        ?.takeUnless { MCOImageCodec.isMCOImageText(it) }
        ?.let { MeshSeqCodec.proseExcludingSequences(it).ifEmpty { null } }
    return rustMatch.toDomainRuleMatch(body = effectiveBody, sender = sender)
}
