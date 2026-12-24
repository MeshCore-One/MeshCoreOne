package one.meshcore.navigation

import one.meshcore.channel.ChannelSecret
import one.meshcore.chat.text.HashtagUtilities
import one.meshcore.contact.utf8BytePrefix
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.model.toUppercaseHex
import one.meshcore.remotenode.MAX_REGION_NAME_BYTES
import one.meshcore.text.percentDecodeUtf8
import java.net.URI
import java.net.URISyntaxException

sealed interface MeshCoreDeepLink {
    class Channel(val name: String, val secret: ByteArray, val regionScope: String? = null) : MeshCoreDeepLink {
        val id: String get() = secret.toUppercaseHex()

        val hasHashtagSecretMismatch: Boolean get() = MeshCoreUrlParser.hasHashtagSecretMismatch(name, secret)

        override fun equals(other: Any?): Boolean = this === other ||
            (
                other is Channel &&
                    name == other.name &&
                    regionScope == other.regionScope &&
                    secret.contentEquals(other.secret)
                )

        override fun hashCode(): Int = 31 * (31 * name.hashCode() + secret.contentHashCode()) + regionScope.hashCode()
    }

    class Contact(val name: String, val publicKey: ByteArray, val type: ContactType) : MeshCoreDeepLink {
        override fun equals(other: Any?): Boolean = this === other ||
            (
                other is Contact &&
                    name == other.name &&
                    type == other.type &&
                    publicKey.contentEquals(other.publicKey)
                )

        override fun hashCode(): Int = 31 * (31 * name.hashCode() + publicKey.contentHashCode()) + type.hashCode()
    }

    data class Map(val latitude: Double, val longitude: Double) : MeshCoreDeepLink

    data class SendMessage(val kind: Kind, val targetId: String, val text: String, val targetLabel: String? = null) :
        MeshCoreDeepLink {
        enum class Kind { CONTACT, CHANNEL }
    }

    data class SendAdvert(val flood: Boolean) : MeshCoreDeepLink
}

// Contact/channel queries treat raw '+' as space and '%2B' as literal; other forms keep '+'.
// Rejects userinfo, explicit ports, backslashes in authority, and non-decimal lat/lon.
object MeshCoreUrlParser {
    const val SCHEME = "meshcore"

    const val CHANNEL_SECRET_SIZE_BYTES = 16

    const val PUBLIC_KEY_SIZE_BYTES = 32

    private const val HASHTAG_PREFIX = '#'
    private const val SEND_HOST = "send"
    private const val ADVERT_HOST = "advert"
    private const val ADVERT_REACH_ZERO_HOP = "zerohop"
    private const val ADVERT_REACH_FLOOD = "flood"
    private val UUID_PATTERN = Regex(
        "^[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}$",
    )

    private val DEFAULT_CONTACT_TYPE = ContactType.CHAT

    private const val MIN_LATITUDE = -90.0
    private const val MAX_LATITUDE = 90.0
    private const val MIN_LONGITUDE = -180.0
    private const val MAX_LONGITUDE = 180.0

    private val DECIMAL_DEGREE_PATTERN = Regex("""^-?\d{1,3}(\.\d+)?$""")

    fun parse(string: String): MeshCoreDeepLink? = parseMapUrl(string)
        ?: parseSendMessageUrl(string)
        ?: parseSendAdvertUrl(string)
        ?: parseContactUrl(string)
        ?: parseChannelUrl(string)

    fun parseChannelUrl(string: String): MeshCoreDeepLink.Channel? {
        val url = ParsedUrl.parse(string) ?: return null
        if (url.scheme != SCHEME || url.host != "channel" || url.path != "/add") return null
        val query = url.formQueryItems ?: return null
        val name = query.firstValue("name").orEmpty()
        if (name.isEmpty()) return null
        return channelFromQuery(name, query)
    }

