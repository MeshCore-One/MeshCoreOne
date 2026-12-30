package one.meshcore.chat.text

import androidx.compose.runtime.Immutable
import one.meshcore.backup.ContactDto
import one.meshcore.channel.ChannelSecret
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.MeshCoreUrlParser
import one.meshcore.runExceptionFallback
import one.meshcore.text.percentDecodeUtf8
import one.meshcore.text.prefixExtendedGraphemes
import java.util.regex.Pattern

@Immutable
data class ChannelSenderDisplay(val display: String, val matchKey: String)

fun normalizeChannelSenderName(raw: String, isMeshSeqDatagram: Boolean = false): ChannelSenderDisplay? =
    uniffi.mc1_ffi.normalizeChannelSenderDisplayName(raw, isMeshSeqDatagram)?.let {
        ChannelSenderDisplay(display = it.display, matchKey = it.matchKey)
    }

fun channelSenderNamesMatch(lhs: String, rhs: String): Boolean = uniffi.mc1_ffi.channelSenderDisplayNamesMatch(lhs, rhs)

@Immutable
sealed interface MentionCandidate {
    val id: String
    val name: String
    val displayName: String
    val matchKey: String

    @Immutable
    data class SavedContact(val contact: ContactDto) : MentionCandidate {
        override val id: String get() = "contact:${contact.id.value}"
        override val name: String get() = contact.name
        override val displayName: String get() = contact.displayName
        override val matchKey: String
            get() = normalizeChannelSenderName(contact.name)?.matchKey ?: contact.name.lowercase()
    }

    @Immutable
    data class ChannelSender(val sender: ChannelSenderDisplay) : MentionCandidate {
        override val id: String get() = "sender:${sender.matchKey}"
        override val name: String get() = sender.display
        override val displayName: String get() = sender.display
        override val matchKey: String get() = sender.matchKey
    }
}

data class ChatCoordinate(val latitude: Double, val longitude: Double)

data class CoordinateMatch(val range: IntRange, val coordinate: ChatCoordinate)

object ChatCoordinateDetector {
    private const val MIN_LATITUDE = -90.0
    private const val MAX_LATITUDE = 90.0
    private const val MIN_LONGITUDE = -180.0
    private const val MAX_LONGITUDE = 180.0

    private const val SOUTH_MARKER = "S"
    private const val WEST_MARKER = "W"

    private val coordinateRegex =
        Pattern.compile("""(?<![\w.])(-?\d{1,3}\.\d+)\s*,\s*(-?\d{1,3}\.\d+)(?!\.\d)(?!\w)(?!\h*°)""").toRegex()

    private val cardinalCoordinateRegex =
        Pattern.compile("""(?<![\w.+-])(\d{1,3}(?:\.\d+)?)°\h*([NSns])\s*,\s*(\d{1,3}(?:\.\d+)?)°\h*([EWew])(?!\w)""")
            .toRegex()

    private val decimalListGuard = Regex("""^\s*,\s*-?\d""")

    fun matches(text: String): List<CoordinateMatch> {
        if (!text.contains(',')) return emptyList()

        val signed = signedMatches(text)
        if (!text.contains('°')) return signed
        return (signed + cardinalMatches(text)).sortedBy { it.range.first }
    }

    private fun signedMatches(text: String): List<CoordinateMatch> = coordinateRegex
        .findAll(text)
        .mapNotNull { match ->
            val latitude = match.groupValues[1].toDoubleOrNull() ?: return@mapNotNull null
            val longitude = match.groupValues[2].toDoubleOrNull() ?: return@mapNotNull null
            if (latitude !in MIN_LATITUDE..MAX_LATITUDE || longitude !in MIN_LONGITUDE..MAX_LONGITUDE) {
                return@mapNotNull null
            }

            val tail = text.substring(match.range.last + 1)
            if (decimalListGuard.containsMatchIn(tail)) return@mapNotNull null

            CoordinateMatch(match.range, ChatCoordinate(latitude, longitude))
        }
        .toList()

