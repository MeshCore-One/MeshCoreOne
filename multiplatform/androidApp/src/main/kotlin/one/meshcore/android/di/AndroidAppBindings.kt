package one.meshcore.android.di

import android.content.Context
import android.util.Log
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import one.meshcore.android.AskedPermissionsCache
import one.meshcore.android.DistributionFlavor
import one.meshcore.android.NetworkAvailabilityMonitor
import one.meshcore.android.billing.AndroidEntitlementCache
import one.meshcore.android.rust.AndroidRustRuntimeController
import one.meshcore.billing.BillingClient
import one.meshcore.billing.EntitlementCache
import one.meshcore.billing.EntitlementReconciler
import one.meshcore.billing.EntitlementStore
import one.meshcore.billing.PurchaseFulfiller
import one.meshcore.chat.linkpreview.AndroidPreviewImageProcessor
import one.meshcore.chat.linkpreview.PreviewImageProcessor
import one.meshcore.connection.BleScanController
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.AppStoragePaths
import one.meshcore.di.DefaultDispatcher
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.IoDispatcher
import one.meshcore.di.MainDispatcher
import one.meshcore.map.LocationService
import one.meshcore.map.MapLibreMapSnapshotRenderer
import one.meshcore.map.MapLibreOfflineMapTileDownloader
import one.meshcore.map.MapSnapshotStore
import one.meshcore.map.OfflineMapTileDownloader
import one.meshcore.map.android.AndroidLocationService
import one.meshcore.prefs.DataStorePreferencesStore
import one.meshcore.remotenode.KeystoreNodePasswordStore
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.backup.RustBackupCoordinatorProvider
import one.meshcore.rust.bridge.RustEngineBridgeProvider
import one.meshcore.transport.android.AndroidBleScanController
import java.io.File
import java.util.concurrent.ConcurrentHashMap

@Inject
@SingleIn(AppScope::class)
class PendingOfflineResumeIds {
    val ids: MutableSet<String> = ConcurrentHashMap.newKeySet()
}

