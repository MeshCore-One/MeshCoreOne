package one.meshcore.chat.linkpreview

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import one.meshcore.chat.PreviewLoadState
import one.meshcore.model.Uuid
import one.meshcore.network.SharedHttpClient
import one.meshcore.prefs.PreferencesStore
import one.meshcore.urlsafety.HostResolver
import one.meshcore.urlsafety.InetAddressHostResolver
import one.meshcore.urlsafety.IpAddressClassifier
import one.meshcore.urlsafety.MalwareDomainFilter
import one.meshcore.urlsafety.UrlComponents
import one.meshcore.urlsafety.UrlSafetyChecker
import one.meshcore.urlsafety.createMalwareDomainFilter
import one.meshcore.urlsafety.malwareBlocklistHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.math.sqrt

data class LinkPreviewMetadata(val title: String?, val imageUrl: String?, val iconUrl: String?)

object HtmlMetadataParser {
    private const val OG_IMAGE = "og:image"
    private const val TWITTER_IMAGE = "twitter:image"
    private const val OG_TITLE = "og:title"
    private const val OG_SITE_NAME = "og:site_name"
    private const val CONTENT_ATTR = "content"
    private const val HREF_ATTR = "href"

    fun parse(html: String, baseUrl: String): LinkPreviewMetadata? {
        val document = Jsoup.parse(html, baseUrl)
        return previewFrom(metaTags(document), document)
    }

    private fun metaTags(document: Document): MetaTags {
        val tags = MetaTags()
        for (meta in document.select("meta")) {
            val content = meta.attr(CONTENT_ATTR).ifEmpty { null } ?: continue
            tags.record(metaProperty(meta), content, meta)
        }
        return tags
    }

    private fun metaProperty(meta: Element): String? =
        meta.attr("property").ifEmpty { null } ?: meta.attr("name").ifEmpty { null }

    private fun previewFrom(tags: MetaTags, document: Document): LinkPreviewMetadata? {
        val imageUrl = (tags.ogImageElement ?: tags.twitterImageElement)?.let { httpUrl(it.absUrl(CONTENT_ATTR)) }
        val iconUrl = selectIconUrl(document)
        val title = tags.ogTitle ?: document.title().ifEmpty { null } ?: tags.siteName
        if (title == null && imageUrl == null && iconUrl == null) return null
        return LinkPreviewMetadata(title = title, imageUrl = imageUrl, iconUrl = iconUrl)
    }

    private fun selectIconUrl(document: Document): String? {
        val candidates = document.select("link[rel][href]").mapNotNull(::candidateIcon)
        return candidates.firstOrNull { it.isTouch }?.url ?: candidates.firstOrNull()?.url
    }

    private fun candidateIcon(link: Element): IconCandidate? {
        val mime = link.attr("type").lowercase()
        if (SVG_TOKEN in mime) return null
        val tokens = link.attr("rel").lowercase().split(' ', '\t', '\n', '\r')
        val isTouch = "apple-touch-icon" in tokens || "apple-touch-icon-precomposed" in tokens
        val isStandard = "icon" in tokens
        if (!isTouch && !isStandard) return null
        val resolved = httpUrl(link.absUrl(HREF_ATTR)) ?: return null
        val path = resolved.substringBefore('?').substringBefore('#').lowercase()
        if (path.endsWith(SVG_EXTENSION)) return null
        return IconCandidate(url = resolved, isTouch = isTouch)
    }

    private class IconCandidate(val url: String, val isTouch: Boolean)

    private const val SVG_TOKEN = "svg"
    private const val SVG_EXTENSION = ".svg"

    private class MetaTags {
        var ogImageElement: Element? = null
        var twitterImageElement: Element? = null
        var ogTitle: String? = null
        var siteName: String? = null

        fun record(property: String?, content: String, meta: Element) {
            when {
                ogImageElement == null && property == OG_IMAGE -> ogImageElement = meta
                twitterImageElement == null && property == TWITTER_IMAGE -> twitterImageElement = meta
                ogTitle == null && property == OG_TITLE -> ogTitle = content
                siteName == null && property == OG_SITE_NAME -> siteName = content
            }
        }
    }

    private fun httpUrl(resolved: String): String? =
        resolved.takeIf { it.startsWith("http://") || it.startsWith("https://") }
}

