package one.meshcore.android

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.os.StrictMode
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.gif.AnimatedImageDecoder
import coil3.gif.repeatCount
import coil3.memory.MemoryCache
import coil3.request.Options
import coil3.request.bitmapConfig
import coil3.request.maxBitmapSize
import coil3.size.Dimension
import coil3.size.Size
import dev.zacsweers.metro.createGraphFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import okio.Buffer
import one.meshcore.android.di.AndroidAppGraph
import one.meshcore.avatar.ContactAvatarKey
import one.meshcore.chat.ImageDimensionReader
import one.meshcore.chat.InlineImageCache
import one.meshcore.map.configureMapLibreHttpClient
import one.meshcore.model.decodeHex
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.settings.DebugLogBuffer
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.roundToInt

private const val COIL_MEMORY_CACHE_PERCENT = 0.15
private const val MAX_DECODED_IMAGE_DIMENSION = 2048

class MeshCoreApplication :
    Application(),
    SingletonImageLoader.Factory,
    Configuration.Provider {
    lateinit var appGraph: AndroidAppGraph
        private set

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(appGraph.workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectAll()
                    .penaltyLog()
                    .build(),
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .detectActivityLeaks()
                    .penaltyLog()
                    .build(),
            )
        }
        CrashLogRecorder.install { filesDir }
        appGraph = createGraphFactory<AndroidAppGraph.Factory>().create(this)
        appGraph.rustRuntimeController.startAsync()
        configureMapLibreHttpClient { appGraph.sharedHttpClient.value }
        appGraph.appScope.launch(appGraph.ioDispatcher) {
            appGraph.whatsNewStore.evaluateStoredInstallState()
            if (CrashLogRecorder.isCollectionMarkerPresent(filesDir)) {
                DebugLogBuffer.primeCollectionFromMarker()
            }
            AndroidSystemBridges.scrubSensitiveExportCaches(this@MeshCoreApplication)
        }
        // The process owner debounces an Activity recreated by rotation, resize, or a theme change, so those
        // do not stop room keep-alives and rerun foreground reconciliation the way an Activity stop would.
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(
            androidx.lifecycle.LifecycleEventObserver { _, event ->
                when (event) {
                    androidx.lifecycle.Lifecycle.Event.ON_START -> {
                        appGraph.appLifecycleController.onEnterForeground()
                        appGraph.rustRuntimeController.onEnterForeground()
                    }
                    androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                        appGraph.appLifecycleController.onEnterBackground()
                        appGraph.rustRuntimeController.onEnterBackground()
                    }
                    else -> Unit
                }
            },
        )
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        .maxBitmapSize(Size(MAX_DECODED_IMAGE_DIMENSION, MAX_DECODED_IMAGE_DIMENSION))
        .components {
            add(BoundedGifDecoder.Factory())
            add(AnimatedImageDecoder.Factory())
            add(
                ContactAvatarFetcherFactory(
                    rustHostProvider = RustRuntimeHostProvider { appGraph.rustRuntimeController.awaitHost() },
                ),
            )
        }
        .memoryCache {
            MemoryCache.Builder()
                .maxSizePercent(context, COIL_MEMORY_CACHE_PERCENT)
                .build()
        }
        .build()

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!::appGraph.isInitialized) return
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            if (appGraph.mapSnapshotStore.isInitialized()) {
                appGraph.mapSnapshotStore.value.clear()
            }
            if (appGraph.linkPreviewCache.isInitialized()) {
                val cache = appGraph.linkPreviewCache.value
                appGraph.appScope.launch(appGraph.ioDispatcher) {
                    cache.trimMemory()
                }
            }
            SingletonImageLoader.get(this).memoryCache?.clear()
        }
    }

    override fun onTerminate() {
        if (::appGraph.isInitialized) {
            appGraph.rustRuntimeController.close()
        }
        super.onTerminate()
    }
}