@ContributesTo(AppScope::class)
interface AndroidAppBindings {
    @Provides
    @SingleIn(AppScope::class)
    fun provideStoragePaths(appContext: Context): AppStoragePaths = AppStoragePaths(
        preferencesPathProvider = { appContext.filesDir.resolve("meshcore.preferences_pb").absolutePath },
        inlineImageDimensionsPathProvider = {
            appContext.filesDir.resolve("InlineImageDimensions.json").absolutePath
        },
        malwareCacheDirPathProvider = { appContext.filesDir.resolve("malware").absolutePath },
        linkPreviewCacheDirPathProvider = { appContext.cacheDir.resolve("link-previews").absolutePath },
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideAskedPermissionsCache(
        appContext: Context,
        @AppCoroutineScope scope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): AskedPermissionsCache = AskedPermissionsCache(
        context = appContext,
        scope = scope,
        ioDispatcher = ioDispatcher,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideLocationService(
        appContext: Context,
        @AppCoroutineScope scope: CoroutineScope,
        activityBridge: ActivityBridge,
        askedPermissionsCache: AskedPermissionsCache,
    ): LocationService = AndroidLocationService(
        context = appContext,
        scope = scope,
        requestSystemPermission = { activityBridge.requestLocationPermission() },
        hasAskedLocation = askedPermissionsCache::isLocationAsked,
        isAskedWarmed = askedPermissionsCache::isWarmedUp,
        awaitAskedWarmup = askedPermissionsCache::awaitWarmup,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideBleScanController(
        @AppCoroutineScope scope: CoroutineScope,
        appContext: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): BleScanController = AndroidBleScanController(scope, appContext, ioDispatcher)

    @Provides
    @SingleIn(AppScope::class)
    fun provideNodePasswordStore(
        appContext: Context,
        @AppCoroutineScope scope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): NodePasswordStore {
        val credentialPrefs = DataStorePreferencesStore.atPath(
            producePath = {
                appContext.noBackupFilesDir.resolve("datastore/node_passwords.preferences_pb").absolutePath
            },
            cleanupScope = scope,
            cleanupDispatcher = ioDispatcher,
            dataStoreScope = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + ioDispatcher),
            onCorruption = { error ->
                Log.w(LOG_TAG, "node password datastore corrupted and reset: ${error::class.simpleName}")
            },
        )
        return KeystoreNodePasswordStore(
            prefs = credentialPrefs,
            ioDispatcher = ioDispatcher,
            onKeyDestroyed = {
                Log.w(LOG_TAG, "node password keystore key permanently invalidated and regenerated")
            },
        )
    }

    @Provides
    @SingleIn(AppScope::class)
    fun provideOfflineMapTileDownloader(
        appContext: Context,
        pendingResume: PendingOfflineResumeIds,
    ): OfflineMapTileDownloader = MapLibreOfflineMapTileDownloader(appContext, pendingResume.ids)

    @Provides
    @SingleIn(AppScope::class)
    fun provideBillingClient(
        appContext: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        activityBridge: ActivityBridge,
    ): BillingClient = DistributionFlavor.createBillingClient(appContext, ioDispatcher) {
        activityBridge.billingActivity
    }

    @Provides
    @SingleIn(AppScope::class)
    fun provideEntitlementCache(
        appContext: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): EntitlementCache = AndroidEntitlementCache(
        cacheFileProvider = { File(appContext.noBackupFilesDir, AndroidEntitlementCache.FILE_NAME) },
        ioDispatcher = ioDispatcher,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideEntitlementReconciler(
        entitlementStore: EntitlementStore,
        billingClient: Lazy<BillingClient>,
        entitlementCache: EntitlementCache,
    ): EntitlementReconciler = EntitlementReconciler(
        entitlements = entitlementStore,
        fulfiller = object : PurchaseFulfiller {
            override suspend fun acknowledge(purchaseToken: String): Boolean =
                billingClient.value.acknowledge(purchaseToken)

            override suspend fun consume(purchaseToken: String): Boolean = billingClient.value.consume(purchaseToken)
        },
        cache = entitlementCache,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideMapSnapshotStore(
        appContext: Context,
        @AppCoroutineScope scope: CoroutineScope,
        @MainDispatcher mainDispatcher: CoroutineDispatcher,
        @DefaultDispatcher defaultDispatcher: CoroutineDispatcher,
    ): MapSnapshotStore = MapSnapshotStore(
        renderer = MapLibreMapSnapshotRenderer(
            context = appContext,
            mainDispatcher = mainDispatcher,
            computeDispatcher = defaultDispatcher,
        ),
        scope = scope,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun providePreviewImageProcessor(): PreviewImageProcessor = AndroidPreviewImageProcessor

    @Provides
    @SingleIn(AppScope::class)
    fun provideNetworkAvailabilityMonitor(
        appContext: Context,
        @AppCoroutineScope scope: CoroutineScope,
    ): NetworkAvailabilityMonitor = NetworkAvailabilityMonitor(appContext).also { monitor ->
        monitor.start()
        scope.coroutineContext.job.invokeOnCompletion { monitor.close() }
    }

    @Provides
    @SingleIn(AppScope::class)
    fun provideAndroidRustRuntimeController(
        appContext: Context,
        @AppCoroutineScope appScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        passwordStore: Lazy<NodePasswordStore>,
        transportPorts: Lazy<HostTransportCapabilities>,
    ): AndroidRustRuntimeController = AndroidRustRuntimeController(
        appContext = appContext,
        appScope = appScope,
        ioDispatcher = ioDispatcher,
        passwordStore = passwordStore,
        transportPorts = transportPorts,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideRustRuntimeHostProvider(controller: AndroidRustRuntimeController): RustRuntimeHostProvider =
        RustRuntimeHostProvider { controller.awaitHost() }

    @Provides
    @SingleIn(AppScope::class)
    fun provideRustEngineBridgeProvider(controller: AndroidRustRuntimeController): RustEngineBridgeProvider =
        RustEngineBridgeProvider { controller.awaitBridge() }

    @Provides
    @SingleIn(AppScope::class)
    fun provideRustBackupCoordinatorProvider(controller: AndroidRustRuntimeController): RustBackupCoordinatorProvider =
        RustBackupCoordinatorProvider { controller.awaitBackupCoordinator() }
}

private const val LOG_TAG = "AndroidAppBindings"
