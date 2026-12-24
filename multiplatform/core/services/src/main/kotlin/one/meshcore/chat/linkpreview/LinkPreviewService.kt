package one.meshcore.chat.linkpreview

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import one.meshcore.backup.MessageDto
import one.meshcore.chat.ImageDimensionReader
import one.meshcore.chat.ImagePixelSize
import one.meshcore.chat.ImageURLClassifier
import one.meshcore.chat.InlineImageCache
import one.meshcore.chat.InlineImageHttpResult
import one.meshcore.chat.PreviewLoadState
import one.meshcore.model.Uuid
import one.meshcore.network.awaitResponse
import one.meshcore.network.readBoundedBytes
import one.meshcore.suspendRunCatchingException
import one.meshcore.urlsafety.HostResolver
import one.meshcore.urlsafety.UrlSafetyChecker
import java.net.HttpURLConnection

data class LinkPreviewFetchResult(
    val url: String,
    val title: String?,
    val imageBytes: ByteArray?,
    val iconBytes: ByteArray?,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LinkPreviewFetchResult) return false
        return url == other.url &&
            title == other.title &&
            imageBytes.contentEqualsNullable(other.imageBytes) &&
            iconBytes.contentEqualsNullable(other.iconBytes)
    }

    override fun hashCode(): Int {
        var result = url.hashCode()
        result = 31 * result + (title?.hashCode() ?: 0)
        result = 31 * result + (imageBytes?.contentHashCode() ?: 0)
        result = 31 * result + (iconBytes?.contentHashCode() ?: 0)
        return result
    }
}

private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean =
    if (this == null || other == null) this === other else contentEquals(other)

interface LinkContentFetcher {
    suspend fun fetchHtml(url: String): String?

    suspend fun fetchImageBytes(url: String): ByteArray?

    suspend fun fetchIconBytes(url: String): ByteArray? = fetchImageBytes(url)

    suspend fun servesHtmlPage(url: String): Boolean = false

    suspend fun fetchInlineImage(url: String): InlineImageHttpResult = InlineImageHttpResult.Failed

    suspend fun probeImageDimensions(url: String): ImagePixelSize? =
        fetchImageBytes(url)?.let(ImageDimensionReader::read)
}

class LinkPreviewService(
    private val resolver: HostResolver,
    private val fetcher: LinkContentFetcher,
    private val isBlockedHost: suspend (String) -> Boolean = { false },
) : LinkMetadataFetcher {
    override suspend fun fetchMetadata(url: String): LinkPreviewFetchResult? {
        if (!UrlSafetyChecker.isSafe(url, resolver, isBlockedHost)) return null
        val html = fetcher.fetchHtml(url) ?: return null
        val scraped = HtmlMetadataParser.parse(html, url) ?: return null

        val imageBytes = scraped.imageUrl?.let { fetchImageIfSafe(it) }
        val iconBytes = scraped.iconUrl?.let { fetchIconIfSafe(it) }

        if (scraped.title == null && imageBytes == null && iconBytes == null) return null
        return LinkPreviewFetchResult(url = url, title = scraped.title, imageBytes = imageBytes, iconBytes = iconBytes)
    }

    override suspend fun isDirectFetchAllowed(url: String): Boolean =
        UrlSafetyChecker.isSafe(url, resolver, isBlockedHost)

    override suspend fun servesHtmlPage(url: String): Boolean {
        if (!UrlSafetyChecker.isSafe(url, resolver, isBlockedHost)) return false
        return fetcher.servesHtmlPage(url)
    }

    override suspend fun probeImageDimensions(url: String): ImagePixelSize? {
        if (!UrlSafetyChecker.isSafe(url, resolver, isBlockedHost)) return null
        return fetcher.probeImageDimensions(url)
    }

    override suspend fun fetchInlineImage(url: String): InlineImageHttpResult {
        if (!UrlSafetyChecker.isSafe(url, resolver, isBlockedHost)) return InlineImageHttpResult.Failed
        return fetcher.fetchInlineImage(url)
    }

    private suspend fun fetchImageIfSafe(imageUrl: String): ByteArray? {
        if (!UrlSafetyChecker.isSafe(imageUrl, resolver, isBlockedHost)) return null
        return fetcher.fetchImageBytes(imageUrl)
    }

    private suspend fun fetchIconIfSafe(iconUrl: String): ByteArray? {
        if (!UrlSafetyChecker.isSafe(iconUrl, resolver, isBlockedHost)) return null
        return fetcher.fetchIconBytes(iconUrl)
    }
}

fun LinkPreviewController.detectUrl(message: MessageDto): String? {
    val url = synchronized(cacheLock) {
        detectedUrls.getOrPut(message.id) { LinkPreviewUrlExtractor.extractFirst(message.text) }
    }
    if (url != null) rehydrateInlineIfCached(message.id, url)
    return url
}