fun createLinkPreviewCache(
    settings: LinkPreviewSettings,
    scope: CoroutineScope,
    sharedHttp: SharedHttpClient? = null,
    now: () -> Double = { 0.0 },
    fetchContext: CoroutineContext = Dispatchers.IO,
    imageProcessor: PreviewImageProcessor,
    store: LinkPreviewStore,
    isBlockedHost: suspend (String) -> Boolean = { false },
): LinkPreviewCache {
    val httpClient = linkPreviewHttpClient(sharedHttp)
    return LinkPreviewCache(
        fetcher = LinkPreviewService(
            resolver = InetAddressHostResolver,
            fetcher = OkHttpLinkContentFetcher(
                client = httpClient,
                resolver = InetAddressHostResolver,
                imageProcessor = imageProcessor,
                isBlockedHost = isBlockedHost,
            ),
            isBlockedHost = isBlockedHost,
        ),
        store = store,
        preferences = LinkPreviewPreferences(settings),
        scope = scope,
        now = now,
        fetchContext = fetchContext,
    )
}

fun defaultMalwareDomainFilter(
    cacheDirectory: File,
    preferences: PreferencesStore,
    scope: CoroutineScope,
    sharedHttp: SharedHttpClient? = null,
    workContext: CoroutineContext = Dispatchers.Default,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): MalwareDomainFilter = createMalwareDomainFilter(
    cacheDirectory = cacheDirectory,
    preferences = preferences,
    scope = scope,
    httpClient = malwareBlocklistHttpClient(sharedHttp),
    workContext = workContext,
    ioDispatcher = ioDispatcher,
)

fun linkPreviewHttpClient(sharedHttp: SharedHttpClient? = null, dns: Dns = ValidatingPublicDns): OkHttpClient =
    (sharedHttp?.okHttpClient ?: OkHttpClient()).newBuilder()
        .dns(dns)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

internal object ValidatingPublicDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val resolved = Dns.SYSTEM.lookup(hostname)
        if (resolved.isEmpty() || resolved.any { IpAddressClassifier.isPrivateOrReserved(it.address) }) {
            throw UnknownHostException("Refusing non-public address for $hostname")
        }
        return resolved
    }
}

private const val REQUEST_TIMEOUT_SECONDS = 5L

internal suspend fun LinkPreviewController.fetchPreview(messageID: Uuid, url: String) {
    if (isMalware(url)) {
        transition(messageID, PreviewLoadState.MALWARE_WARNING)
        clearCurrentFetchJob(messageID)
        return
    }
    transition(messageID, PreviewLoadState.LOADING)
    apply(messageID, guarded(messageID) { cache.preview(url, isChannelMessage()) } ?: return)
}

internal suspend fun LinkPreviewController.runManualFetch(messageID: Uuid, url: String) {
    if (isMalware(url)) {
        transition(messageID, PreviewLoadState.MALWARE_WARNING)
        clearCurrentFetchJob(messageID)
        return
    }
    transition(messageID, PreviewLoadState.LOADING)
    apply(messageID, guarded(messageID) { cache.manualFetch(url) } ?: return)
}

internal suspend inline fun <T> LinkPreviewController.guarded(messageID: Uuid, block: () -> T): T? = try {
    block()
} catch (cancellation: CancellationException) {
    val self = currentCoroutineContext().job
    val shouldRebuild = synchronized(cacheLock) {
        val current = fetchJobs[messageID]
        if (current == null || current === self) {
            if (current === self) fetchJobs.remove(messageID)
            resetOrphanedLoadingLocked(messageID)
        } else {
            false
        }
    }
    if (shouldRebuild) onRebuild(messageID)
    throw cancellation
}

internal fun LinkPreviewController.recoverOrphanedLoadingState(messageID: Uuid) {
    val shouldRebuild = synchronized(cacheLock) {
        if (fetchJobs[messageID] != null) return
        resetOrphanedLoadingLocked(messageID)
    }
    if (shouldRebuild) onRebuild(messageID)
}

internal fun LinkPreviewController.resetOrphanedLoadingLocked(messageID: Uuid): Boolean {
    if (previewStates[messageID] != PreviewLoadState.LOADING) return false
    previewStates[messageID] = PreviewLoadState.IDLE
    return true
}

private suspend fun LinkPreviewController.apply(messageID: Uuid, result: LinkPreviewResult) {
    when (result) {
        is LinkPreviewResult.Loaded -> {
            synchronized(cacheLock) {
                loadedPreviews[messageID] = result.data
                previewStates[messageID] = PreviewLoadState.LOADED
            }
            onRebuild(messageID)
        }

        LinkPreviewResult.NoPreviewAvailable -> transition(messageID, PreviewLoadState.NO_PREVIEW)
        LinkPreviewResult.Disabled -> transition(messageID, PreviewLoadState.DISABLED)
    }
    clearCurrentFetchJob(messageID)
}

internal suspend fun LinkPreviewController.isMalware(url: String): Boolean {
    val host = UrlComponents.parse(url)?.host ?: return false
    return malwareFilter.isBlocked(host)
}