    private fun channelFromQuery(name: String, query: List<Pair<String, String>>): MeshCoreDeepLink.Channel? {
        fun withSecret(secretRaw: String, regionScope: String?): MeshCoreDeepLink.Channel? {
            val secret = decodeHex(secretRaw)
            if (secret == null || secret.size != CHANNEL_SECRET_SIZE_BYTES) return null
            return MeshCoreDeepLink.Channel(name = name, secret = secret, regionScope = regionScope)
        }

        fun fromHashtag(regionScope: String?): MeshCoreDeepLink.Channel? {
            if (name.firstOrNull() != HASHTAG_PREFIX) return null
            val body = name.drop(1)
            if (!HashtagUtilities.isValidHashtagName(body)) return null
            val normalizedName = HASHTAG_PREFIX + body.lowercase()
            return MeshCoreDeepLink.Channel(
                name = normalizedName,
                secret = ChannelSecret.hashSecret(normalizedName),
                regionScope = regionScope,
            )
        }

        val regionScope = normalizedRegionScope(query.firstValue("region_scope"))
        val secretRaw = query.firstValue("secret")
        if (!secretRaw.isNullOrEmpty()) return withSecret(secretRaw, regionScope)
        return fromHashtag(regionScope)
    }

    fun hasHashtagSecretMismatch(name: String, secret: ByteArray): Boolean {
        if (name.firstOrNull() != HASHTAG_PREFIX) return false
        val body = name.drop(1)
        if (!HashtagUtilities.isValidHashtagName(body)) return false
        val expected = ChannelSecret.hashSecret(HASHTAG_PREFIX + body.lowercase())
        return !secret.contentEquals(expected)
    }

    private fun normalizedRegionScope(value: String?): String? {
        val trimmed = value?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        val capped = trimmed.utf8BytePrefix(MAX_REGION_NAME_BYTES)
        return capped.ifEmpty { null }
    }

    fun parseContactUrl(string: String): MeshCoreDeepLink.Contact? {
        val url = ParsedUrl.parse(string) ?: return null
        if (url.scheme != SCHEME || url.host != "contact" || url.path != "/add") return null
        val query = url.formQueryItems ?: return null

        val name = query.firstValue("name") ?: ""
        val publicKey = decodeHex(query.firstValue("public_key") ?: "")
        if (name.isEmpty() || publicKey == null || publicKey.size != PUBLIC_KEY_SIZE_BYTES) return null

        val typeValue = query.firstValue("type")?.toIntOrNull() ?: DEFAULT_CONTACT_TYPE.raw
        val contactType =
            if (typeValue in 0..UByte.MAX_VALUE.toInt()) {
                ContactType.fromRaw(typeValue) ?: DEFAULT_CONTACT_TYPE
            } else {
                DEFAULT_CONTACT_TYPE
            }

        return MeshCoreDeepLink.Contact(name = name, publicKey = publicKey, type = contactType)
    }

    fun parseSendMessageUrl(string: String): MeshCoreDeepLink.SendMessage? {
        val url = ParsedUrl.parse(string) ?: return null
        if (url.scheme != SCHEME || url.host != SEND_HOST) return null
        val query = url.queryItems ?: return null
        return sendMessageLink(query) { UUID_PATTERN.matches(it) }
    }

    fun parseSendAdvertUrl(string: String): MeshCoreDeepLink.SendAdvert? {
        val url = ParsedUrl.parse(string) ?: return null
        if (url.scheme != SCHEME || url.host != ADVERT_HOST) return null
        if (url.path.isNotEmpty() && url.path != "/") return null
        val reach = url.queryItems?.firstValue("reach")
        val flood = when (reach?.lowercase()) {
            null, "" -> false
            ADVERT_REACH_ZERO_HOP -> false
            ADVERT_REACH_FLOOD -> true
            else -> return null
        }
        return MeshCoreDeepLink.SendAdvert(flood = flood)
    }

    fun parseMapUrl(string: String): MeshCoreDeepLink.Map? {
        val url = ParsedUrl.parse(string) ?: return null
        if (url.scheme != SCHEME || url.host != "map") return null
        val query = url.queryItems ?: return null

        val latitude = decimalDegree(query.firstValue("lat")) ?: return null
        val longitude = decimalDegree(query.firstValue("lon")) ?: return null
        if (latitude !in MIN_LATITUDE..MAX_LATITUDE || longitude !in MIN_LONGITUDE..MAX_LONGITUDE) return null

        return MeshCoreDeepLink.Map(latitude = latitude, longitude = longitude)
    }

    private fun decimalDegree(value: String?): Double? {
        if (value == null || !DECIMAL_DEGREE_PATTERN.matches(value)) return null
        return value.toDoubleOrNull()
    }
}

