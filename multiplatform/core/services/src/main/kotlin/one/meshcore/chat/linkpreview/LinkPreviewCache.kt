package one.meshcore.chat.linkpreview

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import one.meshcore.cache.CostBoundedLruCache
import one.meshcore.chat.BoundedNegativeUrlSet
import one.meshcore.chat.CachedDecodedImage
import one.meshcore.chat.ImageDimensionReader
import one.meshcore.chat.ImagePixelSize
import one.meshcore.chat.ImageURLClassifier
import one.meshcore.chat.InlineImageCache
import one.meshcore.chat.InlineImageHttpResult
import one.meshcore.chat.InlineImageResult
import one.meshcore.chat.LinkPreviewDataDto
import one.meshcore.chat.PreviewLoadState
import one.meshcore.chat.text.MentionUtilities
import one.meshcore.chat.text.UrlDetector
import one.meshcore.model.Uuid
import one.meshcore.runExceptionFallback
import one.meshcore.urlsafety.MalwareDomainFilter
import java.util.Collections
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

sealed interface LinkPreviewResult {
    data class Loaded(val data: LinkPreviewData) : LinkPreviewResult
    data object NoPreviewAvailable : LinkPreviewResult
    data object Disabled : LinkPreviewResult
}

fun interface LinkMetadataFetcher {
    suspend fun fetchMetadata(url: String): LinkPreviewFetchResult?

    suspend fun isDirectFetchAllowed(url: String): Boolean = false

    suspend fun servesHtmlPage(url: String): Boolean = false

    suspend fun probeImageDimensions(url: String): ImagePixelSize? = null

    suspend fun fetchInlineImage(url: String): InlineImageHttpResult = InlineImageHttpResult.Failed
}