internal class ContactAvatarFetcherFactory(private val rustHostProvider: RustRuntimeHostProvider) :
    Fetcher.Factory<ContactAvatarKey> {
    override fun create(data: ContactAvatarKey, options: Options, imageLoader: ImageLoader): Fetcher =
        ContactAvatarFetcher(data, options, rustHostProvider)

    private class ContactAvatarFetcher(
        private val key: ContactAvatarKey,
        private val options: Options,
        private val rustHostProvider: RustRuntimeHostProvider,
    ) : Fetcher {
        override suspend fun fetch(): FetchResult? {
            val bytes = fetchBytes() ?: return null
            if (bytes.isEmpty()) return null
            return SourceFetchResult(
                source = ImageSource(Buffer().write(bytes), options.fileSystem),
                mimeType = null,
                dataSource = DataSource.DISK,
            )
        }

        private suspend fun fetchBytes(): ByteArray? {
            val pkHex = key.publicKeyHex
            if (pkHex.isNullOrEmpty()) return null
            val pkBytes = decodeHex(pkHex) ?: return null
            if (pkBytes.isEmpty()) return null
            val host = rustHostProvider.awaitHost()
            return host.runBlockingIo { runtime ->
                runtime.fetchContactAvatars(listOf(pkBytes)).firstOrNull()?.imageData
            }
        }
    }
}

private class BoundedGifDecoder(private val source: ImageSource, private val options: Options) : Decoder {
    override suspend fun decode(): DecodeResult = runInterruptible(Dispatchers.IO) {
        source.use { imageSource ->
            val bytes = readBoundedSourceBytes(imageSource, InlineImageCache.MAX_DOWNLOAD_BYTES)
                ?: throw IOException("GIF exceeds download limit")
            if (ImageDimensionReader.read(bytes) == null) {
                throw IOException("GIF exceeds frame or pixel bounds")
            }
            var sampled = false
            val drawable = ImageDecoder.decodeDrawable(
                ImageDecoder.createSource(ByteBuffer.wrap(bytes)),
                ImageDecoder.OnHeaderDecodedListener { decoder, info, _ ->
                    val srcWidth = info.size.width
                    val srcHeight = info.size.height
                    val (targetWidth, targetHeight) = targetSizeFor(srcWidth, srcHeight, options)
                    if (targetWidth != srcWidth || targetHeight != srcHeight) {
                        sampled = true
                        decoder.setTargetSize(targetWidth, targetHeight)
                    }
                    decoder.allocator = if (options.bitmapConfig == Bitmap.Config.HARDWARE) {
                        ImageDecoder.ALLOCATOR_HARDWARE
                    } else {
                        ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                },
            )
            if (drawable is AnimatedImageDrawable && options.repeatCount != AnimatedImageDecoder.ENCODED_LOOP_COUNT) {
                drawable.repeatCount = options.repeatCount
            }
            DecodeResult(image = drawable.asImage(), isSampled = sampled)
        }
    }

    private fun readBoundedSourceBytes(imageSource: ImageSource, limit: Int): ByteArray? {
        val buffered = imageSource.source()
        val buffer = okio.Buffer()
        var total = 0L
        val chunk = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = buffered.read(chunk, 0, chunk.size)
            if (read < 0) break
            total += read
            if (total > limit) return null
            buffer.write(chunk, 0, read)
        }
        return buffer.readByteArray()
    }

    private fun targetSizeFor(srcWidth: Int, srcHeight: Int, options: Options): Pair<Int, Int> {
        if (srcWidth <= 0 || srcHeight <= 0) return srcWidth to srcHeight
        val reqWidth = (options.size.width as? Dimension.Pixels)?.px ?: MAX_DECODED_IMAGE_DIMENSION
        val reqHeight = (options.size.height as? Dimension.Pixels)?.px ?: MAX_DECODED_IMAGE_DIMENSION
        val maxWidth = minOf(reqWidth, MAX_DECODED_IMAGE_DIMENSION)
        val maxHeight = minOf(reqHeight, MAX_DECODED_IMAGE_DIMENSION)
        if (srcWidth <= maxWidth && srcHeight <= maxHeight) return srcWidth to srcHeight
        val scale = minOf(maxWidth.toDouble() / srcWidth, maxHeight.toDouble() / srcHeight)
        return (srcWidth * scale).roundToInt().coerceAtLeast(1) to
            (srcHeight * scale).roundToInt().coerceAtLeast(1)
    }

    class Factory : Decoder.Factory {
        override fun create(result: SourceFetchResult, options: Options, imageLoader: ImageLoader): Decoder? {
            val peek = result.source.source().peek()
            val header = ByteArray(GIF_HEADER_PROBE_BYTES)
            var offset = 0
            while (offset < header.size) {
                val read = peek.read(header, offset, header.size - offset)
                if (read < 0) break
                offset += read
            }
            if (offset < GIF_HEADER_PROBE_BYTES || !ImageDimensionReader.isGifData(header)) return null
            return BoundedGifDecoder(result.source, options)
        }

        private companion object {
            const val GIF_HEADER_PROBE_BYTES = 6
        }
    }
}