internal fun sendMessageLink(
    query: List<Pair<String, String>>,
    isUuid: (String) -> Boolean,
): MeshCoreDeepLink.SendMessage? {
    val kind = sendMessageKind(query.firstValue("kind"))
    val name = query.firstValue("name")?.takeIf { it.isNotEmpty() }
    val rawId = query.firstValue("id")?.takeIf { it.isNotEmpty() }
    val targetId = kind?.let { sendMessageTargetId(rawId, name, isUuid) }
    val text = query.firstValue("text")?.takeIf { it.isNotEmpty() }
    return if (kind != null && targetId != null && text != null) {
        MeshCoreDeepLink.SendMessage(kind = kind, targetId = targetId, text = text, targetLabel = name)
    } else {
        null
    }
}

internal fun sendMessageKind(rawKind: String?): MeshCoreDeepLink.SendMessage.Kind? = when (rawKind?.lowercase()) {
    "contact" -> MeshCoreDeepLink.SendMessage.Kind.CONTACT
    "channel" -> MeshCoreDeepLink.SendMessage.Kind.CHANNEL
    else -> null
}

internal fun sendMessageTargetId(rawId: String?, name: String?, isUuid: (String) -> Boolean): String? = when {
    rawId != null && isUuid(rawId) -> Uuid.normalized(rawId).value
    rawId != null -> rawId
    name != null -> name
    else -> null
}

private class ParsedUrl private constructor(
    val scheme: String,
    val host: String,
    val path: String,
    val queryItems: List<Pair<String, String>>?,
    val formQueryItems: List<Pair<String, String>>?,
) {
    private class UrlStructure(val scheme: String, val host: String, val path: String, val rawQuery: String?)

    companion object {
        fun parse(string: String): ParsedUrl? {
            val parts = structure(string) ?: return null
            val queryItems = parts.rawQuery?.let { decodeQueryItems(it, plusAsSpace = false) }
            val formQueryItems = parts.rawQuery?.let { decodeQueryItems(it, plusAsSpace = true) }
            if (parts.rawQuery != null && queryItems == null) return null
            return ParsedUrl(
                scheme = parts.scheme,
                host = parts.host,
                path = parts.path,
                queryItems = queryItems,
                formQueryItems = formQueryItems,
            )
        }

        private fun structure(string: String): UrlStructure? {
            val schemeSplit = string.indexOf(SCHEME_SEPARATOR)
            if (schemeSplit <= 0) return null
            val uri = parsedUri(string) ?: return null
            val scheme = uri.scheme ?: return null
            val host = uri.host ?: return null
            if (!sameTarget(string, schemeSplit, scheme, host, uri)) return null
            return UrlStructure(scheme, host, uri.rawPath.orEmpty(), rawQuery(string))
        }

        private fun parsedUri(string: String): URI? = try {
            URI(string)
        } catch (_: URISyntaxException) {
            null
        }

        private fun sameTarget(string: String, schemeSplit: Int, scheme: String, host: String, uri: URI): Boolean {
            if (scheme != string.substring(0, schemeSplit)) return false
            if (uri.rawUserInfo != null || uri.port != -1) return false
            val path = uri.rawPath.orEmpty()
            if (host.isEmpty() || '\\' in host || '\\' in path) return false
            return authority(string, schemeSplit) == host
        }

        private fun authority(string: String, schemeSplit: Int): String {
            val rest = string.substring(schemeSplit + SCHEME_SEPARATOR.length)
            val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            return if (end >= 0) rest.substring(0, end) else rest
        }

        private fun rawQuery(string: String): String? {
            val queryStart = string.indexOf('?')
            val fragmentStart = string.indexOf('#')
            val end = when {
                queryStart < 0 -> -1
                fragmentStart in 0 until queryStart -> -1
                fragmentStart > queryStart -> fragmentStart
                else -> string.length
            }
            return if (end < 0) null else string.substring(queryStart + 1, end)
        }

        private fun decodeQueryItems(query: String, plusAsSpace: Boolean): List<Pair<String, String>>? =
            query.split('&').map { pair ->
                val eq = pair.indexOf('=')
                val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
                val rawValue = if (eq >= 0) pair.substring(eq + 1) else ""
                val key = decodeQueryComponent(rawKey, plusAsSpace = false) ?: return null
                val value = decodeQueryComponent(rawValue, plusAsSpace = plusAsSpace) ?: return null
                key to value
            }

        private fun decodeQueryComponent(value: String, plusAsSpace: Boolean): String? {
            val normalized = if (plusAsSpace) value.replace('+', ' ') else value
            return percentDecodeUtf8(normalized)
        }

        private const val SCHEME_SEPARATOR = "://"
    }
}

private fun List<Pair<String, String>>.firstValue(name: String): String? = firstOrNull { it.first == name }?.second
