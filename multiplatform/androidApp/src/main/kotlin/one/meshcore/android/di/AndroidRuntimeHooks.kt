package one.meshcore.android.di

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.android.AndroidSystemBridges
import one.meshcore.android.ConnectionService
import one.meshcore.android.CrashLogRecorder
import one.meshcore.android.MessageNotificationChannels
import one.meshcore.android.demoFixtureActivation
import one.meshcore.android.postReconnectPromptNotification
import one.meshcore.android.withPartialWakeLock
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.billing.EntitlementReconciler
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.BleScanController
import one.meshcore.connection.DeviceSyncListener
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.bleBluetoothStateChangedLine
import one.meshcore.connection.blePoweredOnAttemptingLine
import one.meshcore.connection.isBluetoothPowerOnEdge
import one.meshcore.connection.lastConnectedDeviceHandle
import one.meshcore.contact.StaleNodeCleanupScheduler
import one.meshcore.di.AppClock
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.AppLifecycleHooks
import one.meshcore.di.AppLoggers
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.DefaultDispatcher
import one.meshcore.di.IoDispatcher
import one.meshcore.map.LocationService
import one.meshcore.navigation.PendingExternalUrl
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.stores.RustRxLogStore
import one.meshcore.session.runStartupStepsIndependently
import one.meshcore.settings.DemoModeStore
import one.meshcore.settings.PlatformDiagnostics
import one.meshcore.settings.restoreDebugLogCollection
import one.meshcore.transport.android.bluetoothAdapterEnabled
import one.meshcore.transport.android.observeBluetoothAdapterState
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

private const val BT_RECONNECT_WAKE_LOCK_TAG = "meshcore:bt-power-reconnect"
private const val BT_RECONNECT_WAKE_LOCK_TIMEOUT_MS = 20_000L
private const val WIFI_RECONNECT_EDGE_WAKE_LOCK_TAG = "meshcore:wifi-available-edge"
private const val CALLBACK_EDGE_LEASE_SECONDS = 5
private const val ADAPTER_EVENT_BUFFER_CAPACITY = 16

internal suspend fun handleBluetoothAdapterPowerOn(
    radioTransport: AndroidRadioTransport,
    startConnectionService: () -> Boolean,
    stopConnectionService: () -> Unit,
    postReconnectPrompt: () -> Unit,
    withWakeLock: suspend (suspend () -> Boolean) -> Boolean,
    onLogAttempting: (String) -> Unit,
): Boolean {
    val bleMac = radioTransport.bleMacEligibleForAdapterPowerOn() ?: return false
    onLogAttempting(bleMac.formatted)
    return withWakeLock {
        if (!startConnectionService()) {
            postReconnectPrompt()
            return@withWakeLock false
        }
        try {
            radioTransport.reconnectBleOnAdapterPowerOn(bleMac)
            true
        } finally {
            if (!radioTransport.shouldMaintainConnectionService) {
                stopConnectionService()
            }
        }
    }
}

internal suspend fun collectPacketsPerMinuteWhileActive(
    isForeground: StateFlow<Boolean>,
    connectionState: StateFlow<RadioConnectionState>,
    observePacketsPerMinute: () -> Flow<Int>,
    onPacketsPerMinute: (Int) -> Unit,
) {
    combine(isForeground, connectionState) { foreground, state ->
        foreground && state.isConnected
    }.distinctUntilChanged().collectLatest { active ->
        if (active) {
            observePacketsPerMinute().collect(onPacketsPerMinute)
        } else {
            onPacketsPerMinute(0)
        }
    }
}

@Inject
@ContributesIntoSet(AppScope::class)
@SingleIn(AppScope::class)
class AndroidDeviceSyncListener(
    private val appLoggers: AppLoggers,
    private val staleNodeCleanupScheduler: StaleNodeCleanupScheduler,
    private val notificationActions: Lazy<AndroidNotificationActionsController>,
    private val appSessionCoordinator: Lazy<AppSessionCoordinator>,
) : DeviceSyncListener {
    override suspend fun onDeviceSynced() {
        runStartupStepsIndependently(
            appLoggers.connectionLogger::warning,
            "Sync completion failed",
            { staleNodeCleanupScheduler.performCleanup() },
            { notificationActions.value.refreshSendMessageShortcuts() },
            { appSessionCoordinator.value.syncCompanionPresence() },
        )
    }
}