class LinkPreviewCache(
    private val fetcher: LinkMetadataFetcher,
    private val store: LinkPreviewStore,
    private val preferences: LinkPreviewPreferences,
    private val scope: CoroutineScope,
    private val now: () -> Double = { 0.0 },
    maxConcurrentFetches: Int = DEFAULT_MAX_CONCURRENT_FETCHES,
    private val fetchContext: CoroutineContext = EmptyCoroutineContext,
) {
    private val mutex = Mutex()
    private val memory = CostBoundedLruCache<String, LinkPreviewData>(MAX_ENTRY_COUNT, MAX_TOTAL_COST_BYTES) {
        it.byteCost
    }
    private val negative = BoundedNegativeUrlSet(InlineImageCache.MAX_NEGATIVE_ENTRIES)
    private val inFlight = mutableMapOf<String, Deferred<LinkPreviewResult>>()
    private val fetchSemaphore = Semaphore(maxConcurrentFetches)
    private var savesSincePrune = 0
    private val inlineImages = InlineImageCache(
        fetchBody = { fetcher.fetchInlineImage(it) },
        scope = scope,
        maxConcurrentFetches = maxConcurrentFetches,
        fetchContext = fetchContext,
    )

    suspend fun preview(url: String, isChannelMessage: Boolean): LinkPreviewResult {
        suspend fun negativeOrCached(): LinkPreviewResult? {
            if (mutex.withLock { url in negative }) return LinkPreviewResult.NoPreviewAvailable
            val cached = checkCaches(url) ?: return null
            return LinkPreviewResult.Loaded(cached)
        }
        val early = negativeOrCached()
            ?: if (!preferences.shouldAutoResolve(isChannelMessage)) LinkPreviewResult.Disabled else null
        return early ?: fetchCoalesced(url)
    }

    suspend fun manualFetch(url: String): LinkPreviewResult {
        checkCaches(url)?.let { return LinkPreviewResult.Loaded(it) }
        mutex.withLock { negative.remove(url) }
        return fetchCoalesced(url)
    }

    val inlineMedia = InlineMedia()

    inner class InlineMedia {
        suspend fun isDirectFetchAllowed(url: String): Boolean = fetcher.isDirectFetchAllowed(url)

        suspend fun servesHtmlPage(url: String): Boolean =
            inlineImages.servesHtmlPage(url) || fetcher.servesHtmlPage(url)

        fun servesHtmlPageCached(url: String): Boolean = inlineImages.servesHtmlPage(url)

        suspend fun markServesHtmlPage(url: String) {
            inlineImages.markServesHtmlPage(url)
        }

        suspend fun fetchInlineImageData(url: String): InlineImageResult = inlineImages.fetchImageData(url)

        fun decodedInline(url: String): CachedDecodedImage? = inlineImages.decoded(url)

        suspend fun storeDecodedInline(entry: CachedDecodedImage, url: String) {
            inlineImages.storeDecoded(entry, url)
        }

        suspend fun clearInlineFailure(url: String) {
            inlineImages.clearFailure(url)
        }
    }

    fun shouldShowPreview(): Boolean = preferences.shouldShowPreview

    fun shouldAutoResolve(isChannelMessage: Boolean): Boolean = preferences.shouldAutoResolve(isChannelMessage)

    suspend fun probeImageDimensions(url: String): ImagePixelSize? = fetcher.probeImageDimensions(url)

    private suspend fun checkCaches(url: String): LinkPreviewData? {
        suspend fun loadPersisted(): LinkPreviewData? {
            val persisted = runExceptionFallback(onFailure = { null }) { store.fetchLinkPreview(url) } ?: return null
            mutex.withLock { memory.put(url, persisted) }
            return persisted
        }
        return mutex.withLock { memory.get(url) } ?: loadPersisted()
    }

    private suspend fun fetchCoalesced(url: String): LinkPreviewResult {
        var createdToStart: Deferred<LinkPreviewResult>? = null
        val deferred = mutex.withLock {
            inFlight[url] ?: run {
                lateinit var created: Deferred<LinkPreviewResult>
                created = scope.async(context = fetchContext, start = CoroutineStart.LAZY) {
                    try {
                        performFetch(url)
                    } finally {
                        withContext(NonCancellable) {
                            mutex.withLock { if (inFlight[url] === created) inFlight.remove(url) }
                        }
                    }
                }
                inFlight[url] = created
                createdToStart = created
                created
            }
        }
        createdToStart?.start()
        return deferred.await()
    }

    private suspend fun performFetch(url: String): LinkPreviewResult = fetchSemaphore.withPermit {
        val metadata = fetcher.fetchMetadata(url)
        if (metadata == null) {
            mutex.withLock { negative.add(url) }
            return@withPermit LinkPreviewResult.NoPreviewAvailable
        }
        val hero = metadata.imageBytes?.let { ImageDimensionReader.read(it) }
        val data = LinkPreviewData(
            url = url,
            title = metadata.title,
            imageBytes = metadata.imageBytes,
            iconBytes = metadata.iconBytes,
            imageWidth = hero?.width,
            imageHeight = hero?.height,
            fetchedAtEpochSeconds = now(),
        )
        mutex.withLock { memory.put(url, data) }
        runExceptionFallback(onFailure = {}) { store.saveLinkPreview(data) }
        val shouldPrune = mutex.withLock {
            savesSincePrune += 1
            if (savesSincePrune >= PRUNE_EVERY_N_SAVES) {
                savesSincePrune = 0
                true
            } else {
                false
            }
        }
        if (shouldPrune) pruneDiskCache()
        LinkPreviewResult.Loaded(data)
    }

    suspend fun trimMemory() {
        mutex.withLock {
            memory.clear()
        }
        inlineImages.trimMemory()
    }

    suspend fun clear() {
        mutex.withLock {
            memory.clear()
            negative.clear()
        }
        inlineImages.clear()
    }

    suspend fun pruneDiskCache() {
        val cutoff = (now() - DISK_TTL_SECONDS).coerceAtLeast(0.0)
        runExceptionFallback(onFailure = {}) {
            store.pruneLinkPreviews(olderThanEpochSeconds = cutoff, maxRows = MAX_DISK_ROWS)
        }
    }

    private companion object {
        const val MAX_ENTRY_COUNT = 100
        const val MAX_TOTAL_COST_BYTES = 10 * 1024 * 1024
        const val DEFAULT_MAX_CONCURRENT_FETCHES = 3
        const val DISK_TTL_SECONDS = 30.0 * 24 * 60 * 60
        const val MAX_DISK_ROWS = 500
        const val PRUNE_EVERY_N_SAVES = 20
    }
}

