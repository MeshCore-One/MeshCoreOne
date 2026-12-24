package one.meshcore.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import one.meshcore.android.di.AndroidOfflineMapsController
import one.meshcore.android.di.PendingOfflineResumeIds
import one.meshcore.map.CoordinateBounds
import one.meshcore.map.LatLng
import one.meshcore.map.OFFLINE_MAP_TILE_LIMIT_TOKEN
import one.meshcore.map.OfflineMapLayer
import one.meshcore.map.OfflineMapPack
import one.meshcore.map.OfflineMapPackRegistry
import one.meshcore.map.OfflineMapTileDownloader
import one.meshcore.map.saveToPrefs
import one.meshcore.prefs.InMemoryPreferencesStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OfflineMapDownloadWorkerTest {
    private lateinit var context: Context
    private lateinit var prefsDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        prefsDir = File(context.cacheDir, "offline-worker-test-${System.nanoTime()}").apply { mkdirs() }
        val config = Configuration.Builder()
            .setMinimumLoggingLevel(android.util.Log.DEBUG)
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
    }

    @After
    fun tearDown() {
        WorkManagerTestInitHelper.closeWorkDatabase()
        prefsDir.deleteRecursively()
    }

    @Test
    fun schedulerEnqueuesUniqueNetworkConstrainedWorkAndCancels() {
        val scheduler = WorkManagerOfflineMapWorkScheduler(context)
        val bounds = CoordinateBounds(sw = LatLng(37.7, -122.5), ne = LatLng(37.8, -122.4))

        scheduler.enqueueStart("pack-1", bounds)

        val workManager = WorkManager.getInstance(context)
        val enqueued = workManager.getWorkInfosForUniqueWork(OfflineMapDownloadWorker.uniqueWorkName("pack-1")).get()
        assertEquals(1, enqueued.size)
        assertEquals(WorkInfo.State.ENQUEUED, enqueued.single().state)
        assertEquals(NetworkType.CONNECTED, enqueued.single().constraints.requiredNetworkType)
        assertTrue(OfflineMapDownloadWorker.WORK_TAG in enqueued.single().tags)

        scheduler.cancel("pack-1")
        val afterCancel = workManager.getWorkInfosForUniqueWork(OfflineMapDownloadWorker.uniqueWorkName("pack-1")).get()
        assertEquals(WorkInfo.State.CANCELLED, afterCancel.single().state)
    }

    @Test
    fun workerHydratesPersistedPackAndCompletesDownload() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = InMemoryPreferencesStore()
        val bounds = CoordinateBounds(sw = LatLng(37.7, -122.5), ne = LatLng(37.8, -122.4))
        val seededPack = OfflineMapPack(
            id = "pack-hydrate",
            name = "Bay",
            layer = OfflineMapLayer.BASE,
            createdAtEpochSeconds = 1_700_000_000L,
            bounds = bounds,
        )
        OfflineMapPackRegistry().apply { upsert(seededPack) }.saveToPrefs(prefs)

        val downloader = FakeOfflineMapTileDownloader(
            onStart = { pack, _, onUpdate, _ ->
                onUpdate(pack.copy(progress = 0.5, completed = false))
                onUpdate(pack.copy(progress = 1.0, completed = true, sizeBytes = 4096L))
            },
        )
        val controller = AndroidOfflineMapsController(
            appContext = context,
            appScope = backgroundScope,
            ioDispatcher = dispatcher,
            preferences = prefs,
            offlineMapPackRegistry = OfflineMapPackRegistry(),
            pendingResume = PendingOfflineResumeIds(),
            offlineMapTileDownloader = lazyOf(downloader),
            workScheduler = RecordingWorkScheduler(),
        )
        val worker = TestListenableWorkerBuilder<OfflineMapDownloadWorker>(context)
            .setInputData(
                Data.Builder()
                    .putString(OfflineMapDownloadWorker.KEY_PACK_ID, seededPack.id)
                    .putString(OfflineMapDownloadWorker.KEY_ACTION, OfflineMapDownloadWorker.ACTION_START)
                    .putDouble(OfflineMapDownloadWorker.KEY_SW_LAT, bounds.sw.latitude)
                    .putDouble(OfflineMapDownloadWorker.KEY_SW_LNG, bounds.sw.longitude)
                    .putDouble(OfflineMapDownloadWorker.KEY_NE_LAT, bounds.ne.latitude)
                    .putDouble(OfflineMapDownloadWorker.KEY_NE_LNG, bounds.ne.longitude)
                    .build(),
            )
            .setWorkerFactory(MeshCoreWorkerFactory(lazyOf(controller), dispatcher))
            .build()

        val result = worker.doWork()
        advanceUntilIdle()

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(listOf(seededPack.id), downloader.startedPackIds)
        assertTrue(controller.offlineMapPackRegistry.get(seededPack.id)?.completed == true)
    }

    @Test
    fun workerRetriesTransientErrorAndFailsPermanentError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = InMemoryPreferencesStore()
        val pack = OfflineMapPack(
            id = "pack-err",
            name = "Hills",
            layer = OfflineMapLayer.BASE,
            createdAtEpochSeconds = 1_700_000_000L,
        )

        var errorToEmit = "network-timeout"
        val downloader = FakeOfflineMapTileDownloader(
            onResume = { _, _, onError -> onError(errorToEmit) },
        )
        val registry = OfflineMapPackRegistry().apply { upsert(pack) }
        val controller = AndroidOfflineMapsController(
            appContext = context,
            appScope = backgroundScope,
            ioDispatcher = dispatcher,
            preferences = prefs,
            offlineMapPackRegistry = registry,
            pendingResume = PendingOfflineResumeIds(),
            offlineMapTileDownloader = lazyOf(downloader),
            workScheduler = RecordingWorkScheduler(),
        )
        val input = Data.Builder()
            .putString(OfflineMapDownloadWorker.KEY_PACK_ID, pack.id)
            .putString(OfflineMapDownloadWorker.KEY_ACTION, OfflineMapDownloadWorker.ACTION_RESUME)
            .build()

        val retryWorker = TestListenableWorkerBuilder<OfflineMapDownloadWorker>(context)
            .setInputData(input)
            .setWorkerFactory(MeshCoreWorkerFactory(lazyOf(controller), dispatcher))
            .build()
        assertEquals(ListenableWorker.Result.retry(), retryWorker.doWork())

        errorToEmit = OFFLINE_MAP_TILE_LIMIT_TOKEN
        val failWorker = TestListenableWorkerBuilder<OfflineMapDownloadWorker>(context)
            .setInputData(input)
            .setWorkerFactory(MeshCoreWorkerFactory(lazyOf(controller), dispatcher))
            .build()
        assertEquals(ListenableWorker.Result.failure(), failWorker.doWork())
    }

    @Test
    fun workerCancellationPausesNativeDownloaderWithoutMarkingUserPaused() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = InMemoryPreferencesStore()
        val pack = OfflineMapPack(
            id = "pack-cancel",
            name = "Coast",
            layer = OfflineMapLayer.BASE,
            createdAtEpochSeconds = 1_700_000_000L,
        )
        val downloader = FakeOfflineMapTileDownloader()
        val registry = OfflineMapPackRegistry().apply { upsert(pack) }
        val controller = AndroidOfflineMapsController(
            appContext = context,
            appScope = backgroundScope,
            ioDispatcher = dispatcher,
            preferences = prefs,
            offlineMapPackRegistry = registry,
            pendingResume = PendingOfflineResumeIds(),
            offlineMapTileDownloader = lazyOf(downloader),
            workScheduler = RecordingWorkScheduler(),
        )
        val worker = TestListenableWorkerBuilder<OfflineMapDownloadWorker>(context)
            .setInputData(
                Data.Builder()
                    .putString(OfflineMapDownloadWorker.KEY_PACK_ID, pack.id)
                    .putString(OfflineMapDownloadWorker.KEY_ACTION, OfflineMapDownloadWorker.ACTION_RESUME)
                    .build(),
            )
            .setWorkerFactory(MeshCoreWorkerFactory(lazyOf(controller), dispatcher))
            .build()

        val job = async { worker.doWork() }
        advanceUntilIdle()
        job.cancelAndJoin()

        assertEquals(listOf(pack.id), downloader.pausedPackIds)
        assertFalse(controller.offlineMapPackRegistry.get(pack.id)?.paused == true)
    }

    @Test
    fun workerTerminatesWithFailureWhenPackIsDeletedMidDownload() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = InMemoryPreferencesStore()
        val pack = OfflineMapPack(
            id = "pack-delete-mid",
            name = "Ridge",
            layer = OfflineMapLayer.BASE,
            createdAtEpochSeconds = 1_700_000_000L,
        )
        var capturedOnUpdate: ((OfflineMapPack) -> Unit)? = null
        val downloader = FakeOfflineMapTileDownloader(
            onResume = { _, onUpdate, _ -> capturedOnUpdate = onUpdate },
        )
        val registry = OfflineMapPackRegistry().apply { upsert(pack) }
        val controller = AndroidOfflineMapsController(
            appContext = context,
            appScope = backgroundScope,
            ioDispatcher = dispatcher,
            preferences = prefs,
            offlineMapPackRegistry = registry,
            pendingResume = PendingOfflineResumeIds(),
            offlineMapTileDownloader = lazyOf(downloader),
            workScheduler = RecordingWorkScheduler(),
        )
        val worker = TestListenableWorkerBuilder<OfflineMapDownloadWorker>(context)
            .setInputData(
                Data.Builder()
                    .putString(OfflineMapDownloadWorker.KEY_PACK_ID, pack.id)
                    .putString(OfflineMapDownloadWorker.KEY_ACTION, OfflineMapDownloadWorker.ACTION_RESUME)
                    .build(),
            )
            .setWorkerFactory(MeshCoreWorkerFactory(lazyOf(controller), dispatcher))
            .build()

        val job = async { worker.doWork() }
        advanceUntilIdle()
        assertEquals(listOf(pack.id), downloader.resumedPackIds)
        assertFalse(job.isCompleted)

        registry.remove(pack.id)
        advanceUntilIdle()

        assertEquals(ListenableWorker.Result.failure(), job.await())
        assertEquals(listOf(pack.id), downloader.pausedPackIds)

        capturedOnUpdate!!.invoke(pack.copy(progress = 0.75, completed = false))
        advanceUntilIdle()
        assertEquals(null, registry.get(pack.id))
    }

    @Test
    fun workerReturnsFailureWhenStartDownloadThrowsSynchronously() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = InMemoryPreferencesStore()
        val bounds = CoordinateBounds(sw = LatLng(37.7, -122.5), ne = LatLng(37.8, -122.4))
        val pack = OfflineMapPack(
            id = "pack-sync-throw",
            name = "Valley",
            layer = OfflineMapLayer.BASE,
            createdAtEpochSeconds = 1_700_000_000L,
            bounds = bounds,
        )
        val downloader = FakeOfflineMapTileDownloader(
            onStart = { _, _, _, _ -> throw IllegalStateException("maplibre boom") },
        )
        val registry = OfflineMapPackRegistry().apply { upsert(pack) }
        val controller = AndroidOfflineMapsController(
            appContext = context,
            appScope = backgroundScope,
            ioDispatcher = dispatcher,
            preferences = prefs,
            offlineMapPackRegistry = registry,
            pendingResume = PendingOfflineResumeIds(),
            offlineMapTileDownloader = lazyOf(downloader),
            workScheduler = RecordingWorkScheduler(),
        )
        val worker = TestListenableWorkerBuilder<OfflineMapDownloadWorker>(context)
            .setInputData(
                Data.Builder()
                    .putString(OfflineMapDownloadWorker.KEY_PACK_ID, pack.id)
                    .putString(OfflineMapDownloadWorker.KEY_ACTION, OfflineMapDownloadWorker.ACTION_START)
                    .putDouble(OfflineMapDownloadWorker.KEY_SW_LAT, bounds.sw.latitude)
                    .putDouble(OfflineMapDownloadWorker.KEY_SW_LNG, bounds.sw.longitude)
                    .putDouble(OfflineMapDownloadWorker.KEY_NE_LAT, bounds.ne.latitude)
                    .putDouble(OfflineMapDownloadWorker.KEY_NE_LNG, bounds.ne.longitude)
                    .build(),
            )
            .setWorkerFactory(MeshCoreWorkerFactory(lazyOf(controller), dispatcher))
            .build()

        val result = worker.doWork()
        advanceUntilIdle()

        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(listOf(pack.id), downloader.startedPackIds)
        assertEquals("maplibre boom", controller.offlineMapDownloadError.value)
    }

    private class RecordingWorkScheduler : OfflineMapWorkScheduler {
        val started = mutableListOf<String>()
        val resumed = mutableListOf<String>()
        val cancelled = mutableListOf<String>()

        override fun enqueueStart(packId: String, bounds: CoordinateBounds) {
            started += packId
        }

        override fun enqueueResume(packId: String) {
            resumed += packId
        }

        override fun cancel(packId: String) {
            cancelled += packId
        }
    }

    private class FakeOfflineMapTileDownloader(
        private val onStart: (OfflineMapPack, CoordinateBounds, (OfflineMapPack) -> Unit, (String) -> Unit) -> Unit =
            { _, _, _, _ -> },
        private val onResume: (OfflineMapPack, (OfflineMapPack) -> Unit, (String) -> Unit) -> Unit =
            { _, _, _ -> },
    ) : OfflineMapTileDownloader {
        val startedPackIds = mutableListOf<String>()
        val resumedPackIds = mutableListOf<String>()
        val pausedPackIds = mutableListOf<String>()

        override fun startDownload(
            pack: OfflineMapPack,
            bounds: CoordinateBounds,
            onUpdate: (OfflineMapPack) -> Unit,
            onError: (String) -> Unit,
        ) {
            startedPackIds += pack.id
            onStart(pack, bounds, onUpdate, onError)
        }

        override fun pauseDownload(packId: String) {
            pausedPackIds += packId
        }

        override fun resumeDownload(
            pack: OfflineMapPack,
            onUpdate: (OfflineMapPack) -> Unit,
            onError: (String) -> Unit,
        ) {
            resumedPackIds += pack.id
            onResume(pack, onUpdate, onError)
        }

        override fun deleteNativePack(packId: String) = Unit
    }
}