@Suppress("LongParameterList", "TooManyFunctions")
@Inject
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
class AndroidRuntimeHooks(
    private val appContext: Context,
    @param:AppCoroutineScope private val appScope: CoroutineScope,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @param:DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
    private val clock: AppClock,
    private val preferences: PreferencesStore,
    private val locationService: LocationService,
    private val bleScanController: BleScanController,
    private val demoModeStore: DemoModeStore,
    private val rxLogStore: RustRxLogStore,
    private val channels: AppRuntimeChannels,
    private val pendingExternalUrl: PendingExternalUrl,
    private val activeSession: ActiveSessionProvider,
    private val radioTransport: AndroidRadioTransport,
    private val appState: AppSessionCoordinator,
    private val appLoggers: AppLoggers,
    private val platformDiagnostics: AndroidPlatformDiagnostics,
    private val notificationActions: AndroidNotificationActionsController,
    private val offlineMaps: Lazy<AndroidOfflineMapsController>,
    private val entitlementReconciler: Lazy<EntitlementReconciler>,
    private val transportPorts: AndroidTransportPorts,
) : AppLifecycleHooks {
    private val runtimeStarted = AtomicBoolean(false)
    private val isForegroundFlow = MutableStateFlow(false)

    override fun platformDiagnostics(): PlatformDiagnostics = platformDiagnostics.platformDiagnostics()

    override fun onPlatformStartRuntime() {
        if (!runtimeStarted.compareAndSet(false, true)) return
        appState.startRadioSessionObservers()
        appState.watchCompanionAssociationRemovals()
        appScope.launch {
            withContext(ioDispatcher) {
                entitlementReconciler.value.hydrateFromCache()
                restoreDebugLogCollection(preferences) { enabled ->
                    CrashLogRecorder.syncCollectionMarker(appContext.filesDir, enabled)
                }
                CrashLogRecorder.ingestPendingCrashLogs(appContext.filesDir)
            }
            offlineMaps.value.loadOfflineMapPacks()
            var previousBluetoothOn = appContext.bluetoothAdapterEnabled()
            val adapterEvents = Channel<Boolean>(
                capacity = ADAPTER_EVENT_BUFFER_CAPACITY,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
            val adapterConsumer = appScope.launch {
                for (on in adapterEvents) {
                    val wasOn = previousBluetoothOn
                    previousBluetoothOn = on
                    appLoggers.connectionLogger.warning(bleBluetoothStateChangedLine(on))
                    if (on) {
                        if (isBluetoothPowerOnEdge(wasOn, on)) {
                            handleBluetoothAdapterPowerOn(
                                radioTransport = radioTransport,
                                startConnectionService = { ConnectionService.start(appContext) },
                                stopConnectionService = { ConnectionService.stop(appContext) },
                                postReconnectPrompt = { postReconnectPromptNotification(appContext) },
                                withWakeLock = { block ->
                                    withPartialWakeLock(
                                        appContext,
                                        BT_RECONNECT_WAKE_LOCK_TAG,
                                        BT_RECONNECT_WAKE_LOCK_TIMEOUT_MS,
                                        block,
                                    )
                                },
                                onLogAttempting = { handle ->
                                    appLoggers.connectionLogger.warning(blePoweredOnAttemptingLine(handle))
                                },
                            )
                        }
                    } else {
                        radioTransport.standDownBleReconnectOnAdapterOff()
                    }
                }
            }
            val adapterHandle = appContext.observeBluetoothAdapterState {
                transportPorts.wakeLockGuard.acquireLease(
                    BT_RECONNECT_WAKE_LOCK_TAG,
                    CALLBACK_EDGE_LEASE_SECONDS.seconds,
                )
                adapterEvents.trySend(appContext.bluetoothAdapterEnabled())
            }
            val wifiEvents = Channel<Unit>(Channel.CONFLATED)
            val wifiConsumer = appScope.launch {
                for (ignored in wifiEvents) {
                    if (radioTransport.armWifiReconnectOnWifiAvailable() && !ConnectionService.start(appContext)) {
                        postReconnectPromptNotification(appContext)
                    }
                }
            }
            val wifiHandle = transportPorts.observeWifiAvailability(
                onAvailable = {
                    transportPorts.wakeLockGuard.acquireLease(
                        WIFI_RECONNECT_EDGE_WAKE_LOCK_TAG,
                        CALLBACK_EDGE_LEASE_SECONDS.seconds,
                    )
                    wifiEvents.trySend(Unit)
                },
            )
            appScope.coroutineContext.job.invokeOnCompletion {
                adapterHandle.close()
                adapterEvents.close()
                adapterConsumer.cancel()
                wifiHandle.close()
                wifiEvents.close()
                wifiConsumer.cancel()
            }
        }
        appScope.launch {
            demoFixtureActivation(
                demoModeStore.isEnabled,
                demoModeStore.isScreenshotModeEnabled,
            ).collectLatest {
                appState.refreshUnread()
            }
        }
        appScope.launch(defaultDispatcher) {
            collectPacketsPerMinuteWhileActive(
                isForeground = isForegroundFlow,
                connectionState = activeSession.connectionState,
                observePacketsPerMinute = { rxLogStore.observePacketsPerMinute(clock::nowEpochMillis) },
                onPacketsPerMinute = { channels.packetsPerMinute.value = it },
            )
        }
    }

    override suspend fun onPlatformForeground() {
        val isSimulator = activeSession.connectionState.value.handle?.let(transportPorts::isSimulatorHandle) == true ||
            preferences.lastConnectedDeviceHandle()?.let(transportPorts::isSimulatorHandle) == true
        if (radioTransport.isConnectionWanted() && !isSimulator) {
            ConnectionService.start(appContext)
        }
        locationService.refreshAuthorization()
        withContext(ioDispatcher) { AndroidSystemBridges.scrubExpiredExportCaches(appContext) }
        MessageNotificationChannels.ensureChannels(appContext)
        offlineMaps.value.resumeAllOfflineMapPacks()
        notificationActions.refreshSendMessageShortcuts()
        notificationActions.refreshSendAdvertShortcuts()
    }

    override fun onPlatformForegroundChanged(isForeground: Boolean) {
        isForegroundFlow.value = isForeground
        bleScanController.setForeground(isForeground)
    }

    override fun onPlatformAppReady() {
        pendingExternalUrl.markReady { notificationActions.routeExternal(it) }
        channels.pendingConversationOpen.markReady { notificationActions.openConversationFromNotification(it) }
        channels.pendingContactOpen.markReady { notificationActions.openContactFromNotification(it) }
    }
}