internal suspend fun LinkPreviewController.admitInlineImage(messageID: Uuid, url: String, honorScopeGate: Boolean) {
    val fetchUrl = ImageURLClassifier.directImageURL(url)
    if (stopBeforeFetch(messageID, url, fetchUrl, honorScopeGate)) return
    transition(messageID, PreviewLoadState.LOADING)
    val result = guarded(messageID) { cache.inlineMedia.fetchInlineImageData(fetchUrl) } ?: return
    applyInline(messageID, url, fetchUrl, result)
}

private suspend fun LinkPreviewController.stopBeforeFetch(
    messageID: Uuid,
    url: String,
    fetchUrl: String,
    honorScopeGate: Boolean,
): Boolean {
    if (blockedByScope(messageID, fetchUrl, honorScopeGate)) return true
    if (isMalware(fetchUrl)) {
        transition(messageID, PreviewLoadState.MALWARE_WARNING)
        clearCurrentFetchJob(messageID)
        return true
    }
    if (!cache.inlineMedia.isDirectFetchAllowed(fetchUrl)) {
        transition(messageID, PreviewLoadState.NO_PREVIEW)
        clearCurrentFetchJob(messageID)
        return true
    }
    return paintedFromCacheOrPage(messageID, url, fetchUrl)
}

private suspend fun LinkPreviewController.blockedByScope(
    messageID: Uuid,
    fetchUrl: String,
    honorScopeGate: Boolean,
): Boolean {
    if (!honorScopeGate || cache.shouldAutoResolve(isChannelMessage())) return false
    val cached = cache.inlineMedia.decodedInline(fetchUrl)
    if (cached != null) {
        synchronized(cacheLock) {
            loadedInline[messageID] = cached
            previewStates[messageID] = PreviewLoadState.LOADED
        }
        onRebuild(messageID)
    } else {
        transition(messageID, PreviewLoadState.DISABLED)
    }
    clearCurrentFetchJob(messageID)
    return true
}

private suspend fun LinkPreviewController.paintedFromCacheOrPage(
    messageID: Uuid,
    url: String,
    fetchUrl: String,
): Boolean {
    if (paintDecoded(messageID, fetchUrl)) return true
    if (cache.inlineMedia.servesHtmlPage(fetchUrl)) {
        rerouteToPagePreview(messageID, url)
        return true
    }
    return false
}

private suspend fun LinkPreviewController.paintDecoded(messageID: Uuid, fetchUrl: String): Boolean {
    val cached = cache.inlineMedia.decodedInline(fetchUrl) ?: return false
    synchronized(cacheLock) {
        loadedInline[messageID] = cached
        previewStates[messageID] = PreviewLoadState.LOADED
    }
    onRebuild(messageID)
    clearCurrentFetchJob(messageID)
    return true
}

private suspend fun LinkPreviewController.applyInline(
    messageID: Uuid,
    url: String,
    fetchUrl: String,
    result: InlineImageResult,
) {
    when (result) {
        is InlineImageResult.Loaded -> {
            val isGIF = ImageDimensionReader.isGifData(result.data)
            val entry = CachedDecodedImage(bytes = result.data, isGIF = isGIF)
            cache.inlineMedia.storeDecodedInline(entry, fetchUrl)
            synchronized(cacheLock) {
                loadedInline[messageID] = entry
                previewStates[messageID] = PreviewLoadState.LOADED
            }
            onRebuild(messageID)
        }
        InlineImageResult.Loading -> transition(messageID, PreviewLoadState.IDLE)
        InlineImageResult.NotImage -> rerouteToPagePreview(messageID, url)
        InlineImageResult.Failed -> transition(messageID, PreviewLoadState.NO_PREVIEW)
    }
    clearCurrentFetchJob(messageID)
}

