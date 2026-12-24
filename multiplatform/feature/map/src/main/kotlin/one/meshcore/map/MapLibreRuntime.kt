package one.meshcore.map

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import one.meshcore.map.ui.MapLibreChrome
import one.meshcore.network.SharedHttpClient
import org.maplibre.android.MapLibre
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.offline.OfflineRegion
import org.maplibre.android.offline.OfflineRegionError
import org.maplibre.android.offline.OfflineRegionStatus
import org.maplibre.android.offline.OfflineTilePyramidRegionDefinition
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

internal object MapLibreRuntime {
    private const val MAX_CONCURRENT_REQUESTS = 4
    private const val AMBIENT_CACHE_MAX_BYTES = 50L * 1024L * 1024L
    private const val OFFLINE_TILE_COUNT_LIMIT = 10_000L

    @Volatile
    private var sharedHttpClientProvider: (() -> SharedHttpClient)? = null
    private var derivedOkHttpClient: OkHttpClient? = null
    private var configured = false
    private var offlineLimitsConfigured = false

    @Volatile
    internal var initialized: Boolean = false
        private set

    @Synchronized
    fun configureHttpClient(sharedHttpProvider: () -> SharedHttpClient) {
        sharedHttpClientProvider = sharedHttpProvider
        derivedOkHttpClient = null
        configured = false
    }

    private fun resolveOkHttpClient(): OkHttpClient {
        derivedOkHttpClient?.let { return it }
        val base = sharedHttpClientProvider?.invoke()?.okHttpClient ?: OkHttpClient()
        return base.newBuilder()
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = MAX_CONCURRENT_REQUESTS
                    maxRequestsPerHost = MAX_CONCURRENT_REQUESTS
                },
            )
            .build()
            .also { derivedOkHttpClient = it }
    }

    @Synchronized
    fun initialize(context: Context) {
        MapLibre.getInstance(context.applicationContext)
        if (!configured) {
            HttpRequestUtil.setOkHttpClient(resolveOkHttpClient())
            configured = true
        }
        initialized = true
    }

    @Synchronized
    fun offlineManager(context: Context): OfflineManager {
        initialize(context)
        val manager = OfflineManager.getInstance(context.applicationContext)
        if (!offlineLimitsConfigured) {
            manager.setMaximumAmbientCacheSize(AMBIENT_CACHE_MAX_BYTES, null)
            manager.setOfflineMapboxTileCountLimit(OFFLINE_TILE_COUNT_LIMIT)
            offlineLimitsConfigured = true
        }
        return manager
    }
}

fun configureMapLibreHttpClient(sharedHttpProvider: () -> SharedHttpClient) {
    MapLibreRuntime.configureHttpClient(sharedHttpProvider)
}

fun isMapLibreRuntimeInitialized(): Boolean = MapLibreRuntime.initialized

object MapPinPalette {
    val CHAT = MapLibreChrome.PinRgb(204, 122, 92)

    val REPEATER = MapLibreChrome.PinRgb(50, 173, 230)

    val ROOM = MapLibreChrome.PinRgb(255, 136, 0)

    val SENSOR = MapLibreChrome.PinRgb(142, 142, 147)

    val DROPPED = MapLibreChrome.PinRgb(255, 45, 85)

    val BLUE = MapLibreChrome.PinRgb(0, 122, 255)

    val GREEN = MapLibreChrome.PinRgb(52, 199, 89)

    val PURPLE = MapLibreChrome.PinRgb(175, 82, 222)
}

@Composable
fun rememberMapLibrePathPreviewSnapshotRenderer(
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
): PathPreviewSnapshotRendering {
    val context = LocalContext.current.applicationContext
    return remember(context, mainDispatcher, computeDispatcher) {
        val renderer = MapLibreMapSnapshotRenderer(
            context = context,
            mainDispatcher = mainDispatcher,
            computeDispatcher = computeDispatcher,
        )
        PathPreviewSnapshotRendering { request -> renderer.renderPath(request) }
    }
}

internal class OfflinePackLifecycleGate {
    enum class State { ACTIVE, PAUSED, DELETED }
    enum class CallbackAction { ACTIVATE, KEEP_PAUSED, DELETE, IGNORE }

    private data class Entry(val state: State, val token: Long)

    private val entries = ConcurrentHashMap<String, Entry>()
    private var nextToken = 0L

    @Synchronized
    fun beginActive(packId: String): Long {
        val token = ++nextToken
        entries[packId] = Entry(State.ACTIVE, token)
        return token
    }

    @Synchronized
    fun markPaused(packId: String): Long {
        val token = ++nextToken
        entries[packId] = Entry(State.PAUSED, token)
        return token
    }