fun LinkPreviewController.requestPreviewFetch(message: MessageDto) {
    recoverOrphanedLoadingState(message.id)
    val state = synchronized(cacheLock) { previewStates[message.id] }
    if (state != null && state != PreviewLoadState.IDLE) {
        onRebuild(message.id)
        return
    }
    val url = detectUrl(message) ?: return
    replaceFetchJob(message.id) {
        if (routesToInlineImage(url)) {
            admitInlineImage(message.id, url, honorScopeGate = true)
        } else {
            fetchPreview(message.id, url)
        }
    }
}

fun LinkPreviewController.routesToInlineImage(url: String): Boolean {
    if (!ImageURLClassifier.isImageURL(url)) return false
    if (synchronized(cacheLock) { url in imageUrlsServingPages }) return false
    return !cache.inlineMedia.servesHtmlPageCached(ImageURLClassifier.directImageURL(url))
}

fun LinkPreviewController.onInlineImageLoadFailed(messageID: Uuid) {
    val url = synchronized(cacheLock) {
        val state = previewStates[messageID]
        if (state != PreviewLoadState.LOADING && state != PreviewLoadState.LOADED) {
            return
        }
        val detected = detectedUrls[messageID] ?: return
        loadedInline.remove(messageID)
        detected
    }
    replaceFetchJob(messageID) { rerouteToPagePreview(messageID, url) }
}

fun LinkPreviewController.manualFetch(message: MessageDto) {
    val url = synchronized(cacheLock) {
        if (previewStates[message.id] != PreviewLoadState.DISABLED) return
        detectedUrls[message.id] ?: return
    }
    replaceFetchJob(message.id) { launchFetch(message.id, url) }
}

fun LinkPreviewController.retryFetch(message: MessageDto) {
    val url = synchronized(cacheLock) {
        val state = previewStates[message.id]
        if (state == PreviewLoadState.MALWARE_WARNING || state == PreviewLoadState.LOADING) return
        detectedUrls[message.id] ?: return
    }
    val fetchUrl = ImageURLClassifier.directImageURL(url)
    replaceFetchJob(message.id) {
        cache.inlineMedia.clearInlineFailure(fetchUrl)
        if (routesToInlineImage(url)) {
            admitInlineImage(message.id, url, honorScopeGate = false)
        } else {
            runManualFetch(messageID = message.id, url = url)
        }
    }
}

internal fun LinkPreviewController.replaceFetchJob(messageID: Uuid, block: suspend () -> Unit) {
    lateinit var job: Job
    job = scope.launch(start = CoroutineStart.LAZY) {
        try {
            block()
        } finally {
            synchronized(cacheLock) {
                if (fetchJobs[messageID] === job) fetchJobs.remove(messageID)
            }
        }
    }
    val previous = synchronized(cacheLock) {
        val prev = fetchJobs[messageID]
        fetchJobs[messageID] = job
        prev
    }
    previous?.cancel()
    job.start()
}

internal suspend fun LinkPreviewController.clearCurrentFetchJob(messageID: Uuid) {
    val self = currentCoroutineContext().job
    synchronized(cacheLock) {
        if (fetchJobs[messageID] === self) fetchJobs.remove(messageID)
    }
}

private suspend fun LinkPreviewController.launchFetch(messageID: Uuid, url: String) = if (routesToInlineImage(url)) {
    admitInlineImage(messageID, url, honorScopeGate = false)
} else {
    runManualFetch(messageID, url)
}

private fun LinkPreviewController.rehydrateInlineIfCached(messageID: Uuid, url: String) {
    if (!routesToInlineImage(url)) return
    val canRehydrate = synchronized(cacheLock) {
        val existing = previewStates[messageID]
        existing == null ||
            existing == PreviewLoadState.IDLE ||
            existing == PreviewLoadState.DISABLED
    }
    if (!canRehydrate) return
    val cached = cache.inlineMedia.decodedInline(ImageURLClassifier.directImageURL(url)) ?: return
    synchronized(cacheLock) {
        val current = previewStates[messageID]
        if (current == null ||
            current == PreviewLoadState.IDLE ||
            current == PreviewLoadState.DISABLED
        ) {
            loadedInline[messageID] = cached
            previewStates[messageID] = PreviewLoadState.LOADED
        }
    }
}

