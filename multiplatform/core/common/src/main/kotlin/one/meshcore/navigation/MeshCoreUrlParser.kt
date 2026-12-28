package one.meshcore.navigation

import androidx.compose.runtime.Immutable
import one.meshcore.model.ContactType
import one.meshcore.model.toUppercaseHex
import uniffi.mc1_codecs.ParsedMeshCoreUrl
import uniffi.mc1_codecs.ParsedSendMessageKind
import uniffi.mc1_ffi.exportMeshcoreChannelUri
import uniffi.mc1_ffi.exportMeshcoreContactUri
import uniffi.mc1_ffi.normalizeMeshcoreRegionScope
import uniffi.mc1_ffi.parseMeshcoreUrl

@Immutable
sealed interface MeshCoreDeepLink {
    @Immutable
    class Channel(
        val name: String,
        val secret: ByteArray,
        val regionScope: String? = null,
        val hasHashtagSecretMismatch: Boolean = false,
    ) : MeshCoreDeepLink {
        val id: String get() = secret.toUppercaseHex()

        override fun equals(other: Any?): Boolean = this === other ||
            (
                other is Channel &&
                    name == other.name &&
                    regionScope == other.regionScope &&
                    hasHashtagSecretMismatch == other.hasHashtagSecretMismatch &&
                    secret.contentEquals(other.secret)
                )

        override fun hashCode(): Int {
            var result = name.hashCode()
            result = 31 * result + secret.contentHashCode()
            result = 31 * result + regionScope.hashCode()
            result = 31 * result + hasHashtagSecretMismatch.hashCode()
            return result
        }
    }

    @Immutable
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

    @Immutable
    data class Map(val latitude: Double, val longitude: Double) : MeshCoreDeepLink

    @Immutable
    data class SendMessage(val kind: Kind, val targetId: String, val text: String, val targetLabel: String? = null) :
        MeshCoreDeepLink {
        enum class Kind { CONTACT, CHANNEL }
    }

    @Immutable
    data class SendAdvert(val flood: Boolean) : MeshCoreDeepLink
}

object MeshCoreUrlParser {
    const val SCHEME = "meshcore"

    const val CHANNEL_SECRET_SIZE_BYTES = 16

    const val PUBLIC_KEY_SIZE_BYTES = 32

    private const val SCHEME_PREFIX = "$SCHEME://"
    private val DEFAULT_CONTACT_TYPE = ContactType.CHAT

    fun parse(string: String): MeshCoreDeepLink? {
        if (!string.startsWith(SCHEME_PREFIX)) return null
        return when (val parsed = parseMeshcoreUrl(string)) {
            is ParsedMeshCoreUrl.Channel -> MeshCoreDeepLink.Channel(
                name = parsed.name,
                secret = parsed.secret,
                regionScope = parsed.regionScope,
                hasHashtagSecretMismatch = parsed.hasHashtagSecretMismatch,
            )
            is ParsedMeshCoreUrl.Contact -> MeshCoreDeepLink.Contact(
                name = parsed.name,
                publicKey = parsed.publicKey,
                type = ContactType.fromRaw(parsed.contactType.toInt()) ?: DEFAULT_CONTACT_TYPE,
            )
            is ParsedMeshCoreUrl.Map -> MeshCoreDeepLink.Map(
                latitude = parsed.latitude,
                longitude = parsed.longitude,
            )
            is ParsedMeshCoreUrl.SendMessage -> MeshCoreDeepLink.SendMessage(
                kind = when (parsed.kind) {
                    ParsedSendMessageKind.CONTACT -> MeshCoreDeepLink.SendMessage.Kind.CONTACT
                    ParsedSendMessageKind.CHANNEL -> MeshCoreDeepLink.SendMessage.Kind.CHANNEL
                },
                targetId = parsed.targetId,
                text = parsed.text,
                targetLabel = parsed.targetLabel,
            )
            is ParsedMeshCoreUrl.SendAdvert -> MeshCoreDeepLink.SendAdvert(flood = parsed.flood)
            null -> null
        }
    }

    fun parseChannelUrl(string: String): MeshCoreDeepLink.Channel? = parse(string) as? MeshCoreDeepLink.Channel

    fun normalizedRegionScope(value: String?): String? = normalizeMeshcoreRegionScope(value)

    fun parseContactUrl(string: String): MeshCoreDeepLink.Contact? = parse(string) as? MeshCoreDeepLink.Contact

    fun parseSendMessageUrl(string: String): MeshCoreDeepLink.SendMessage? =
        parse(string) as? MeshCoreDeepLink.SendMessage

    fun parseSendAdvertUrl(string: String): MeshCoreDeepLink.SendAdvert? = parse(string) as? MeshCoreDeepLink.SendAdvert

    fun parseMapUrl(string: String): MeshCoreDeepLink.Map? = parse(string) as? MeshCoreDeepLink.Map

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
