package one.meshcore.chat

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import one.meshcore.cache.CostBoundedLruCache
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

sealed interface InlineImageHttpResult {
    data class Image(val bytes: ByteArray) : InlineImageHttpResult
    data object HtmlPage : InlineImageHttpResult
    data object Failed : InlineImageHttpResult
}

sealed interface InlineImageResult {
    data class Loaded(val data: ByteArray) : InlineImageResult
    data object Loading : InlineImageResult
    data object Failed : InlineImageResult
    data object NotImage : InlineImageResult
}

data class CachedDecodedImage(val bytes: ByteArray, val isGIF: Boolean) {
    val cost: Int get() = bytes.size

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CachedDecodedImage) return false
        return isGIF == other.isGIF && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + isGIF.hashCode()
}

class InlineImageCache(
    private val fetchBody: suspend (String) -> InlineImageHttpResult,
    private val scope: CoroutineScope,
    maxConcurrentFetches: Int = DEFAULT_MAX_CONCURRENT_FETCHES,
    private val fetchContext: CoroutineContext = EmptyCoroutineContext,
) {
    private val mutex = Mutex()
    private val memory = CostBoundedLruCache<String, ByteArray>(MAX_ENTRY_COUNT, MAX_TOTAL_COST_BYTES) { it.size }
    private val decodedGifFlags = HashMap<String, Boolean>()
    private val failed = BoundedNegativeUrlSet(MAX_FAILED_ENTRIES)
    private val htmlPages = LinkedHashMap<String, Unit>()
    private val inFlight = mutableMapOf<String, Deferred<InlineImageResult>>()
    private val fetchSemaphore = Semaphore(maxConcurrentFetches)

    @Volatile
    private var decodedSnapshot: Map<String, CachedDecodedImage> = emptyMap()

    @Volatile
    private var htmlSnapshot: Set<String> = emptySet()

    fun decoded(url: String): CachedDecodedImage? = decodedSnapshot[url]

    fun servesHtmlPage(url: String): Boolean = url in htmlSnapshot

    suspend fun markServesHtmlPage(url: String) {
        mutex.withLock {
            if (htmlPages.put(url, Unit) == null && htmlPages.size > MAX_SERVES_PAGE_ENTRIES) {
                htmlPages.remove(htmlPages.keys.first())
            }
            htmlSnapshot = htmlPages.keys.toSet()
        }
    }

    suspend fun storeDecoded(entry: CachedDecodedImage, url: String) {
        mutex.withLock {
            if (memory.peek(url) == null) {
                memory.put(url, entry.bytes)
            }
            decodedGifFlags[url] = entry.isGIF
            rebuildDecodedSnapshotLocked()
        }
    }

    private fun rebuildDecodedSnapshotLocked() {
        val currentEntries = memory.snapshot()
        decodedGifFlags.keys.retainAll(currentEntries.keys)
        decodedSnapshot = buildMap(decodedGifFlags.size) {
            for ((cachedUrl, isGIF) in decodedGifFlags) {
                val bytes = currentEntries[cachedUrl] ?: continue
                put(cachedUrl, CachedDecodedImage(bytes = bytes, isGIF = isGIF))
            }
        }
    }

    suspend fun trimMemory() {
        mutex.withLock {
            memory.clear()
            decodedGifFlags.clear()
            decodedSnapshot = emptyMap()
        }
    }

    suspend fun clear() {
        mutex.withLock {
            memory.clear()
            decodedGifFlags.clear()
            decodedSnapshot = emptyMap()
            failed.clear()
            htmlPages.clear()
            htmlSnapshot = emptySet()
        }
    }

    suspend fun clearFailure(url: String) {
        mutex.withLock { failed.remove(url) }
    }

    suspend fun fetchImageData(url: String): InlineImageResult {
        val cached = cachedImage(url)
        if (cached != null) return cached
        var createdToStart: Deferred<InlineImageResult>? = null
        val deferred = mutex.withLock {
            inFlight[url] ?: run {
                lateinit var created: Deferred<InlineImageResult>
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

    private suspend fun cachedImage(url: String): InlineImageResult? = mutex.withLock {
        if (url in failed) return@withLock InlineImageResult.Failed
        val bytes = memory.get(url) ?: return@withLock null
        InlineImageResult.Loaded(bytes)
    }

    private suspend fun performFetch(url: String): InlineImageResult = fetchSemaphore.withPermit {
        mutex.withLock { memory.get(url) }?.let { return@withPermit InlineImageResult.Loaded(it) }
        when (val body = fetchBody(url)) {
            is InlineImageHttpResult.Image -> {
                mutex.withLock {
                    memory.put(url, body.bytes)
                    if (decodedGifFlags.isNotEmpty()) {
                        rebuildDecodedSnapshotLocked()
                    }
                }
                InlineImageResult.Loaded(body.bytes)
            }
            InlineImageHttpResult.HtmlPage -> {
                markServesHtmlPage(url)
                InlineImageResult.NotImage
            }
            InlineImageHttpResult.Failed -> {
                mutex.withLock { failed.add(url) }
                InlineImageResult.Failed
            }
        }
    }

    companion object {
        const val MAX_ENTRY_COUNT = 50
        const val MAX_TOTAL_COST_BYTES = 16 * 1024 * 1024
        const val MAX_DECODED_ENTRY_COUNT = MAX_ENTRY_COUNT
        const val MAX_DOWNLOAD_BYTES = 10 * 1024 * 1024
        private const val MAX_SERVES_PAGE_ENTRIES = 200
        internal const val MAX_NEGATIVE_ENTRIES = 500
        private const val MAX_FAILED_ENTRIES = MAX_NEGATIVE_ENTRIES
        private const val DEFAULT_MAX_CONCURRENT_FETCHES = 3
    }
}

internal class BoundedNegativeUrlSet(private val maxSize: Int) {
    private val entries = LinkedHashSet<String>()

    operator fun contains(url: String): Boolean {
        if (!entries.remove(url)) return false
        entries.add(url)
        return true
    }

    fun add(url: String) {
        entries.remove(url)
        entries.add(url)
        while (entries.size > maxSize) {
            val iterator = entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    fun remove(url: String): Boolean = entries.remove(url)

    fun clear() {
        entries.clear()
    }
}

data class InlineImage(val state: LoadState, val autoPlayGIFs: Boolean, val cachedAspect: Double? = null) {
    sealed interface LoadState {
        data object Pending : LoadState

        data class Loading(val url: String) : LoadState

        data class Loaded(val image: ImageReference, val isGIF: Boolean) : LoadState

        data class Failed(val url: String) : LoadState

        data class Disabled(val url: String) : LoadState
    }
}

interface InlineImageDimensionsPersister {
    fun load(): Map<String, Double>
    fun save(aspects: Map<String, Double>)
}

class InlineImageDimensionsStore(
    private val persister: InlineImageDimensionsPersister? = null,
    private val scope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val lock = ReentrantLock()
    private val aspects = linkedMapOf<String, Double>()
    private var clearedBeforeLoad = false
    private val persistSignals = Channel<Unit>(Channel.CONFLATED)
    private val _resolutions = MutableSharedFlow<String>(extraBufferCapacity = RESOLUTION_BUFFER)
    val resolutions: SharedFlow<String> = _resolutions.asSharedFlow()

    init {
        if (persister != null) {
            if (scope != null) {
                scope.launch(ioDispatcher) {
                    val loaded = persister.load()
                    if (loaded.isNotEmpty()) {
                        val added = lock.withLock {
                            if (clearedBeforeLoad) return@withLock emptyList()
                            val keys = mutableListOf<String>()
                            for ((url, aspect) in loaded) {
                                if (aspect > 0.0 && !aspects.containsKey(url)) {
                                    aspects[url] = aspect
                                    keys += url
                                }
                            }
                            keys
                        }
                        added.forEach { _resolutions.tryEmit(it) }
                    }
                    for (signal in persistSignals) {
                        val snapshot = lock.withLock { aspects.toMap() }
                        persister.save(snapshot)
                    }
                }
            } else {
                persister.load().forEach { (url, aspect) ->
                    if (aspect > 0.0) aspects[url] = aspect
                }
            }
        }
    }

    fun aspect(url: String): Double? = lock.withLock { aspects[url] }

    fun save(url: String, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val aspect = width.toDouble() / height.toDouble()
        var updated = false
        val snapshot = lock.withLock {
            if (aspects[url] != aspect) {
                if (aspects.size >= CACHE_LIMIT && !aspects.containsKey(url)) {
                    val oldest = aspects.keys.firstOrNull()
                    if (oldest != null) aspects.remove(oldest)
                }
                aspects[url] = aspect
                updated = true
                if (scope == null && persister != null) aspects.toMap() else null
            } else {
                null
            }
        }
        if (!updated) return
        _resolutions.tryEmit(url)
        persistSnapshot(snapshot)
    }

    fun clear() {
        val snapshot = lock.withLock {
            clearedBeforeLoad = true
            aspects.clear()
            if (scope == null && persister != null) emptyMap<String, Double>() else null
        }
        persistSnapshot(snapshot)
    }

    private fun persistSnapshot(snapshot: Map<String, Double>?) {
        val target = persister ?: return
        if (scope != null) {
            persistSignals.trySend(Unit)
        } else if (snapshot != null) {
            target.save(snapshot)
        }
    }

    private companion object {
        const val CACHE_LIMIT = 500
        const val RESOLUTION_BUFFER = 64
    }
}

private const val BYTE_MASK = 0xFF
private const val JPEG_SCAN_START = 2
private const val JPEG_MARKER_LENGTH = 2
private const val JPEG_MARKER: Byte = 0xFF.toByte()
private const val JPEG_SOI: Byte = 0xD8.toByte()
private const val JPEG_EOI = 0xD9
private const val JPEG_TEM = 0x01
private const val JPEG_RST_START = 0xD0
private const val JPEG_RST_END = 0xD7
private const val JPEG_SOF_START = 0xC0
private const val JPEG_SOF_END = 0xCF
private const val JPEG_DHT = 0xC4
private const val JPEG_JPG = 0xC8
private const val JPEG_DAC = 0xCC
private const val JPEG_MIN = 4
private const val JPEG_MARKER_OVERHEAD = 3
private const val JPEG_LENGTH_MIN = 2
private const val JPEG_SOF_HEIGHT = 3
private const val JPEG_SOF_WIDTH = 5
private const val JPEG_SOF_SIZE_END = 7

internal fun isJpeg(bytes: ByteArray): Boolean = bytes.size >= JPEG_MIN &&
    bytes[0] == JPEG_MARKER &&
    bytes[1] == JPEG_SOI

internal fun readJpeg(bytes: ByteArray): ImagePixelSize? {
    var index = JPEG_SCAN_START
    while (index + JPEG_MARKER_OVERHEAD < bytes.size) {
        when (val step = jpegStep(bytes, index)) {
            is JpegScan.Done -> return step.size
            is JpegScan.Advance -> index = step.index
        }
    }
    return null
}

private fun jpegStep(bytes: ByteArray, index: Int): JpegScan {
    if (bytes[index] != JPEG_MARKER) return JpegScan.Done(null)
    var markerIndex = index + 1
    while (markerIndex < bytes.size && bytes[markerIndex] == JPEG_MARKER) {
        markerIndex++
    }
    if (markerIndex >= bytes.size) return JpegScan.Done(null)
    val marker = bytes[markerIndex].toInt() and BYTE_MASK
    if (marker == 0) return JpegScan.Done(null)
    val afterMarker = markerIndex + 1
    if (isStandaloneJpegMarker(marker)) return JpegScan.Advance(afterMarker)
    return sizedSegment(bytes, afterMarker, marker)
}

private fun sizedSegment(bytes: ByteArray, index: Int, marker: Int): JpegScan {
    val length = segmentLength(bytes, index) ?: return JpegScan.Done(null)
    if (isJpegSizeMarker(marker)) return JpegScan.Done(sofSize(bytes, index))
    return JpegScan.Advance(index + length)
}

private fun segmentLength(bytes: ByteArray, index: Int): Int? {
    if (index + 1 >= bytes.size) return null
    val length = imageU16be(bytes, index)
    if (length < JPEG_LENGTH_MIN) return null
    return length
}

private fun sofSize(bytes: ByteArray, index: Int): ImagePixelSize? {
    if (index + JPEG_SOF_SIZE_END > bytes.size) return null
    return ImagePixelSize(
        width = imageU16be(bytes, index + JPEG_SOF_WIDTH),
        height = imageU16be(bytes, index + JPEG_SOF_HEIGHT),
    )
}

private sealed interface JpegScan {
    class Done(val size: ImagePixelSize?) : JpegScan

    class Advance(val index: Int) : JpegScan
}

private fun isStandaloneJpegMarker(marker: Int): Boolean = marker == JPEG_SOI.toInt() and BYTE_MASK ||
    marker == JPEG_EOI ||
    marker == JPEG_TEM ||
    marker in JPEG_RST_START..JPEG_RST_END

private fun isJpegSizeMarker(marker: Int): Boolean = marker in JPEG_SOF_START..JPEG_SOF_END &&
    marker != JPEG_DHT &&
    marker != JPEG_JPG &&
    marker != JPEG_DAC

object ImageURLClassifier {
    private val IMAGE_EXTENSIONS: Set<String> = setOf("jpg", "jpeg", "png", "gif", "webp", "heic")
    private const val HTML_MIME = "text/html"

    private const val SCHEME_SEPARATOR_LENGTH: Int = 3

    fun isDirectImageURL(url: String): Boolean {
        val path = UrlParts.pathOf(url) ?: return false
        val ext = path.substringAfterLast('.', missingDelimiterValue = "").lowercase()
        return ext in IMAGE_EXTENSIONS
    }

    fun resolveImageURL(url: String): String? {
        val host = UrlParts.hostOf(url)?.lowercase() ?: return null
        if (host == "giphy.com" || host == "www.giphy.com") return resolveGiphyURL(url)
        if (host == "media.giphy.com" || host == "i.giphy.com") return null
        return null
    }

    fun isImageURL(url: String): Boolean = isDirectImageURL(url) || resolveImageURL(url) != null

    fun directImageURL(url: String): String {
        if (isDirectImageURL(url)) return url
        return resolveImageURL(url) ?: url
    }

    fun isHtmlContentType(mime: String?): Boolean {
        val type = mime?.substringBefore(';')?.trim()?.lowercase() ?: return false
        return type == HTML_MIME || type.endsWith("/html")
    }

    fun isGifURL(url: String): Boolean {
        val path = UrlParts.pathOf(directImageURL(url)) ?: return false
        return path.substringAfterLast('.', missingDelimiterValue = "").equals("gif", ignoreCase = true)
    }

    private fun resolveGiphyURL(url: String): String? {
        val components = UrlParts.giphyComponents(url) ?: return null
        val giphyID = UrlParts.giphyId(components.section, components.last)
        if (giphyID.isEmpty()) return null
        return "https://i.giphy.com/media/$giphyID/giphy.gif"
    }

    private object UrlParts {
        fun pathOf(url: String): String? {
            val afterScheme = afterScheme(url) ?: return null
            val pathStart = afterScheme.indexOf('/')
            if (pathStart < 0) return ""
            return afterScheme.substring(pathStart).substringBefore('?').substringBefore('#')
        }

        fun hostOf(url: String): String? {
            val afterScheme = afterScheme(url) ?: return null
            val hostPort = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            if (hostPort.isEmpty()) return null
            val host = hostPort.substringAfterLast('@')
            return if (host.startsWith('[')) {
                host.substringBefore(']').removePrefix("[") + "]"
            } else {
                host.substringBefore(':')
            }
        }

        fun giphyComponents(url: String): GiphyPath? {
            val components = pathOf(url)
                ?.split('/')
                ?.filter { it.isNotEmpty() }
                ?.takeIf { it.size >= 2 }
                ?: return null
            val section = components[0].lowercase()
            if (section != "gifs" && section != "embed") return null
            return GiphyPath(section = section, last = components[1])
        }

        fun giphyId(section: String, last: String): String =
            if (section == "gifs") last.substringAfterLast('-') else last

        private fun afterScheme(url: String): String? {
            val schemeSep = url.indexOf("://").takeIf { it >= 0 } ?: return null
            return url.substring(schemeSep + SCHEME_SEPARATOR_LENGTH)
        }

        class GiphyPath(val section: String, val last: String)
    }
}

private const val WEBP_BRAND_OFFSET = 8
private const val WEBP_TYPE_END = 12
private const val WEBP_CHUNK_TYPE_OFFSET = 12
private const val WEBP_CHUNK_PAYLOAD = 20
private const val WEBP_VP8X_WIDTH = 24
private const val WEBP_VP8X_HEIGHT = 27
private const val WEBP_VP8X_END = 30
private const val WEBP_VP8L_SIG = 20
private const val WEBP_VP8L_BITS = 21
private const val WEBP_VP8L_END = 25
private const val WEBP_VP8L_SIGNATURE: Byte = 0x2F
private const val WEBP_VP8_START_CODE = 23
private const val WEBP_VP8_WIDTH = 26
private const val WEBP_VP8_HEIGHT = 28
private const val WEBP_VP8_END = 30
private const val WEBP_VP8_CODE_0: Byte = 0x9D.toByte()
private const val WEBP_VP8_CODE_1: Byte = 0x01
private const val WEBP_VP8_CODE_2: Byte = 0x2A
private const val WEBP_14BIT = 14
private const val WEBP_14BIT_MASK = 0x3FFF

internal fun isWebp(bytes: ByteArray): Boolean = bytes.size >= WEBP_TYPE_END &&
    imageAsciiEquals(bytes, 0, "RIFF") &&
    imageAsciiEquals(bytes, WEBP_BRAND_OFFSET, "WEBP")

internal fun readWebp(bytes: ByteArray): ImagePixelSize? {
    if (bytes.size < WEBP_CHUNK_PAYLOAD) return null
    return when {
        imageAsciiEquals(bytes, WEBP_CHUNK_TYPE_OFFSET, "VP8X") -> readWebpVp8x(bytes)
        imageAsciiEquals(bytes, WEBP_CHUNK_TYPE_OFFSET, "VP8L") -> readWebpVp8l(bytes)
        imageAsciiEquals(bytes, WEBP_CHUNK_TYPE_OFFSET, "VP8 ") -> readWebpVp8(bytes)
        else -> null
    }
}

private fun readWebpVp8x(bytes: ByteArray): ImagePixelSize? {
    if (bytes.size < WEBP_VP8X_END) return null
    return ImagePixelSize(
        width = imageU24le(bytes, WEBP_VP8X_WIDTH) + 1,
        height = imageU24le(bytes, WEBP_VP8X_HEIGHT) + 1,
    )
}

private fun readWebpVp8l(bytes: ByteArray): ImagePixelSize? {
    if (bytes.size < WEBP_VP8L_END) return null
    if (bytes[WEBP_VP8L_SIG] != WEBP_VP8L_SIGNATURE) return null
    val bits = imageU32le(bytes, WEBP_VP8L_BITS)
    return ImagePixelSize(
        width = (bits and WEBP_14BIT_MASK) + 1,
        height = ((bits shr WEBP_14BIT) and WEBP_14BIT_MASK) + 1,
    )
}

private fun readWebpVp8(bytes: ByteArray): ImagePixelSize? {
    if (bytes.size < WEBP_VP8_END) return null
    if (bytes[WEBP_VP8_START_CODE] != WEBP_VP8_CODE_0 ||
        bytes[WEBP_VP8_START_CODE + 1] != WEBP_VP8_CODE_1 ||
        bytes[WEBP_VP8_START_CODE + 2] != WEBP_VP8_CODE_2
    ) {
        return null
    }
    return ImagePixelSize(
        width = imageU16le(bytes, WEBP_VP8_WIDTH) and WEBP_14BIT_MASK,
        height = imageU16le(bytes, WEBP_VP8_HEIGHT) and WEBP_14BIT_MASK,
    )
}