internal suspend fun LinkPreviewController.rerouteToPagePreview(messageID: Uuid, url: String) {
    val reroute = if (cache.shouldShowPreview()) {
        PreviewLoadState.IDLE
    } else {
        PreviewLoadState.NO_PREVIEW
    }
    val twins = synchronized(cacheLock) {
        imageUrlsServingPages.add(url)
        previewStates[messageID] = reroute
        detectedUrls.entries.mapNotNull { (twinID, twinUrl) ->
            val sameLoadingTwin = twinID != messageID &&
                twinUrl == url &&
                previewStates[twinID] == PreviewLoadState.LOADING
            if (sameLoadingTwin) {
                previewStates[twinID] = reroute
                twinID
            } else {
                null
            }
        }
    }
    cache.inlineMedia.markServesHtmlPage(ImageURLClassifier.directImageURL(url))
    for (twinID in twins) {
        onRebuild(twinID)
    }
    if (reroute == PreviewLoadState.NO_PREVIEW) {
        onRebuild(messageID)
        clearCurrentFetchJob(messageID)
        return
    }
    fetchPreview(messageID, url)
}

class LinkPreviewController(
    internal val cache: LinkPreviewCache,
    internal val malwareFilter: MalwareDomainFilter,
    val scope: CoroutineScope,
    internal val isChannelMessage: () -> Boolean,
    internal val onRebuild: (Uuid) -> Unit,
) {
    internal val cacheLock = Any()
    internal val previewStates: MutableMap<Uuid, PreviewLoadState> = boundedLruMap(MAX_TRACKED_MESSAGE_ENTRIES)
    internal val detectedUrls: MutableMap<Uuid, String?> = boundedLruMap(MAX_TRACKED_MESSAGE_ENTRIES)
    internal val loadedPreviews: MutableMap<Uuid, LinkPreviewData> = boundedLruMap(MAX_CONTROLLER_CACHE_ENTRIES)
    internal val loadedInline: MutableMap<Uuid, CachedDecodedImage> = boundedLruMap(MAX_CONTROLLER_CACHE_ENTRIES)
    internal val fetchJobs = mutableMapOf<Uuid, Job>()

    internal val imageUrlsServingPages: MutableSet<String> =
        Collections.newSetFromMap(boundedLruMap<String, Boolean>(MAX_SERVING_PAGE_URLS))

    private companion object {
        const val MAX_CONTROLLER_CACHE_ENTRIES = 64
        const val MAX_TRACKED_MESSAGE_ENTRIES = 512
        const val MAX_SERVING_PAGE_URLS = 256
        const val LRU_LOAD_FACTOR = 0.75f

        fun <K, V> boundedLruMap(maxEntries: Int): MutableMap<K, V> =
            object : LinkedHashMap<K, V>(maxEntries, LRU_LOAD_FACTOR, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > maxEntries
            }
    }
}

data class LinkPreviewData(
    val url: String,
    val title: String? = null,
    val imageBytes: ByteArray? = null,
    val iconBytes: ByteArray? = null,
    val imageWidth: Int? = null,
    val imageHeight: Int? = null,
    val fetchedAtEpochSeconds: Double = 0.0,
) {
    val byteCost: Int get() = (imageBytes?.size ?: 0) + (iconBytes?.size ?: 0)

    override fun equals(other: Any?): Boolean =
        this === other || (other is LinkPreviewData && eqFields().contentDeepEquals(other.eqFields()))

    override fun hashCode(): Int = eqFields().contentDeepHashCode()

    private fun eqFields(): Array<Any?> =
        arrayOf(url, title, imageBytes, iconBytes, imageWidth, imageHeight, fetchedAtEpochSeconds)
}

interface LinkPreviewStore {
    suspend fun fetchLinkPreview(url: String): LinkPreviewData?

    suspend fun saveLinkPreview(data: LinkPreviewData)

    suspend fun pruneLinkPreviews(olderThanEpochSeconds: Double, maxRows: Int) = Unit
}

fun LinkPreviewController.rehydrate(messageID: Uuid, data: LinkPreviewData, notify: Boolean = true) {
    val changed = synchronized(cacheLock) {
        if (previewStates[messageID] == PreviewLoadState.MALWARE_WARNING) return
        loadedPreviews[messageID] = data
        val stateChanged = previewStates[messageID] != PreviewLoadState.LOADED
        if (stateChanged) {
            previewStates[messageID] = PreviewLoadState.LOADED
        }
        stateChanged
    }
    if (notify && changed) {
        onRebuild(messageID)
    }
}

