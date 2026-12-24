package one.meshcore.android.di

import android.content.Context
import android.content.res.Configuration
import androidx.core.app.NotificationManagerCompat
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import one.meshcore.android.AndroidCompanionDeviceRegistry
import one.meshcore.android.AndroidNotificationPoster
import one.meshcore.android.AndroidWakeLockGuard
import one.meshcore.android.AndroidWakefulScheduler
import one.meshcore.android.DistributionFlavor
import one.meshcore.android.NetworkAvailabilityMonitor
import one.meshcore.connection.BleScanController
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.AppLoggers
import one.meshcore.di.ConnectionCoroutineScope
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.IoDispatcher
import one.meshcore.di.SimulatorSessionSpec
import one.meshcore.map.LocationService
import one.meshcore.model.Uuid
import one.meshcore.simulator.MockDataProvider
import one.meshcore.simulator.SimulatorMeshLink
import one.meshcore.transport.BleLinkDefaults
import one.meshcore.transport.MeshLink
import one.meshcore.transport.TcpMeshLink
import one.meshcore.transport.TcpProbeResult
import one.meshcore.transport.WakeLockGuard
import one.meshcore.transport.WakefulScheduler
import one.meshcore.transport.android.AndroidBleMeshLink
import one.meshcore.transport.android.AndroidCentralManagerProvider
import one.meshcore.transport.android.AndroidWifiSocketBinder
import one.meshcore.transport.android.bluetoothAdapterEnabled
import one.meshcore.transport.android.hasBleConnectPermission
import one.meshcore.transport.android.isBleDeviceBonded
import one.meshcore.transport.android.observeBleBondEvents

@Suppress("LongParameterList")
@Inject
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
class AndroidTransportPorts(
    private val appContext: Context,
    @param:AppCoroutineScope private val appScope: CoroutineScope,
    @param:ConnectionCoroutineScope private val connectionScope: CoroutineScope,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    override val locationService: LocationService,
    override val bleScanController: BleScanController,
    override val notificationPoster: AndroidNotificationPoster,
    private val androidCompanionRegistry: AndroidCompanionDeviceRegistry,
    private val networkAvailabilityMonitor: NetworkAvailabilityMonitor,
    private val centralManagerProvider: AndroidCentralManagerProvider,
    private val appLoggers: AppLoggers,
) : HostTransportCapabilities {
    override val companionDeviceRegistry: CompanionDeviceRegistry get() = androidCompanionRegistry
    override val isOfflineFlow: StateFlow<Boolean> get() = networkAvailabilityMonitor.offline
    override val isBillingEnabled: Boolean get() = DistributionFlavor.BILLING_ENABLED
    override val wakeLockGuard: WakeLockGuard = AndroidWakeLockGuard(appContext)
    override val wakefulScheduler: WakefulScheduler = AndroidWakefulScheduler(appContext, wakeLockGuard).also {
        appScope.coroutineContext[Job]?.invokeOnCompletion { _ -> it.close() }
    }

    private val wifiSocketBinder = AndroidWifiSocketBinder(appContext).also { binder ->
        appScope.coroutineContext[Job]?.invokeOnCompletion { binder.close() }
    }

    override fun createBleLink(deviceId: String, reconnect: Boolean): MeshLink = AndroidBleMeshLink(
        scope = connectionScope,
        context = appContext,
        deviceId = deviceId,
        ioDispatcher = ioDispatcher,
        options = AndroidBleMeshLink.Options(
            discoveryWindow = if (reconnect) {
                BleLinkDefaults.AUTO_RECONNECT_DISCOVERY_WINDOW
            } else {
                BleLinkDefaults.DEFAULT_DISCOVERY_WINDOW
            },
            autoConnect = reconnect,
            bluetoothConnectAuthorized = { appContext.hasBleConnectPermission() },
            bondEvents = appContext.observeBleBondEvents(deviceId),
            isBonded = { appContext.isBleDeviceBonded(deviceId) },
            wakeLockGuard = wakeLockGuard,
            centralManagerProvider = centralManagerProvider,
        ),
    )

    override fun createWifiLink(host: String, port: Int, heartbeat: suspend () -> TcpProbeResult): MeshLink =
        TcpMeshLink(
            host = host,
            port = port,
            scope = connectionScope,
            options = TcpMeshLink.Options(
                heartbeat = heartbeat,
                ioDispatcher = ioDispatcher,
                networkBinder = wifiSocketBinder,
                closeDispatcher = ioDispatcher,
                wakefulScheduler = wakefulScheduler,
                wakeLockGuard = wakeLockGuard,
            ),
        )

    fun observeWifiAvailability(onAvailable: () -> Unit, onLost: () -> Unit = {}): AutoCloseable =
        wifiSocketBinder.observeWifiAvailability(onAvailable, onLost)

    override fun bluetoothAdapterEnabled(): Boolean = appContext.bluetoothAdapterEnabled()

    override fun bluetoothConnectAuthorized(): Boolean = appContext.hasBleConnectPermission()

    override fun isSimulatorHandle(handle: String): Boolean = handle == MockDataProvider.SIMULATOR_HANDLE

    override fun isSimulatorDeviceId(id: Uuid): Boolean = MockDataProvider.isSimulatorDeviceId(id)

    override fun createSimulatorSession(nowEpochSeconds: Double): SimulatorSessionSpec = SimulatorSessionSpec(
        handle = MockDataProvider.SIMULATOR_HANDLE,
        deviceName = MockDataProvider.SIMULATOR_DEVICE_NAME,
        device = MockDataProvider.simulatorDevice(nowEpochSeconds),
        link = SimulatorMeshLink(),
    )

    override fun isDarkAppearancePreferred(): Boolean =
        (appContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    override fun isNetworkOffline(): Boolean = networkAvailabilityMonitor.offline.value

    override fun isNotificationsAuthorized(): Boolean =
        NotificationManagerCompat.from(appContext).areNotificationsEnabled()

    override fun logNotificationDiagnostic(message: String) {
        appLoggers.connectionLogger.warning(message)
    }
}