    private fun cardinalMatches(text: String): List<CoordinateMatch> =
        cardinalCoordinateRegex.findAll(text).mapNotNull { match ->
            val rawLatitude = match.groupValues[1].toDoubleOrNull() ?: return@mapNotNull null
            val rawLongitude = match.groupValues[3].toDoubleOrNull() ?: return@mapNotNull null
            val latitude = applyHemisphere(rawLatitude, match.groupValues[2], SOUTH_MARKER)
            val longitude = applyHemisphere(rawLongitude, match.groupValues[4], WEST_MARKER)
            if (latitude !in MIN_LATITUDE..MAX_LATITUDE || longitude !in MIN_LONGITUDE..MAX_LONGITUDE) {
                return@mapNotNull null
            }
            CoordinateMatch(match.range, ChatCoordinate(latitude, longitude))
        }.toList()

    private fun applyHemisphere(magnitude: Double, hemisphere: String, negativeMarker: String): Double {
        if (magnitude == 0.0) return 0.0
        return if (hemisphere.equals(negativeMarker, ignoreCase = true)) -magnitude else magnitude
    }

    fun firstCoordinate(text: String): ChatCoordinate? = matches(text).firstOrNull()?.coordinate
}

data class FormattedText(val displayString: String, val spans: List<TextSpan>)

enum class LinkKind {
    CONTACT_SHARE,
    MENTION,
    URL,
    HASHTAG,
    MESHCORE_LINK,
    COORDINATE,
}

data class TextSpan(
    val start: Int,
    val endExclusive: Int,
    val kind: LinkKind,
    val url: String?,
    val mentionName: String? = null,
    val isSelfMention: Boolean = false,
)

sealed interface LinkTarget {
    data class Web(val url: String) : LinkTarget

    data class MeshCoreLink(val url: String) : LinkTarget

    data class Mention(val name: String) : LinkTarget

    data class Hashtag(val name: String) : LinkTarget

    data class Coordinate(val latitude: Double, val longitude: Double) : LinkTarget

    companion object {
        fun parse(url: String): LinkTarget? {
            val parts = parseMeshLink(url) ?: return null
            return when (parts.scheme.lowercase()) {
                "http", "https" -> Web(url)
                MeshCoreUrlParser.SCHEME -> meshCoreTarget(url, parts.host)
                MentionDeeplink.SCHEME -> meshCoreOneTarget(url, parts.host)
                else -> null
            }
        }

        private fun meshCoreTarget(url: String, host: String): LinkTarget? = when (host) {
            "map" -> MeshCoreUrlParser.parseMapUrl(url)?.let { Coordinate(it.latitude, it.longitude) }
            "contact", "channel" -> MeshCoreLink(url)
            else -> null
        }

        private fun meshCoreOneTarget(url: String, host: String): LinkTarget? = when (host) {
            MentionDeeplink.HOST -> MentionDeeplink.name(url)?.let { Mention(it) }
            HashtagDeeplink.HOST -> HashtagDeeplink.channelNameFromUrl(url)?.let { Hashtag(it) }
            else -> null
        }
    }
}

object HashtagDeeplink {
    const val SCHEME: String = "meshcoreone"
    const val HOST: String = "hashtag"

    fun url(normalizedName: String): String? {
        if (normalizedName.isEmpty()) return null
        return "$SCHEME://$HOST/${percentEncodePathComponent(normalizedName)}"
    }

    fun channelNameFromUrl(url: String): String? {
        val parts = parseMeshLink(url) ?: return null
        if (parts.scheme != SCHEME || parts.host != HOST) return null
        val encoded = parts.rawPath.removePrefix("/").substringBefore('/')
        if (encoded.isEmpty()) return null
        return percentDecodeOnce(encoded)?.ifEmpty { null }
    }

    fun fullChannelName(rawName: String): String? {
        val normalized = HashtagUtilities.normalizeHashtagName(rawName)
        if (!HashtagUtilities.isValidHashtagName(normalized)) return null
        return "#$normalized"
    }
}

data class HashtagChannelRef(val id: Uuid, val name: String)

sealed interface HashtagTapResult {
    data class OpenChannel(val channelId: Uuid) : HashtagTapResult

    data class StageJoin(val fullName: String) : HashtagTapResult

    data object Invalid : HashtagTapResult
}

