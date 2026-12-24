package one.meshcore.android.di

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.android.OfflineMapWorkScheduler
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.IoDispatcher
import one.meshcore.di.OfflineMapsPort
import one.meshcore.map.CoordinateBounds
import one.meshcore.map.OfflineMapPack
import one.meshcore.map.OfflineMapPackRegistry
import one.meshcore.map.OfflineMapTileDownloader
import one.meshcore.map.OfflineResumeActions
import one.meshcore.map.applyFailedOfflineMapDeletion
import one.meshcore.map.applyForegroundOfflineResume
import one.meshcore.map.discardOfflineMapPackDeletion
import one.meshcore.map.downloadRegionOrNull
import one.meshcore.map.loadFromPrefs
import one.meshcore.map.offlineDownloadDiskLimit
import one.meshcore.map.offlineDownloadStartLimit
import one.meshcore.map.offlineMapDownloadErrorResource
import one.meshcore.map.offlineOptionsForPack
import one.meshcore.map.offlinePackAfterForegroundResume
import one.meshcore.map.resumeOfflinePackIfAllowed
import one.meshcore.map.saveToPrefs
import one.meshcore.prefs.PreferencesStore
import java.io.File

private const val MAP_DATABASE_FILE = "mbgl-offline.db"
private const val MAP_PREVIEW_DIR = "map_previews"
private const val PROGRESS_PERSIST_THROTTLE_MS = 2_000L

