package one.meshcore.chat.text

import one.meshcore.contact.ContactCardUri
import one.meshcore.contact.ContactShareToken
import one.meshcore.contact.contactType
import one.meshcore.map.formatFixed6

data class LinkifyResult(val formatted: FormattedText, val firstCoordinate: ChatCoordinate?)

object MessageTextLinkifier {
    private const val MESHCORE_SCHEME = "meshcore"
    private val meshCoreLinkRegex = Regex("""meshcore://[^\s<>"]+""")
    private val contactShareRegex = Regex(ContactShareToken.PATTERN)
    private val mentionRegex = Regex(MentionUtilities.MENTION_PATTERN)
    private const val MESHCORE_TRAILING_STRIP = ".,;:!?)"
    private val meshCoreLinkHosts = setOf("contact", "channel")

    fun linkify(rawText: String, currentUserName: String?): LinkifyResult {
        val normalized = normalize(rawText, currentUserName)
        return tokenize(normalized.string, normalized.preSpans)
    }

    private class Normalized(val string: String, val preSpans: List<TextSpan>)

    private class Replacement(
        val originalRange: IntRange,
        val replacement: String,
        val kind: LinkKind,
        val url: String?,
        val mentionName: String?,
        val isSelfMention: Boolean,
    )

    private fun normalize(text: String, currentUserName: String?): Normalized {
        val contactMatches = contactShareRegex.findAll(text).toList()
        val contactRanges = contactMatches.map { it.range }

        val replacements = mutableListOf<Replacement>()
        replacements += mentionReplacements(text, currentUserName, contactRanges)
        replacements += contactShareReplacements(contactMatches)
        replacements.sortBy { it.originalRange.first }

        if (replacements.isEmpty()) return Normalized(text, emptyList())

        val builder = StringBuilder()
        val spans = mutableListOf<TextSpan>()
        var cursor = 0
        for (replacement in replacements) {
            builder.append(text, cursor, replacement.originalRange.first)
            val spanStart = builder.length
            builder.append(replacement.replacement)
            spans += TextSpan(
                start = spanStart,
                endExclusive = builder.length,
                kind = replacement.kind,
                url = replacement.url,
                mentionName = replacement.mentionName,
                isSelfMention = replacement.isSelfMention,
            )
            cursor = replacement.originalRange.last + 1
        }
        builder.append(text, cursor, text.length)
        return Normalized(builder.toString(), spans)
    }

    private fun mentionReplacements(
        text: String,
        currentUserName: String?,
        contactRanges: List<IntRange>,
    ): List<Replacement> = mentionRegex.findAll(text).mapNotNull { match ->
        // A contact share name is attacker-controlled and may itself contain `@[name]`; the
        // contact-share rewrite owns that text, so drop a mention inside one.
        if (contactRanges.any { match.range.first <= it.last && it.first <= match.range.last }) {
            return@mapNotNull null
        }
        val name = match.groupValues[1]
        Replacement(
            originalRange = match.range,
            replacement = "@$name",
            kind = LinkKind.MENTION,
            url = MentionDeeplink.url(name),
            mentionName = name,
            isSelfMention = currentUserName?.let { name.equals(it, ignoreCase = true) } ?: false,
        )
    }.toList()

    private fun contactShareReplacements(contactMatches: List<MatchResult>): List<Replacement> =
        contactMatches.mapNotNull { match ->
            val card = ContactShareToken.parse(match.value) ?: return@mapNotNull null
            val cleanName = MentionUtilities.sanitizeDisplayName(card.name)
            if (cleanName.isEmpty()) return@mapNotNull null
            Replacement(
                originalRange = match.range,
                replacement = cleanName,
                kind = LinkKind.CONTACT_SHARE,
                url = ContactCardUri.export(cleanName, card.publicKey, card.contactType),
                mentionName = null,
                isSelfMention = false,
            )
        }.toList()

    private fun tokenize(normalized: String, preSpans: List<TextSpan>): LinkifyResult {
        val urls = UrlDetector.detect(normalized)
        val coordinateHits = ChatCoordinateDetector.matches(normalized)

        val hits = mutableListOf<TextSpan>()
        hits += preSpans
        hits += urls.map { it.range.toSpan(LinkKind.URL, it.url) }
        hits += meshCoreLinkSpans(normalized)
        hits += HashtagUtilities.extractHashtags(normalized, urls.map { it.range }).mapNotNull { hashtag ->
            val name = HashtagUtilities.normalizeHashtagName(hashtag.name)
            HashtagDeeplink.url(name)?.let { hashtag.range.toSpan(LinkKind.HASHTAG, it) }
        }
        hits += coordinateHits.mapNotNull { hit ->
            mapUrl(hit.coordinate)?.let { hit.range.toSpan(LinkKind.COORDINATE, it) }
        }

        val merged = resolveOverlaps(hits)

        val survivingCoordinateStarts = merged.filter { it.kind == LinkKind.COORDINATE }.map { it.start }.toSet()
        val firstCoordinate = coordinateHits
            .filter { it.range.first in survivingCoordinateStarts }
            .minByOrNull { it.range.first }
            ?.coordinate

        return LinkifyResult(FormattedText(normalized, merged), firstCoordinate)
    }

    private fun meshCoreLinkSpans(text: String): List<TextSpan> = meshCoreLinkRegex.findAll(text).mapNotNull { match ->
        var end = match.range.last
        while (end >= match.range.first && text[end] in MESHCORE_TRAILING_STRIP) end--
        if (end < match.range.first) return@mapNotNull null
        val url = text.substring(match.range.first, end + 1)
        val parts = parseMeshLink(url) ?: return@mapNotNull null
        if (parts.scheme != MESHCORE_SCHEME || parts.host !in meshCoreLinkHosts) return@mapNotNull null
        (match.range.first..end).toSpan(LinkKind.MESHCORE_LINK, url)
    }.toList()

    private fun resolveOverlaps(spans: List<TextSpan>): List<TextSpan> {
        val byPriority = spans.sortedWith(compareBy({ it.kind.ordinal }, { it.start }))
        val accepted = mutableListOf<TextSpan>()
        for (span in byPriority) {
            if (accepted.none { it.start < span.endExclusive && span.start < it.endExclusive }) {
                accepted += span
            }
        }
        return accepted.sortedBy { it.start }
    }

    private fun IntRange.toSpan(kind: LinkKind, url: String?): TextSpan =
        TextSpan(start = first, endExclusive = last + 1, kind = kind, url = url)

    private fun mapUrl(coordinate: ChatCoordinate): String? {
        val lat = formatFixed6(coordinate.latitude)
        val lon = formatFixed6(coordinate.longitude)
        return "$MESHCORE_SCHEME://map?lat=$lat&lon=$lon"
    }
}