object HashtagTapResolver {
    fun resolve(rawName: String, hasRadio: Boolean, existingChannels: List<HashtagChannelRef>): HashtagTapResult {
        val fullName = HashtagDeeplink.fullChannelName(rawName) ?: return HashtagTapResult.Invalid
        if (!hasRadio) return HashtagTapResult.StageJoin(fullName)
        val existing = existingChannels.firstOrNull { it.name.equals(fullName, ignoreCase = true) }
        return if (existing != null) HashtagTapResult.OpenChannel(existing.id) else HashtagTapResult.StageJoin(fullName)
    }
}

suspend fun resolveHashtagTap(
    rawName: String,
    hasRadio: Boolean,
    fetchChannels: suspend () -> List<HashtagChannelRef>,
): HashtagTapResult {
    if (HashtagDeeplink.fullChannelName(rawName) == null) return HashtagTapResult.Invalid
    val channels = if (hasRadio) configuredChannels(fetchChannels) else emptyList()
    return HashtagTapResolver.resolve(rawName, hasRadio, channels)
}

private suspend fun configuredChannels(fetch: suspend () -> List<HashtagChannelRef>): List<HashtagChannelRef> =
    runExceptionFallback({ emptyList() }, fetch)

object HashtagJoinSeam {
    fun deriveSecret(fullChannelName: String): ByteArray =
        ChannelSecret.hashtagChannelSecret(fullChannelName.removePrefix("#"))
}

object HashtagUtilities {
    const val PATTERN: String = "#[A-Za-z0-9][A-Za-z0-9-]*"

    private val hashtagRegex = Regex(PATTERN)

    data class DetectedHashtag(val name: String, val range: IntRange)

    fun extractHashtags(text: String, urlRanges: List<IntRange>): List<DetectedHashtag> {
        if (text.isEmpty()) return emptyList()
        return hashtagRegex.findAll(text).mapNotNull { match ->
            val range = match.range
            val insideUrl = urlRanges.any { range.first >= it.first && range.last <= it.last }
            if (insideUrl) null else DetectedHashtag(name = match.value, range = range)
        }.toList()
    }

    fun isValidHashtagName(name: String): Boolean {
        val first = name.firstOrNull() ?: return false
        if (!isAllowedNameChar(first, allowsHyphen = false)) return false
        return name.all { isAllowedNameChar(it, allowsHyphen = true) }
    }

    fun sanitizeHashtagNameInput(input: String): String = input.lowercase()
        .filter { isAllowedNameChar(it, allowsHyphen = true) }
        .trimStart('-')

    fun normalizeHashtagName(name: String): String = name.lowercase().removePrefix("#")

    private fun isAllowedNameChar(char: Char, allowsHyphen: Boolean): Boolean = when (char) {
        in '0'..'9', in 'A'..'Z', in 'a'..'z' -> true
        '-' -> allowsHyphen
        else -> false
    }
}

object MentionDeeplink {
    const val SCHEME: String = "meshcoreone"
    const val HOST: String = "mention"

    fun url(name: String): String? {
        val encoded = percentEncodePathComponent(name)
        if (encoded.isEmpty()) return null
        return "$SCHEME://$HOST/$encoded"
    }

    fun name(url: String): String? {
        val parts = parseMeshLink(url)
        if (parts == null || parts.scheme != SCHEME || parts.host != HOST) return null
        val encoded = parts.rawPath.removePrefix("/")
        return if (encoded.isEmpty()) null else percentDecodeOnce(encoded)?.ifEmpty { null }
    }
}

sealed interface MentionTapResult {
    data class NavigateToContact(val contact: ContactDto) : MentionTapResult

    data class Picker(val name: String, val matches: List<ContactDto>, val isSelfMention: Boolean) : MentionTapResult
}

object MentionTapEvaluator {
    fun evaluate(name: String, contacts: List<ContactDto>, connectedDeviceName: String?): MentionTapResult {
        val clean = MentionUtilities.sanitizeDisplayName(name).trim()
        val isSelf = clean.isNotEmpty() &&
            connectedDeviceName != null &&
            clean.equals(connectedDeviceName, ignoreCase = true)
        val matches = when {
            clean.isEmpty() || isSelf -> emptyList()
            else -> contacts.filter { it.name.equals(clean, ignoreCase = true) }
        }
        return when {
            matches.size == 1 -> MentionTapResult.NavigateToContact(matches.first())
            else -> MentionTapResult.Picker(name = clean, matches = matches, isSelfMention = isSelf)
        }
    }
}