@Inject
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
class AndroidOfflineMapsController(
    private val appContext: Context,
    @param:AppCoroutineScope private val appScope: CoroutineScope,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val preferences: PreferencesStore,
    val offlineMapPackRegistry: OfflineMapPackRegistry,
    private val pendingResume: PendingOfflineResumeIds,
    private val offlineMapTileDownloader: Lazy<OfflineMapTileDownloader>,
    private val workScheduler: OfflineMapWorkScheduler,
) : OfflineMapsPort {
    private val mutableError = MutableStateFlow<String?>(null)
    override val offlineMapDownloadError: StateFlow<String?> = mutableError.asStateFlow()

    @Volatile
    private var packsLoaded = false

    private val persistLock = Any()
    private var pendingThrottledPersistJob: Job? = null

    override fun clearOfflineMapDownloadError() {
        mutableError.value = null
    }

    override fun reportOfflineMapDownloadError(raw: String) {
        appScope.launch {
            mutableError.value = offlineMapDownloadErrorResource(raw)?.let { appContext.getString(it) } ?: raw
        }
    }

    override suspend fun loadOfflineMapPacks() {
        if (packsLoaded) return
        withContext(ioDispatcher) {
            offlineMapPackRegistry.loadFromPrefs(preferences)
        }
        packsLoaded = true
    }

    override fun persistOfflineMapPacks() {
        synchronized(persistLock) {
            pendingThrottledPersistJob?.cancel()
            pendingThrottledPersistJob = null
        }
        appScope.launch(ioDispatcher) {
            offlineMapPackRegistry.saveToPrefs(preferences)
        }
    }

    private fun persistOfflineMapProgress(pack: OfflineMapPack) {
        if (pack.completed || pack.paused) {
            persistOfflineMapPacks()
            return
        }
        synchronized(persistLock) {
            if (pendingThrottledPersistJob?.isActive == true) return
            pendingThrottledPersistJob = appScope.launch(ioDispatcher) {
                delay(PROGRESS_PERSIST_THROTTLE_MS)
                offlineMapPackRegistry.saveToPrefs(preferences)
            }
        }
    }

    internal fun tileDownloaderForWorker(): OfflineMapTileDownloader = offlineMapTileDownloader.value

    internal fun recordWorkerPackUpdate(updated: OfflineMapPack) {
        offlineMapPackRegistry.upsert(updated)
        persistOfflineMapProgress(updated)
    }

    internal fun pauseDownloadForWorkerCancellation(packId: String) {
        if (offlineMapTileDownloader.isInitialized()) {
            offlineMapTileDownloader.value.pauseDownload(packId)
        }
    }

    override fun startOfflineMapDownload(pack: OfflineMapPack, bounds: CoordinateBounds) {
        appScope.launch {
            val packOptions = offlineOptionsForPack(pack)
            val available = withContext(ioDispatcher) { offlineMapAvailableBytes() }
            val limit = offlineDownloadStartLimit(bounds, packOptions)
                ?: offlineDownloadDiskLimit(bounds, packOptions, available)
            if (limit != null) {
                offlineMapPackRegistry.remove(pack.id)
                persistOfflineMapPacks()
                reportOfflineMapDownloadError(limit)
                return@launch
            }
            val region = bounds.downloadRegionOrNull()
            if (region == null) {
                offlineMapPackRegistry.remove(pack.id)
                persistOfflineMapPacks()
                return@launch
            }
            offlineMapPackRegistry.upsert(pack.copy(bounds = region))
            withContext(ioDispatcher) {
                offlineMapPackRegistry.saveToPrefs(preferences)
            }
            workScheduler.enqueueStart(pack.id, region)
        }
    }

    override fun pauseOfflineMapPack(packId: String) {
        workScheduler.cancel(packId)
        if (offlineMapTileDownloader.isInitialized()) {
            offlineMapTileDownloader.value.pauseDownload(packId)
        }
        offlineMapPackRegistry.get(packId)?.let { pack ->
            offlineMapPackRegistry.upsert(pack.copy(paused = true))
            persistOfflineMapPacks()
        }
    }

    override fun resumeOfflineMapPack(packId: String) {
        val pack = offlineMapPackRegistry.get(packId) ?: return
        resumeOfflinePackIfAllowed(
            pack = pack,
            onError = { reportOfflineMapDownloadError(it) },
            onResume = { allowed ->
                val resumed = offlinePackAfterForegroundResume(allowed)
                offlineMapPackRegistry.upsert(resumed)
                persistOfflineMapPacks()
                workScheduler.enqueueResume(resumed.id)
            },
        )
    }

    override fun resumeAllOfflineMapPacks() {
        appScope.launch {
            loadOfflineMapPacks()
            val packs = offlineMapPackRegistry.list()
            if (packs.none { !it.completed && !it.paused }) return@launch
            val downloader = offlineMapTileDownloader.value
            val updated = applyForegroundOfflineResume(
                packs = packs,
                pendingIds = pendingResume.ids,
                actions = OfflineResumeActions(
                    onResume = { pack ->
                        workScheduler.enqueueResume(pack.id)
                    },
                    onError = { reportOfflineMapDownloadError(it) },
                    onRequestProgress = { pack ->
                        downloader.requestPackProgress(
                            pack = pack,
                            onUpdate = { refreshed ->
                                offlineMapPackRegistry.upsert(refreshed)
                                persistOfflineMapProgress(refreshed)
                            },
                            onError = { reportOfflineMapDownloadError(it) },
                        )
                    },
                ),
            )
            updated.forEach { pack -> offlineMapPackRegistry.upsert(pack) }
            persistOfflineMapPacks()
        }
    }

    override fun deleteOfflineMapPack(packId: String) {
        workScheduler.cancel(packId)
        val downloader = offlineMapTileDownloader.value
        downloader.deleteNativePack(
            packId = packId,
            onDeleted = {
                discardOfflineMapPackDeletion(offlineMapPackRegistry, packId)
                persistOfflineMapPacks()
            },
            onError = { raw ->
                applyFailedOfflineMapDeletion(
                    registry = offlineMapPackRegistry,
                    downloader = downloader,
                    deletedId = packId,
                    onError = { reportOfflineMapDownloadError(it) },
                    onResumeUpdate = { updated ->
                        offlineMapPackRegistry.upsert(updated)
                        persistOfflineMapProgress(updated)
                    },
                )
                reportOfflineMapDownloadError(raw)
                persistOfflineMapPacks()
            },
        )
    }

    override fun offlineMapAvailableBytes(): Long? = runCatching {
        val stat = android.os.StatFs(appContext.filesDir.absolutePath)
        stat.availableBytes
    }.getOrNull()

    override fun offlineMapDatabaseSizeBytes(): Long {
        val dbSize = File(appContext.filesDir, MAP_DATABASE_FILE).takeIf { it.exists() }?.length() ?: 0L
        val previewDir = File(appContext.filesDir, MAP_PREVIEW_DIR)
        val previewSize = if (previewDir.exists()) {
            previewDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        } else {
            0L
        }
        return dbSize + previewSize
    }
}