    @Synchronized
    fun markDeleted(packId: String): Long {
        val token = ++nextToken
        entries[packId] = Entry(State.DELETED, token)
        return token
    }

    @Synchronized
    fun resolveActivation(packId: String, token: Long): CallbackAction {
        val entry = entries[packId] ?: return CallbackAction.IGNORE
        return when {
            entry.state == State.DELETED -> CallbackAction.DELETE
            entry.state == State.PAUSED -> CallbackAction.KEEP_PAUSED
            entry.token != token -> CallbackAction.IGNORE
            else -> CallbackAction.ACTIVATE
        }
    }

    @Synchronized
    fun allowsActiveUpdate(packId: String, token: Long): Boolean {
        val entry = entries[packId] ?: return false
        return entry.state == State.ACTIVE && entry.token == token
    }

    @Synchronized
    fun allowsProgressUpdate(packId: String): Boolean = entries[packId]?.state != State.DELETED
}

class MapLibreOfflineMapTileDownloader(
    context: Context,
    private val pendingResumeIds: MutableSet<String> = mutableSetOf(),
) : OfflineMapTileDownloader {
    private val appContext = context.applicationContext
    private val regionsByPackId = ConcurrentHashMap<String, OfflineRegion>()
    private val speedSnapshots = ConcurrentHashMap<String, OfflineDownloadSpeedSnapshot>()
    private val lifecycleGate = OfflinePackLifecycleGate()

    init {
        MapLibreRuntime.initialize(appContext)
    }

    override fun startDownload(
        pack: OfflineMapPack,
        bounds: CoordinateBounds,
        onUpdate: (OfflineMapPack) -> Unit,
        onError: (String) -> Unit,
    ) {
        val tracked = pack.copy(bounds = bounds)
        val token = lifecycleGate.beginActive(pack.id)
        val cached = regionsByPackId[pack.id]
        if (cached != null) {
            activateRegion(cached, tracked, token, onUpdate, onError)
            return
        }
        val styleUrl = pack.layer.styleUrlForOffline()
        val zoomRange = offlineDownloadZoomRange(pack)
        val latLngBounds = LatLngBounds.from(
            bounds.ne.latitude,
            bounds.ne.longitude,
            bounds.sw.latitude,
            bounds.sw.longitude,
        )
        val definition = OfflineTilePyramidRegionDefinition(
            styleUrl,
            latLngBounds,
            zoomRange.minimumZoom,
            zoomRange.maximumZoom,
            appContext.resources.displayMetrics.density,
        )
        val metadata = pack.id.toByteArray(StandardCharsets.UTF_8)
        val manager = MapLibreRuntime.offlineManager(appContext)
        manager.listOfflineRegions(
            object : OfflineManager.ListOfflineRegionsCallback {
                override fun onList(offlineRegions: Array<OfflineRegion>?) {
                    val existing = offlineRegions.orEmpty().firstOrNull { candidate ->
                        candidate.metadata.toString(StandardCharsets.UTF_8) == pack.id
                    }
                    if (existing != null) {
                        handleResolvedRegion(existing, tracked, token, onUpdate, onError)
                        return
                    }
                    if (lifecycleGate.resolveActivation(pack.id, token) !=
                        OfflinePackLifecycleGate.CallbackAction.ACTIVATE
                    ) {
                        return
                    }
                    manager.createOfflineRegion(
                        definition,
                        metadata,
                        object : OfflineManager.CreateOfflineRegionCallback {
                            override fun onCreate(offlineRegion: OfflineRegion) {
                                handleResolvedRegion(offlineRegion, tracked, token, onUpdate, onError)
                            }

                            override fun onError(error: String) {
                                if (lifecycleGate.allowsActiveUpdate(pack.id, token)) {
                                    onError(error.ifBlank { OFFLINE_MAP_CREATE_FAILED_TOKEN })
                                }
                            }
                        },
                    )
                }

                override fun onError(error: String) {
                    if (lifecycleGate.allowsActiveUpdate(pack.id, token)) {
                        onError(error.ifBlank { OFFLINE_MAP_CREATE_FAILED_TOKEN })
                    }
                }
            },
        )
    }

    override fun pauseDownload(packId: String) {
        val token = lifecycleGate.markPaused(packId)
        val region = regionsByPackId[packId]
        if (region != null) {
            region.setObserver(null)
            region.setDownloadState(OfflineRegion.STATE_INACTIVE)
            return
        }
        findRegionByPackId(packId, onError = {}) { found ->
            when (lifecycleGate.resolveActivation(packId, token)) {
                OfflinePackLifecycleGate.CallbackAction.DELETE -> deleteRegion(found, {}, {})
                OfflinePackLifecycleGate.CallbackAction.KEEP_PAUSED -> {
                    regionsByPackId[packId] = found
                    found.setObserver(null)
                    found.setDownloadState(OfflineRegion.STATE_INACTIVE)
                }
                OfflinePackLifecycleGate.CallbackAction.ACTIVATE,
                OfflinePackLifecycleGate.CallbackAction.IGNORE,
                -> Unit
            }
        }
    }

    override fun resumeDownload(pack: OfflineMapPack, onUpdate: (OfflineMapPack) -> Unit, onError: (String) -> Unit) {
        val token = lifecycleGate.beginActive(pack.id)
        val existing = regionsByPackId[pack.id]
        if (existing != null) {
            activateRegion(existing, pack, token, onUpdate, onError)
            return
        }
        findRegionByPackId(pack.id, onError) { found ->
            handleResolvedRegion(found, pack, token, onUpdate, onError)
        }
    }

    override fun requestPackProgress(
        pack: OfflineMapPack,
        onUpdate: (OfflineMapPack) -> Unit,
        onError: (String) -> Unit,
    ) {
        val existing = regionsByPackId[pack.id]
        if (existing != null) {
            deliverStatus(existing, pack, onUpdate, onError)
            return
        }
        findRegionByPackId(pack.id, onError) { found ->
            regionsByPackId[pack.id] = found
            deliverStatus(found, pack, onUpdate, onError)
        }
    }

    override fun deleteNativePack(packId: String) {
        deleteNativePack(packId, onDeleted = {}, onError = {})
    }

    override fun deleteNativePack(packId: String, onDeleted: () -> Unit, onError: (String) -> Unit) {
        lifecycleGate.markDeleted(packId)
        speedSnapshots.remove(packId)
        val region = regionsByPackId.remove(packId)
        if (region != null) {
            deleteRegion(region, onDeleted, onError)
            return
        }
        MapLibreRuntime.offlineManager(appContext).listOfflineRegions(
            object : OfflineManager.ListOfflineRegionsCallback {
                override fun onList(offlineRegions: Array<OfflineRegion>?) {
                    val match = offlineRegions.orEmpty().firstOrNull { candidate ->
                        candidate.metadata.toString(StandardCharsets.UTF_8) == packId
                    }
                    if (match == null) onDeleted() else deleteRegion(match, onDeleted, onError)
                }

                override fun onError(error: String) {
                    onError(error.ifBlank { OFFLINE_MAP_DOWNLOAD_FAILED_TOKEN })
                }
            },
        )
    }

    private fun deleteRegion(region: OfflineRegion, onDeleted: () -> Unit, onError: (String) -> Unit) {
        // A deleted pack must not keep writing progress into the registry row it no longer owns.
        region.setObserver(null)
        region.setDownloadState(OfflineRegion.STATE_INACTIVE)
        region.delete(
            object : OfflineRegion.OfflineRegionDeleteCallback {
                override fun onDelete() = onDeleted()
                override fun onError(error: String) {
                    onError(error.ifBlank { OFFLINE_MAP_DOWNLOAD_FAILED_TOKEN })
                }
            },
        )
    }

    private fun handleResolvedRegion(
        region: OfflineRegion,
        pack: OfflineMapPack,
        token: Long,
        onUpdate: (OfflineMapPack) -> Unit,
        onError: (String) -> Unit,
    ) {
        when (lifecycleGate.resolveActivation(pack.id, token)) {
            OfflinePackLifecycleGate.CallbackAction.ACTIVATE -> {
                regionsByPackId[pack.id] = region
                activateRegion(region, pack, token, onUpdate, onError)
            }
            OfflinePackLifecycleGate.CallbackAction.KEEP_PAUSED -> {
                regionsByPackId[pack.id] = region
                region.setObserver(null)
                region.setDownloadState(OfflineRegion.STATE_INACTIVE)
            }
            OfflinePackLifecycleGate.CallbackAction.DELETE -> {
                regionsByPackId.remove(pack.id, region)
                deleteRegion(region, onDeleted = {}, onError = {})
            }
            OfflinePackLifecycleGate.CallbackAction.IGNORE -> Unit
        }
    }

    private fun activateRegion(
        region: OfflineRegion,
        pack: OfflineMapPack,
        token: Long,
        onUpdate: (OfflineMapPack) -> Unit,
        onError: (String) -> Unit,
    ) {
        attachObserver(region, pack, token, onUpdate, onError)
        region.setDownloadState(OfflineRegion.STATE_ACTIVE)
    }

    private fun deliverStatus(
        region: OfflineRegion,
        pack: OfflineMapPack,
        onUpdate: (OfflineMapPack) -> Unit,
        onError: (String) -> Unit,
    ) {
        region.getStatus(
            object : OfflineRegion.OfflineRegionStatusCallback {
                override fun onStatus(status: OfflineRegionStatus?) {
                    val current = status ?: return
                    if (!lifecycleGate.allowsProgressUpdate(pack.id)) return
                    onUpdate(
                        applyDiscoveredOfflineStatus(
                            pack = pack,
                            progress = regionProgress(current, current.isComplete),
                            speedBytesPerSec = null,
                            pendingIds = pendingResumeIds,
                            actions = resumeActions(
                                onResume = { region.setDownloadState(OfflineRegion.STATE_ACTIVE) },
                                onError = onError,
                            ),
                        ),
                    )
                }

                override fun onError(error: String?) {
                    if (!lifecycleGate.allowsProgressUpdate(pack.id)) return
                    val message = error?.ifBlank { null } ?: OFFLINE_MAP_DOWNLOAD_FAILED_TOKEN
                    onError(message)
                }
            },
        )
    }

    private fun attachObserver(
        offlineRegion: OfflineRegion,
        pack: OfflineMapPack,
        token: Long,
        onUpdate: (OfflineMapPack) -> Unit,
        onError: (String) -> Unit,
    ) {
        offlineRegion.setObserver(
            object : OfflineRegion.OfflineRegionObserver {
                override fun onStatusChanged(status: OfflineRegionStatus) {
                    if (!lifecycleGate.allowsActiveUpdate(pack.id, token)) return
                    val completed = status.isComplete
                    val snapshot = nextOfflineDownloadSpeed(
                        previous = speedSnapshots[pack.id],
                        currentBytes = status.completedResourceSize,
                        currentElapsedMs = SystemClock.elapsedRealtime(),
                    )
                    if (completed) {
                        speedSnapshots.remove(pack.id)
                    } else {
                        speedSnapshots[pack.id] = snapshot
                    }
                    onUpdate(
                        applyDiscoveredOfflineStatus(
                            pack = pack,
                            progress = regionProgress(status, completed),
                            speedBytesPerSec = snapshot.speedBytesPerSec,
                            pendingIds = pendingResumeIds,
                            actions = resumeActions(
                                onResume = {
                                    if (lifecycleGate.allowsActiveUpdate(pack.id, token)) {
                                        offlineRegion.setDownloadState(OfflineRegion.STATE_ACTIVE)
                                    }
                                },
                                onError = onError,
                            ),
                        ),
                    )
                    if (completed) {
                        offlineRegion.setDownloadState(OfflineRegion.STATE_INACTIVE)
                        offlineRegion.setObserver(null)
                    }
                }

                override fun onError(error: OfflineRegionError) {
                    if (!lifecycleGate.allowsActiveUpdate(pack.id, token)) return
                    onError(error.message.ifBlank { OFFLINE_MAP_DOWNLOAD_FAILED_TOKEN })
                }

                override fun mapboxTileCountLimitExceeded(limit: Long) {
                    if (!lifecycleGate.allowsActiveUpdate(pack.id, token)) return
                    onError(OFFLINE_MAP_TILE_LIMIT_TOKEN)
                }
            },
        )
    }

    private fun findRegionByPackId(packId: String, onError: (String) -> Unit, onFound: (OfflineRegion) -> Unit) {
        MapLibreRuntime.offlineManager(appContext).listOfflineRegions(
            object : OfflineManager.ListOfflineRegionsCallback {
                override fun onList(offlineRegions: Array<OfflineRegion>?) {
                    val match = offlineRegions.orEmpty().firstOrNull { candidate ->
                        candidate.metadata.toString(StandardCharsets.UTF_8) == packId
                    }
                    if (match != null) {
                        onFound(match)
                    } else {
                        onError(OFFLINE_MAP_DOWNLOAD_FAILED_TOKEN)
                    }
                }

                override fun onError(error: String) {
                    onError(error.ifBlank { OFFLINE_MAP_DOWNLOAD_FAILED_TOKEN })
                }
            },
        )
    }
}

private fun regionProgress(status: OfflineRegionStatus, completed: Boolean) = OfflineRegionProgress(
    completedResourceCount = status.completedResourceCount,
    requiredResourceCount = status.requiredResourceCount,
    completedResourceSize = status.completedResourceSize,
    isComplete = completed,
    downloadActive = status.downloadState == OfflineRegion.STATE_ACTIVE,
)

private fun resumeActions(onResume: (OfflineMapPack) -> Unit, onError: (String) -> Unit) = OfflineResumeActions(
    onResume = onResume,
    onError = onError,
    onRequestProgress = {},
)
