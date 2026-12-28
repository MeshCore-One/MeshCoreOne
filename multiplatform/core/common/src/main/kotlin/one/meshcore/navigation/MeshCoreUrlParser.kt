package one.meshcore.navigation

import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.text.percentDecodeUtf8
import uniffi.mc1_ffi.exportMeshcoreChannelUri
import uniffi.mc1_ffi.exportMeshcoreContactUri
import uniffi.mc1_ffi.normalizeMeshcoreRegionScope
import uniffi.mc1_ffi.parseMeshcoreChannelUrl
import uniffi.mc1_ffi.parseMeshcoreContactUrl
import uniffi.mc1_ffi.parseMeshcoreMapUrl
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

object MeshCoreUrlParser {
    const val SCHEME = "meshcore"

    const val CHANNEL_SECRET_SIZE_BYTES = 16

    const val PUBLIC_KEY_SIZE_BYTES = 32

    private const val SCHEME_PREFIX = "$SCHEME://"
    private const val SEND_HOST = "send"
    private const val ADVERT_HOST = "advert"
    private const val ADVERT_REACH_ZERO_HOP = "zerohop"
    private const val ADVERT_REACH_FLOOD = "flood"
    private val UUID_PATTERN = Regex(
        "^[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}$",
    )

    private val DEFAULT_CONTACT_TYPE = ContactType.CHAT

    fun parse(string: String): MeshCoreDeepLink? = parseMapUrl(string)
        ?: parseSendMessageUrl(string)
        ?: parseSendAdvertUrl(string)
        ?: parseContactUrl(string)
        ?: parseChannelUrl(string)

    fun parseChannelUrl(string: String): MeshCoreDeepLink.Channel? {
        if (!string.startsWith(SCHEME_PREFIX)) return null
        val parsed = parseMeshcoreChannelUrl(string) ?: return null
        return MeshCoreDeepLink.Channel(
            name = parsed.name,
            secret = parsed.secret,
            regionScope = parsed.regionScope,
        )
    }

    fun hasHashtagSecretMismatch(name: String, secret: ByteArray): Boolean =
        uniffi.mc1_ffi.hasHashtagSecretMismatch(name = name, secret = secret)

    fun normalizedRegionScope(value: String?): String? = normalizeMeshcoreRegionScope(value)

    fun parseContactUrl(string: String): MeshCoreDeepLink.Contact? {
        if (!string.startsWith(SCHEME_PREFIX)) return null
        val parsed = parseMeshcoreContactUrl(string) ?: return null
        val contactType = ContactType.fromRaw(parsed.contactType.toInt()) ?: DEFAULT_CONTACT_TYPE
        return MeshCoreDeepLink.Contact(
            name = parsed.name,
            publicKey = parsed.publicKey,
            type = contactType,
        )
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
        if (!string.startsWith(SCHEME_PREFIX)) return null
        val parsed = parseMeshcoreMapUrl(string) ?: return null
        return MeshCoreDeepLink.Map(latitude = parsed.latitude, longitude = parsed.longitude)
    }

    fun exportContactUri(name: String, publicKey: ByteArray, type: ContactType): String = exportMeshcoreContactUri(
        name = name,
        publicKey = publicKey,
        contactType = type.raw.toUByte(),
    )

    fun exportChannelUri(name: String, secret: ByteArray, regionScope: String? = null): String =
        exportMeshcoreChannelUri(
            name = name,
            secret = secret,
            regionScope = regionScope,
        )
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
) {
    private class UrlStructure(val scheme: String, val host: String, val path: String, val rawQuery: String?)

    companion object {
        fun parse(string: String): ParsedUrl? {
            val parts = structure(string) ?: return null
            val queryItems = parts.rawQuery?.let { decodeQueryItems(it) }
            if (parts.rawQuery != null && queryItems == null) return null
            return ParsedUrl(
                scheme = parts.scheme,
                host = parts.host,
                path = parts.path,
                queryItems = queryItems,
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

        private fun decodeQueryItems(query: String): List<Pair<String, String>>? = query.split('&').map { pair ->
            val eq = pair.indexOf('=')
            val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
            val rawValue = if (eq >= 0) pair.substring(eq + 1) else ""
            val key = percentDecodeUtf8(rawKey) ?: return null
            val value = percentDecodeUtf8(rawValue) ?: return null
            key to value
        }

        private const val SCHEME_SEPARATOR = "://"
    }
}

private fun List<Pair<String, String>>.firstValue(name: String): String? = firstOrNull { it.first == name }?.second
