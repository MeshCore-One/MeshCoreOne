package one.meshcore.android

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import one.meshcore.android.di.AndroidOfflineMapsController
import one.meshcore.di.MainDispatcher
import one.meshcore.map.CoordinateBounds
import one.meshcore.map.LatLng
import one.meshcore.map.OFFLINE_MAP_TILE_LIMIT_TOKEN
import one.meshcore.map.OfflineMapPack
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import one.meshcore.core.resources.R as CoreR

interface OfflineMapWorkScheduler {
    fun enqueueStart(packId: String, bounds: CoordinateBounds)

    fun enqueueResume(packId: String)

    fun cancel(packId: String)
}

@Inject
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
class WorkManagerOfflineMapWorkScheduler(private val appContext: Context) : OfflineMapWorkScheduler {
    override fun enqueueStart(packId: String, bounds: CoordinateBounds) {
        val data = Data.Builder()
            .putString(OfflineMapDownloadWorker.KEY_PACK_ID, packId)
            .putString(OfflineMapDownloadWorker.KEY_ACTION, OfflineMapDownloadWorker.ACTION_START)
            .putDouble(OfflineMapDownloadWorker.KEY_SW_LAT, bounds.sw.latitude)
            .putDouble(OfflineMapDownloadWorker.KEY_SW_LNG, bounds.sw.longitude)
            .putDouble(OfflineMapDownloadWorker.KEY_NE_LAT, bounds.ne.latitude)
            .putDouble(OfflineMapDownloadWorker.KEY_NE_LNG, bounds.ne.longitude)
            .build()
        enqueueUnique(packId, data)
    }

    override fun enqueueResume(packId: String) {
        val data = Data.Builder()
            .putString(OfflineMapDownloadWorker.KEY_PACK_ID, packId)
            .putString(OfflineMapDownloadWorker.KEY_ACTION, OfflineMapDownloadWorker.ACTION_RESUME)
            .build()
        enqueueUnique(packId, data)
    }

    override fun cancel(packId: String) {
        WorkManager.getInstance(appContext).cancelUniqueWork(OfflineMapDownloadWorker.uniqueWorkName(packId))
    }

    private fun enqueueUnique(packId: String, data: Data) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<OfflineMapDownloadWorker>()
            .setInputData(data)
            .setConstraints(constraints)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS,
            )
            .addTag(OfflineMapDownloadWorker.WORK_TAG)
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(
            OfflineMapDownloadWorker.uniqueWorkName(packId),
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }
}

@Inject
@SingleIn(AppScope::class)
class MeshCoreWorkerFactory(
    private val offlineMapsController: Lazy<AndroidOfflineMapsController>,
    @param:MainDispatcher private val mainDispatcher: CoroutineDispatcher,
) : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters,
    ): ListenableWorker? = when (workerClassName) {
        OfflineMapDownloadWorker::class.java.name -> OfflineMapDownloadWorker(
            appContext = appContext,
            params = workerParameters,
            controller = offlineMapsController.value,
            mainDispatcher = mainDispatcher,
        )
        else -> null
    }
}