class OkHttpLinkContentFetcher(
    private val client: Call.Factory,
    private val resolver: HostResolver,
    private val imageProcessor: PreviewImageProcessor,
    private val isBlockedHost: suspend (String) -> Boolean = { false },
) : LinkContentFetcher {
    override suspend fun fetchHtml(url: String): String? = withResponse(url, upgradeToHTTPS = true) { response ->
        boundedBody(response, HTML_BYTE_CAP) { it.contains(HTML_MIME_SUBSTRING) }?.decodeToString()
    }

    override suspend fun fetchImageBytes(url: String): ByteArray? {
        val bytes = withResponse(url, upgradeToHTTPS = true) { response ->
            boundedBody(response, IMAGE_BYTE_CAP, ::isRasterImageMime)
        } ?: return null
        if (ImageDimensionReader.read(bytes) == null) return null
        return imageProcessor.fit(bytes)
    }

    override suspend fun fetchIconBytes(url: String): ByteArray? {
        val bytes = withResponse(url, upgradeToHTTPS = true) { response ->
            boundedBody(response, ICON_BYTE_CAP, ::isRasterImageMime)
        } ?: return null
        if (ImageDimensionReader.read(bytes) == null) return null
        return imageProcessor.fitIcon(bytes)
    }

    override suspend fun servesHtmlPage(url: String): Boolean = withResponse(url, upgradeToHTTPS = true) { response ->
        response.isSuccessful && ImageURLClassifier.isHtmlContentType(response.contentTypeString())
    } ?: false

    override suspend fun probeImageDimensions(url: String): ImagePixelSize? =
        withResponse(url, upgradeToHTTPS = true, range = PROBE_BYTE_RANGE) { response ->
            if (response.code != HttpURLConnection.HTTP_OK &&
                response.code != HttpURLConnection.HTTP_PARTIAL
            ) {
                return@withResponse null
            }
            if (ImageURLClassifier.isHtmlContentType(response.contentTypeString())) return@withResponse null
            response.readBoundedBytes(PROBE_BYTE_CAP)?.let(ImageDimensionReader::read)
        }

    override suspend fun fetchInlineImage(url: String): InlineImageHttpResult =
        withResponse<InlineImageHttpResult>(url, upgradeToHTTPS = true) { response ->
            if (!response.isSuccessful) return@withResponse InlineImageHttpResult.Failed
            if (ImageURLClassifier.isHtmlContentType(response.contentTypeString())) {
                return@withResponse InlineImageHttpResult.HtmlPage
            }
            val bytes = response.readBoundedBytes(InlineImageCache.MAX_DOWNLOAD_BYTES)
                ?: return@withResponse InlineImageHttpResult.Failed
            if (ImageDimensionReader.read(bytes) == null) return@withResponse InlineImageHttpResult.Failed
            InlineImageHttpResult.Image(bytes)
        } ?: InlineImageHttpResult.Failed

    private suspend fun <T> withResponse(
        url: String,
        upgradeToHTTPS: Boolean = false,
        range: String? = null,
        consume: suspend (Response) -> T,
    ): T? = suspendRunCatchingException {
        var result: T? = null
        val hopReader = RedirectHopReader { current ->
            val request = Request.Builder()
                .url(current)
                .header(HEADER_USER_AGENT, USER_AGENT)
                .apply {
                    range?.let { header(HEADER_RANGE, it) }
                }
                .get()
                .build()
            client.newCall(request).awaitResponse().use { response ->
                if (response.code in REDIRECT_STATUS_RANGE) {
                    response.header(HEADER_LOCATION)
                } else {
                    // Consume this response before closing it; a second GET could return another redirect.
                    result = consume(response)
                    null
                }
            }
        }
        if (RedirectSafetyResolver.resolve(url, hopReader, resolver, upgradeToHTTPS, isBlockedHost) == null) {
            null
        } else {
            result
        }
    }.getOrNull()

    private fun isRasterImageMime(mime: String): Boolean =
        mime.startsWith(IMAGE_MIME_PREFIX) && SVG_MIME_SUBSTRING !in mime

    private suspend fun boundedBody(response: Response, byteCap: Int, acceptsMime: (String) -> Boolean): ByteArray? {
        if (!isAcceptable(response, acceptsMime)) return null
        return response.readBoundedBytes(byteCap)
    }

    private fun isAcceptable(response: Response, acceptsMime: (String) -> Boolean): Boolean {
        if (!response.isSuccessful) return false
        val mediaType = response.body.contentType()
        val mime = when {
            mediaType != null -> "${mediaType.type}/${mediaType.subtype}".lowercase()
            else -> response.header(HEADER_CONTENT_TYPE)
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
                ?.takeIf { '/' in it }
        }
        return mime != null && acceptsMime(mime)
    }

    private fun Response.contentTypeString(): String? = header(HEADER_CONTENT_TYPE) ?: body.contentType()?.toString()

    companion object {
        const val HTML_BYTE_CAP: Int = 512 * 1024

        const val IMAGE_BYTE_CAP: Int = 2 * 1024 * 1024

        const val ICON_BYTE_CAP: Int = 256 * 1024

        const val USER_AGENT: String = "MC1LinkPreview/1.0"

        const val PROBE_BYTE_CAP: Int = 1024 * 1024
        private const val PROBE_BYTE_RANGE = "bytes=0-65535"
        private const val HTML_MIME_SUBSTRING = "html"
        private const val IMAGE_MIME_PREFIX = "image/"
        private const val SVG_MIME_SUBSTRING = "svg"
        private const val HEADER_CONTENT_TYPE = "Content-Type"
        private const val HEADER_LOCATION = "Location"
        private const val HEADER_RANGE = "Range"
        private const val HEADER_USER_AGENT = "User-Agent"
        private val REDIRECT_STATUS_RANGE = 300..399
    }
}
