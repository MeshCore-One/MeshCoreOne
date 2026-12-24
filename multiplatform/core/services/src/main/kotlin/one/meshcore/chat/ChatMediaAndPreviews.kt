package one.meshcore.chat

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import one.meshcore.avatar.avatarMemoryCacheKey
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.chat.linkpreview.LinkPreviewCache
import one.meshcore.chat.linkpreview.LinkPreviewResult
import one.meshcore.chat.linkpreview.LinkPreviewUrlExtractor
import one.meshcore.model.Uuid
import one.meshcore.model.toLowercaseHex

class InlineImagePrefetcher(
    private val cache: LinkPreviewCache,
    private val dimensionsStore: InlineImageDimensionsStore?,
) {
    @Suppress("TooGenericExceptionCaught")
    suspend fun prefetch(text: String, isChannelMessage: Boolean, allowImageProbes: Boolean) {
        val urls = LinkPreviewUrlExtractor.extractAll(text)
        if (urls.isEmpty()) return
        coroutineScope {
            urls.map { url ->
                async {
                    try {
                        if (ImageURLClassifier.isImageURL(url)) {
                            prefetchImage(url, allowImageProbes)
                        } else {
                            prefetchCard(url, isChannelMessage)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        Unit
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun prefetchImage(url: String, allowImageProbes: Boolean) {
        if (!allowImageProbes) return
        val store = dimensionsStore ?: return
        val probeUrl = ImageURLClassifier.directImageURL(url)
        if (store.aspect(probeUrl) != null) return
        val size = cache.probeImageDimensions(probeUrl) ?: return
        store.save(probeUrl, size.width, size.height)
    }

    private suspend fun prefetchCard(url: String, isChannelMessage: Boolean) {
        val result = cache.preview(url, isChannelMessage)
        val loaded = result as? LinkPreviewResult.Loaded ?: return
        val size = heroPixelSize(loaded.data.imageWidth, loaded.data.imageHeight) ?: return
        dimensionsStore?.save(url, size.width, size.height)
    }

    private fun heroPixelSize(width: Int?, height: Int?): ImagePixelSize? {
        if (width == null || height == null) return null
        return ImagePixelSize(width, height)
    }
}

data class LinkPreviewDataDto(
    val url: String,
    val title: String? = null,
    val imageWidth: Int? = null,
    val imageHeight: Int? = null,
    val fetchedAtEpochSeconds: Double = 0.0,
)

data class LinkPreviewFragmentState(val mode: Mode) {
    sealed interface Mode {
        data object Idle : Mode

        data class Loading(val url: String) : Mode

        data class Loaded(val preview: LinkPreviewDataDto, val image: ImageReference?, val icon: ImageReference?) :
            Mode

        data object NoPreview : Mode

        data class Disabled(val url: String) : Mode

        data class Legacy(val url: String, val title: String?, val image: ImageReference?, val icon: ImageReference?) :
            Mode
    }

    val primaryURL: String?
        get() = when (val mode = mode) {
            is Mode.Loaded -> mode.preview.url
            is Mode.Legacy -> mode.url
            Mode.Idle, is Mode.Loading, Mode.NoPreview, is Mode.Disabled -> null
        }
}

data class MapPreviewFragmentState(
    val latitude: Double,
    val longitude: Double,
    val isDark: Boolean,
    val isOffline: Boolean,
    val isReady: Boolean,
)

private const val MAP_PREVIEW_SUPPRESSED_CHANNEL_NAME = "wardriving"

fun suppressesMapPreviews(channel: ChannelDto?): Boolean {
    val trimmed = channel?.name?.trim() ?: return false
    val normalized = trimmed.removePrefix(HASHTAG_CHANNEL_PREFIX)
    return normalized.equals(MAP_PREVIEW_SUPPRESSED_CHANNEL_NAME, ignoreCase = true)
}

@Immutable
data class IncomingAvatarIdentity(
    val name: String,
    val matchedContactID: Uuid? = null,
    val imageRevision: Long? = null,
    val avatarHash: String? = null,
    val publicKeyHex: String? = null,
) {
    companion object {
        fun initials(name: String): IncomingAvatarIdentity =
            IncomingAvatarIdentity(name = name, matchedContactID = null, imageRevision = null, avatarHash = null)

        fun resolve(
            senderNodeName: String?,
            displayName: String,
            table: Map<String, IncomingAvatarIdentity>,
        ): IncomingAvatarIdentity {
            val raw = senderNodeName?.trim().orEmpty()
            if (raw.isNotEmpty()) {
                table[raw.lowercase()]?.let { return it }
            }
            return initials(name = displayName)
        }

        fun revision(of: ByteArray?): Long? {
            if (of == null || of.isEmpty()) return null
            return of.contentHashCode().toLong()
        }

        fun identitiesFrom(contacts: List<ContactDto>): Map<String, IncomingAvatarIdentity> {
            val counts = mutableMapOf<String, Int>()
            for (contact in contacts) {
                val key = contact.name.lowercase()
                counts[key] = (counts[key] ?: 0) + 1
            }
            val lookup = mutableMapOf<String, IncomingAvatarIdentity>()
            for (contact in contacts) {
                val key = contact.name.lowercase()
                if (counts[key] != 1) continue
                val hash = contact.avatarCacheKey
                    ?: contact.avatarImageData?.takeIf { it.isNotEmpty() }?.let(::avatarMemoryCacheKey)
                val rev = revision(contact.avatarImageData) ?: hash?.hashCode()?.toLong()
                lookup[key] = IncomingAvatarIdentity(
                    name = contact.name,
                    matchedContactID = contact.id,
                    imageRevision = rev,
                    avatarHash = hash,
                    publicKeyHex = contact.publicKey.takeIf { it.isNotEmpty() }?.toLowercaseHex(),
                )
            }
            return lookup
        }
    }
}