fun LinkPreviewController.cancel(messageID: Uuid) {
    synchronized(cacheLock) { fetchJobs.remove(messageID) }?.cancel()
}

fun LinkPreviewController.cleanup(messageID: Uuid) {
    val job = synchronized(cacheLock) {
        previewStates.remove(messageID)
        detectedUrls.remove(messageID)
        loadedPreviews.remove(messageID)
        loadedInline.remove(messageID)
        fetchJobs.remove(messageID)
    }
    job?.cancel()
}

fun LinkPreviewController.clear() {
    val jobs = synchronized(cacheLock) {
        previewStates.clear()
        detectedUrls.clear()
        loadedPreviews.clear()
        loadedInline.clear()
        imageUrlsServingPages.clear()
        fetchJobs.values.toList().also { fetchJobs.clear() }
    }
    jobs.forEach { it.cancel() }
}

interface LinkPreviewSettings {
    var previewsEnabled: Boolean
    var autoResolveDM: Boolean
    var autoResolveChannels: Boolean

    companion object {
        const val DEFAULT_PREVIEWS_ENABLED: Boolean = false
        const val DEFAULT_AUTO_RESOLVE_DM: Boolean = true
        const val DEFAULT_AUTO_RESOLVE_CHANNELS: Boolean = true
    }
}

class LinkPreviewPreferences(private val settings: LinkPreviewSettings) {
    val shouldShowPreview: Boolean
        get() = settings.previewsEnabled

    fun shouldAutoResolve(isChannelMessage: Boolean): Boolean {
        if (!settings.previewsEnabled) return false
        return if (isChannelMessage) settings.autoResolveChannels else settings.autoResolveDM
    }
}

fun LinkPreviewController.previewState(messageID: Uuid): PreviewLoadState =
    synchronized(cacheLock) { previewStates[messageID] ?: PreviewLoadState.IDLE }

fun LinkPreviewController.cachedUrl(messageID: Uuid): String? = synchronized(cacheLock) { detectedUrls[messageID] }

fun LinkPreviewController.loadedPreview(messageID: Uuid): LinkPreviewDataDto? =
    synchronized(cacheLock) { loadedPreviews[messageID] }?.let {
        LinkPreviewDataDto(
            url = it.url,
            title = it.title,
            imageWidth = it.imageWidth,
            imageHeight = it.imageHeight,
            fetchedAtEpochSeconds = it.fetchedAtEpochSeconds,
        )
    }

fun LinkPreviewController.previewImageBytes(messageID: Uuid): ByteArray? =
    synchronized(cacheLock) { loadedPreviews[messageID]?.imageBytes }

fun LinkPreviewController.previewIconBytes(messageID: Uuid): ByteArray? =
    synchronized(cacheLock) { loadedPreviews[messageID]?.iconBytes }

fun LinkPreviewController.inlineImageBytes(messageID: Uuid): ByteArray? =
    synchronized(cacheLock) { loadedInline[messageID]?.bytes }

fun LinkPreviewController.inlineImageIsGIF(messageID: Uuid): Boolean =
    synchronized(cacheLock) { loadedInline[messageID]?.isGIF == true }

object LinkPreviewUrlExtractor {
    private val giphyShortCode = Regex("""g:([A-Za-z0-9_-]+)""")
    private val mentionRegex = Regex(MentionUtilities.MENTION_PATTERN)

    fun extractFirst(text: String): String? = extractAll(text).firstOrNull()

    fun extractAll(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        expandGiphy(text)?.let { return listOf(it) }

        val mentionRanges = mentionRegex.findAll(text).map { it.range }.toList()
        return UrlDetector.detect(text)
            .filterNot { detected -> mentionRanges.any { it.overlaps(detected.range) } }
            .map { it.url }
    }

    fun expandGiphy(text: String): String? {
        val match = giphyShortCode.matchEntire(text.trim()) ?: return null
        return "https://media.giphy.com/media/${match.groupValues[1]}/giphy.gif"
    }

    private fun IntRange.overlaps(other: IntRange): Boolean = first <= other.last && other.first <= last
}