data class MeshLinkParts(val scheme: String, val host: String, val rawPath: String)

fun parseMeshLink(url: String): MeshLinkParts? {
    val schemeSplit = url.indexOf("://")
    if (schemeSplit <= 0) return null
    val scheme = url.substring(0, schemeSplit)
    val rest = url.substring(schemeSplit + SCHEME_SEPARATOR_LENGTH)
    val cut = rest.indexOfFirst { it == '?' || it == '#' }
    val authorityAndPath = if (cut >= 0) rest.substring(0, cut) else rest
    val slash = authorityAndPath.indexOf('/')
    val host = if (slash >= 0) authorityAndPath.substring(0, slash) else authorityAndPath
    val rawPath = if (slash >= 0) authorityAndPath.substring(slash) else ""
    return MeshLinkParts(scheme, host, rawPath)
}

private const val SCHEME_SEPARATOR_LENGTH = 3
private const val ASCII_LIMIT = 0x80
private const val BYTE_MASK = 0xFF

private const val PATH_ALLOWED_MINUS_SLASH =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~!$&'()*+,;=:@"

fun percentEncodePathComponent(value: String): String {
    val builder = StringBuilder(value.length)
    for (byte in value.encodeToByteArray()) {
        val code = byte.toInt() and BYTE_MASK
        val char = code.toChar()
        if (code < ASCII_LIMIT && char in PATH_ALLOWED_MINUS_SLASH) {
            builder.append(char)
        } else {
            builder.append('%')
            builder.append(byteArrayOf(byte).toUppercaseHex())
        }
    }
    return builder.toString()
}

fun percentDecodeOnce(value: String): String? = percentDecodeUtf8(value)

object MessageLinkAccessibility {
    const val MAX_ACTIONS: Int = 8

    sealed interface Label {
        data object OpenLink : Label
        data class OpenWebLink(val host: String) : Label
        data object OpenMapLink : Label
        data class AddContact(val name: String) : Label
        data class OpenChannel(val name: String) : Label
        data class OpenMention(val name: String) : Label
        data class OpenHashtag(val channel: String) : Label
    }

    data class Action(val label: Label, val url: String)

    fun actions(previewUrl: String?, spans: List<TextSpan>): List<Action> {
        val seen = mutableSetOf<String>()
        val actions = mutableListOf<Action>()

        fun append(url: String) {
            if (actions.size >= MAX_ACTIONS || !seen.add(url)) return
            actions += Action(label = labelFor(url), url = url)
        }

        previewUrl?.let(::append)
        spans.forEach { span -> span.url?.let(::append) }
        return actions
    }

    private fun labelFor(url: String): Label {
        val parts = parseMeshLink(url) ?: return Label.OpenLink
        return when (parts.scheme.lowercase()) {
            "http", "https" -> webHost(url)?.let { Label.OpenWebLink(it) } ?: Label.OpenLink
            MeshCoreUrlParser.SCHEME -> meshCoreLabel(url, parts.host)
            MentionDeeplink.SCHEME -> meshCoreOneLabel(url, parts.host)
            else -> Label.OpenLink
        }
    }

    private fun meshCoreLabel(url: String, host: String): Label = when (host) {
        "map" -> Label.OpenMapLink
        "contact" -> MeshCoreUrlParser.parseContactUrl(url)?.let { Label.AddContact(it.name) } ?: Label.OpenLink
        "channel" -> MeshCoreUrlParser.parseChannelUrl(url)?.let { Label.OpenChannel(it.name) } ?: Label.OpenLink
        else -> Label.OpenLink
    }

    private fun meshCoreOneLabel(url: String, host: String): Label = when (host) {
        MentionDeeplink.HOST -> MentionDeeplink.name(url)?.let { Label.OpenMention(it) } ?: Label.OpenLink
        HashtagDeeplink.HOST -> HashtagDeeplink.channelNameFromUrl(url)?.let { Label.OpenHashtag(it) } ?: Label.OpenLink
        else -> Label.OpenLink
    }