class OfflineMapDownloadWorker(
    appContext: Context,
    params: WorkerParameters,
    private val controller: AndroidOfflineMapsController,
    private val mainDispatcher: CoroutineDispatcher,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val packId = inputData.getString(KEY_PACK_ID)?.takeIf { it.isNotBlank() } ?: return Result.failure()
        val action = inputData.getString(KEY_ACTION) ?: ACTION_RESUME
        controller.loadOfflineMapPacks()
        val pack = controller.offlineMapPackRegistry.get(packId) ?: return Result.success()
        if (pack.completed || pack.paused) return Result.success()
        val startBounds = if (action == ACTION_START) {
            inputData.readBoundsOrNull() ?: pack.bounds ?: return Result.failure()
        } else {
            null
        }
        promoteToForeground(pack.name)
        return withContext(mainDispatcher) {
            awaitDownloadOutcome(pack, startBounds)
        }
    }

    private suspend fun promoteToForeground(packName: String) {
        try {
            setForeground(createForegroundInfo(packName))
        } catch (_: IllegalStateException) {
        } catch (_: SecurityException) {
        }
    }

    private suspend fun awaitDownloadOutcome(pack: OfflineMapPack, startBounds: CoordinateBounds?): Result =
        coroutineScope {
            val finished = AtomicBoolean(false)
            var deletionJob: Job? = null
            try {
                suspendCancellableCoroutine { continuation ->
                    deletionJob = launch(start = CoroutineStart.UNDISPATCHED) {
                        controller.offlineMapPackRegistry.sortedPacks.collect { packs ->
                            if (packs.none { it.id == pack.id } && finished.compareAndSet(false, true)) {
                                controller.pauseDownloadForWorkerCancellation(pack.id)
                                continuation.resume(Result.failure())
                            }
                        }
                    }
                    val onUpdate: (OfflineMapPack) -> Unit = { updated ->
                        if (!finished.get()) {
                            controller.recordWorkerPackUpdate(updated)
                            if ((updated.completed || updated.paused) && finished.compareAndSet(false, true)) {
                                deletionJob?.cancel()
                                continuation.resume(Result.success())
                            }
                        }
                    }
                    val onError: (String) -> Unit = { raw ->
                        if (finished.compareAndSet(false, true)) {
                            controller.reportOfflineMapDownloadError(raw)
                            deletionJob?.cancel()
                            val outcome = if (isPermanentError(raw) || runAttemptCount >= MAX_RETRY_ATTEMPTS) {
                                Result.failure()
                            } else {
                                Result.retry()
                            }
                            continuation.resume(outcome)
                        }
                    }
                    if (finished.get()) return@suspendCancellableCoroutine
                    try {
                        val downloader = controller.tileDownloaderForWorker()
                        if (finished.get()) return@suspendCancellableCoroutine
                        if (startBounds != null) {
                            downloader.startDownload(
                                pack = pack,
                                bounds = startBounds,
                                onUpdate = onUpdate,
                                onError = onError,
                            )
                        } else {
                            downloader.resumeDownload(
                                pack = pack,
                                onUpdate = onUpdate,
                                onError = onError,
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                        if (finished.compareAndSet(false, true)) {
                            controller.reportOfflineMapDownloadError(
                                error.message ?: error::class.simpleName.orEmpty(),
                            )
                            deletionJob?.cancel()
                            continuation.resume(Result.failure())
                        }
                    }
                }
            } finally {
                deletionJob?.cancel()
                if (finished.compareAndSet(false, true)) {
                    controller.pauseDownloadForWorkerCancellation(pack.id)
                }
            }
        }

    private fun createForegroundInfo(packName: String): ForegroundInfo {
        ConnectionNotification.ensureChannel(applicationContext)
        val title = packName.takeIf { it.isNotBlank() }
            ?: applicationContext.getString(CoreR.string.settings_offline_maps_download_region)
        val notification = NotificationCompat.Builder(applicationContext, ConnectionNotification.CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(applicationContext.getString(CoreR.string.settings_offline_maps_downloading))
            .setSmallIcon(R.drawable.ic_stat_meshcore)
            .setColor(NOTIFICATION_ACCENT_COLOR)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setProgress(0, 0, true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                FOREGROUND_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(FOREGROUND_NOTIFICATION_ID, notification)
        }
    }

    private fun isPermanentError(raw: String): Boolean = raw == OFFLINE_MAP_TILE_LIMIT_TOKEN

    companion object {
        const val WORK_TAG = "offline-map-download"
        const val KEY_PACK_ID = "pack_id"
        const val KEY_ACTION = "action"
        const val ACTION_START = "start"
        const val ACTION_RESUME = "resume"
        const val KEY_SW_LAT = "sw_lat"
        const val KEY_SW_LNG = "sw_lng"
        const val KEY_NE_LAT = "ne_lat"
        const val KEY_NE_LNG = "ne_lng"
        private const val FOREGROUND_NOTIFICATION_ID = 1002
        private const val MAX_RETRY_ATTEMPTS = 3

        fun uniqueWorkName(packId: String): String = "offline-map-$packId"
    }
}

private fun Data.readBoundsOrNull(): CoordinateBounds? {
    val swLat = keyValueMap[OfflineMapDownloadWorker.KEY_SW_LAT] as? Double ?: return null
    val swLng = keyValueMap[OfflineMapDownloadWorker.KEY_SW_LNG] as? Double ?: return null
    val neLat = keyValueMap[OfflineMapDownloadWorker.KEY_NE_LAT] as? Double ?: return null
    val neLng = keyValueMap[OfflineMapDownloadWorker.KEY_NE_LNG] as? Double ?: return null
    return CoordinateBounds(
        sw = LatLng(latitude = swLat, longitude = swLng),
        ne = LatLng(latitude = neLat, longitude = neLng),
    )
}