internal fun LinkPreviewController.transition(messageID: Uuid, state: PreviewLoadState) {
    synchronized(cacheLock) { previewStates[messageID] = state }
    onRebuild(messageID)
}

fun interface PreviewImageProcessor {
    fun fit(bytes: ByteArray): ByteArray?

    fun fitIcon(bytes: ByteArray): ByteArray? = fit(bytes)

    companion object {
        const val MAX_PIXEL_SIZE: Int = 2000

        const val MAX_ENCODED_BYTES: Int = 500 * 1024

        const val MAX_ICON_PIXEL_SIZE: Int = 96

        const val MAX_ICON_ENCODED_BYTES: Int = 32 * 1024

        const val INITIAL_JPEG_QUALITY: Int = 90

        const val MIN_JPEG_QUALITY: Int = 10

        const val JPEG_QUALITY_STEP: Int = 10

        fun sampleSize(width: Int, height: Int, maxPixelSize: Int = MAX_PIXEL_SIZE): Int {
            var sample = 1
            while (width / (sample * 2) >= maxPixelSize || height / (sample * 2) >= maxPixelSize) {
                sample *= 2
            }
            return sample
        }

        fun fitEncoded(
            width: Int,
            height: Int,
            encodeAtQuality: (Int) -> ByteArray,
            encodeScaled: (Int, Int) -> ByteArray,
            maxEncodedBytes: Int = MAX_ENCODED_BYTES,
        ): ByteArray {
            var quality = INITIAL_JPEG_QUALITY
            var encoded = encodeAtQuality(quality)
            while (encoded.size > maxEncodedBytes && quality > MIN_JPEG_QUALITY) {
                quality -= JPEG_QUALITY_STEP
                encoded = encodeAtQuality(quality)
            }
            if (encoded.size <= maxEncodedBytes) return encoded
            val scale = sqrt(maxEncodedBytes.toDouble() / encoded.size)
            return encodeScaled(
                (width * scale).toInt().coerceAtLeast(1),
                (height * scale).toInt().coerceAtLeast(1),
            )
        }
    }
}

fun interface RedirectHopReader {
    suspend fun redirectLocation(url: String): String?
}

object RedirectSafetyResolver {
    const val MAX_REDIRECTS: Int = 5
    private const val HTTP_DEFAULT_PORT = 80
    private const val HTTPS_DEFAULT_PORT = 443

    suspend fun resolve(
        startUrl: String,
        hopReader: RedirectHopReader,
        resolver: HostResolver,
        upgradeToHTTPS: Boolean = false,
        isBlockedHost: suspend (String) -> Boolean = { false },
    ): String? {
        var current = normalize(startUrl, upgradeToHTTPS) ?: return null
        if (!UrlSafetyChecker.isSafe(current, resolver, isBlockedHost)) return null
        repeat(MAX_REDIRECTS) {
            when (val hop = nextHop(current, hopReader, resolver, upgradeToHTTPS, isBlockedHost)) {
                is Hop.Finished -> return hop.url
                is Hop.Follow -> current = hop.url
            }
        }
        return when (val finalHop = nextHop(current, hopReader, resolver, upgradeToHTTPS, isBlockedHost)) {
            is Hop.Finished -> finalHop.url
            is Hop.Follow -> null
        }
    }

    private suspend fun nextHop(
        current: String,
        hopReader: RedirectHopReader,
        resolver: HostResolver,
        upgradeToHTTPS: Boolean,
        isBlockedHost: suspend (String) -> Boolean,
    ): Hop {
        val location = hopReader.redirectLocation(current) ?: return Hop.Finished(current)
        val absolute = resolveRelative(base = current, location = location) ?: return Hop.Finished(null)
        val destination = normalize(absolute, upgradeToHTTPS) ?: return Hop.Finished(null)
        if (destination == current || !UrlSafetyChecker.isSafe(destination, resolver, isBlockedHost)) {
            return Hop.Finished(null)
        }
        return Hop.Follow(destination)
    }

    private fun normalize(url: String, upgradeToHTTPS: Boolean): String? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        if (parsed.host.isEmpty()) return null
        if (!upgradeToHTTPS) return parsed.toString()
        return parsed.newBuilder()
            .scheme("https")
            .apply {
                if (parsed.port == HTTP_DEFAULT_PORT) {
                    port(HTTPS_DEFAULT_PORT)
                }
            }
            .build()
            .toString()
    }

    private fun resolveRelative(base: String, location: String): String? =
        base.toHttpUrlOrNull()?.resolve(location)?.toString()

    private sealed interface Hop {
        data class Follow(val url: String) : Hop

        data class Finished(val url: String?) : Hop
    }
}