    private fun webHost(url: String): String? {
        val parts = parseMeshLink(url) ?: return null
        val authority = parts.host.substringAfterLast('@').substringBefore(':')
        return authority.ifEmpty { null }
    }
}

data class DetectedUrl(val range: IntRange, val url: String)

object UrlDetector {
    private val urlRegex = Regex("""(?i)https?://[^\s<>"]+""")

    private val schemeLessRegex = Regex(
        """(?i)(?<![@/:.\w-])(?:www\.)?""" +
            """(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,}""" +
            """(?::\d{1,5})?(?:[/?#][^\s<>"]*)?""",
    )

    private const val TRAILING_PUNCTUATION = ".,;:!?“”‘’'\""

    private val closerToOpener = mapOf(')' to '(', ']' to '[', '}' to '{')

    fun detect(text: String): List<DetectedUrl> {
        val schemeful = matchesOf(urlRegex, text) { it }
        val occupied = schemeful.map { it.range }
        val schemeless = matchesOf(schemeLessRegex, text) { SCHEMELESS_PREFIX + it }
            .filter { candidate -> occupied.none { it.overlaps(candidate.range) } }
        return (schemeful + schemeless).sortedBy { it.range.first }
    }

    private fun matchesOf(pattern: Regex, text: String, toUrl: (String) -> String): List<DetectedUrl> =
        pattern.findAll(text).mapNotNull { match ->
            val trimmed = trimTrailing(match.value)
            if (trimmed.isEmpty()) {
                null
            } else {
                DetectedUrl(
                    range = match.range.first..(match.range.first + trimmed.length - 1),
                    url = toUrl(trimmed),
                )
            }
        }.toList()

    private fun IntRange.overlaps(other: IntRange): Boolean = first <= other.last && other.first <= last

    private fun trimTrailing(url: String): String {
        var end = url.length
        while (end > 0) {
            val c = url[end - 1]
            val opener = closerToOpener[c]
            val strip = when {
                c in TRAILING_PUNCTUATION -> true
                opener != null -> url.take(end).count { it == opener } < url.take(end).count { it == c }
                else -> false
            }
            if (!strip) break
            end--
        }
        return url.take(end)
    }

    private const val SCHEMELESS_PREFIX = "http://"
}

object MentionUtilities {
    const val MENTION_PATTERN: String = """@\[([^\]]+)\]"""

    private val mentionRegex = Regex(MENTION_PATTERN)

    private val leadingMentionRegex = Regex("""^@\[[^\]]+\]\s*""")

    private const val REPLY_PREVIEW_LENGTH = 10

    fun createMention(name: String): String = "@[$name]"

    fun appendMention(name: String, draft: String): String {
        val mention = createMention(name)
        if (draft.isEmpty()) return "$mention "
        val separator = if (draft.last().isWhitespace()) "" else " "
        return "$draft$separator$mention "
    }

    fun insertMention(name: String, draft: String): String {
        val query = detectActiveMention(draft) ?: return draft
        val searchPattern = "@$query"
        val start = draft.lastIndexOf(searchPattern)
        if (start < 0) return draft
        return draft.replaceRange(start, start + searchPattern.length, "${createMention(name)} ")
    }

    fun extractMentions(text: String): List<String> = mentionRegex.findAll(text).map { it.groupValues[1] }.toList()

    fun containsSelfMention(text: String, selfName: String): Boolean {
        if (selfName.isEmpty()) return false
        return extractMentions(text).any { it.equals(selfName, ignoreCase = true) }
    }

    fun detectActiveMention(text: String): String? = ActiveMention.detect(text)

    private object ActiveMention {
        fun detect(text: String): String? {
            if (text.isEmpty()) return null
            var searchEnd = text.length
            while (true) {
                when (val step = mentionStep(text, searchEnd)) {
                    is MentionScan.Earlier -> searchEnd = step.index
                    is MentionScan.Found -> return step.query
                }
            }
        }

        private fun mentionStep(text: String, searchEnd: Int): MentionScan {
            val atIndex = text.lastIndexOf('@', searchEnd - 1)
            if (atIndex < 0) return MentionScan.Found(null)
            return stepAt(text, atIndex)
        }

        private fun stepAt(text: String, atIndex: Int): MentionScan {
            if (isMidWord(text, atIndex)) return MentionScan.Earlier(atIndex)
            return queryAt(text, atIndex)
        }

        private fun isMidWord(text: String, atIndex: Int): Boolean {
            if (atIndex == 0) return false
            return !text[atIndex - 1].isWhitespace()
        }

        private fun queryAt(text: String, atIndex: Int): MentionScan {
            val afterAt = text.substring(atIndex + 1)
            if (afterAt.isEmpty()) return MentionScan.Found("")
            return queryAfterAt(afterAt, atIndex)
        }

        private fun queryAfterAt(afterAt: String, atIndex: Int): MentionScan {
            if (afterAt[0].isWhitespace() || afterAt[0] == '@') return MentionScan.Found(null)
            if (!afterAt.startsWith("[")) return MentionScan.Found(afterAt.takeWhile { !it.isWhitespace() })
            return closedMention(afterAt, atIndex)
        }

        private fun closedMention(afterAt: String, atIndex: Int): MentionScan {
            val closeBracket = afterAt.indexOf(']').takeIf { it >= 0 } ?: return MentionScan.Found(null)
            val afterMention = afterAt.substring(closeBracket + 1)
            if (afterMention.isEmpty()) return MentionScan.Found(null)
            return MentionScan.Earlier(atIndex)
        }

        private sealed interface MentionScan {
            class Found(val query: String?) : MentionScan
            class Earlier(val index: Int) : MentionScan
        }
    }

    fun filterContacts(
        contacts: List<ContactDto>,
        query: String,
        senderOrder: Map<String, UInt>? = null,
    ): List<ContactDto> {
        val filtered = contacts
            .filter { it.contactType == ContactType.CHAT }
            .filter { query.isEmpty() || it.displayName.containsIgnoringCaseAndDiacritics(query) }

        if (senderOrder.isNullOrEmpty()) {
            return filtered.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayName })
        }

        return filtered.sortedWith { a, b ->
            val aTimestamp = senderOrder[a.name]
            val bTimestamp = senderOrder[b.name]
            when {
                aTimestamp != null && bTimestamp != null -> bTimestamp.compareTo(aTimestamp)
                aTimestamp != null -> -1
                bTimestamp != null -> 1
                else -> String.CASE_INSENSITIVE_ORDER.compare(a.displayName, b.displayName)
            }
        }
    }

    fun filterCandidates(
        candidates: List<MentionCandidate>,
        query: String,
        senderOrder: Map<String, UInt>? = null,
    ): List<MentionCandidate> {
        val filtered = candidates
            .filter { candidate ->
                when (candidate) {
                    is MentionCandidate.SavedContact -> candidate.contact.contactType == ContactType.CHAT
                    is MentionCandidate.ChannelSender -> true
                }
            }
            .filter { query.isEmpty() || it.displayName.containsIgnoringCaseAndDiacritics(query) }

        if (senderOrder.isNullOrEmpty()) {
            return filtered.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayName })
        }

        return filtered.sortedWith { a, b ->
            val aTimestamp = senderOrder[a.matchKey]
            val bTimestamp = senderOrder[b.matchKey]
            when {
                aTimestamp != null && bTimestamp != null -> bTimestamp.compareTo(aTimestamp)
                aTimestamp != null -> -1
                bTimestamp != null -> 1
                else -> String.CASE_INSENSITIVE_ORDER.compare(a.displayName, b.displayName)
            }
        }
    }

    fun buildReplyText(mentionName: String, messageText: String): String {
        val match = leadingMentionRegex.find(messageText)
        val previewSource = if (match != null) messageText.substring(match.range.last + 1) else messageText
        val preview = prefixExtendedGraphemes(previewSource, REPLY_PREVIEW_LENGTH)
        val suffix = if (preview.length < previewSource.length) ".." else ""
        return "${createMention(mentionName)}\n>$preview$suffix\n"
    }

    fun sanitizeDisplayName(name: String): String = name.filterNot { it.category in STRIPPABLE_CATEGORIES }

    private val STRIPPABLE_CATEGORIES = setOf(
        CharCategory.CONTROL,
        CharCategory.FORMAT,
        CharCategory.LINE_SEPARATOR,
        CharCategory.PARAGRAPH_SEPARATOR,
    )
}
