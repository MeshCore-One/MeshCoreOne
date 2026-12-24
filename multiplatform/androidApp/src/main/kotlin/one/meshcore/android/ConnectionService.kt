package one.meshcore.android

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import one.meshcore.app.AutoReconnectDecision
import one.meshcore.app.activate
import one.meshcore.connection.DisconnectReason
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.lastConnectedDeviceName
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.notification.StatusQueryCopies
import one.meshcore.notification.StatusQuerySnapshot
import one.meshcore.notification.statusQueryDialogText
import one.meshcore.transport.withOptionalWakeLock
import kotlin.time.Duration.Companion.seconds
import one.meshcore.core.resources.R as CoreR
open class ConnectionService : LifecycleService() {
    private val appGraph get() = (application as MeshCoreApplication).appGraph
    private var notificationJob: Job? = null
    private var reconnectJob: Job? = null
    private var latestStartId: Int = 0
    internal val localeGeneration = MutableStateFlow(0)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        latestStartId = startId
        ConnectionNotification.ensureChannel(this)

        val startGeneration = intent?.getLongExtra(EXTRA_START_GENERATION, NO_START_GENERATION) ?: NO_START_GENERATION
        val promoted = promoteToForeground(intent?.action, startId)
        val shouldRetireImmediately = coordinator.onPromoted(this, promoted, startGeneration)
        if (!promoted) {
            return START_NOT_STICKY
        }
        if (shouldRetireImmediately) {
            retireStart(startId)
            return START_NOT_STICKY
        }
        // START_STICKY restarts with a null intent after process death. A boot start uses
        // ACTION_BOOT_RECONNECT. Neither claims the in-app foreground gate, or banners stay suppressed.
        if (shouldReconnectAfterStickyRestart(intent) || shouldReconnectAfterBootStart(intent?.action)) {
            reconnectJob?.cancel()
            reconnectJob = lifecycleScope.launch {
                appGraph.hostTransportCapabilities.wakeLockGuard.withOptionalWakeLock(
                    RECONNECT_WAKE_LOCK_TAG,
                    RECONNECT_WAKE_LOCK_TIMEOUT,
                ) {
                    try {
                        val alreadyActivated = appGraph.appLifecycleController.hasCompletedActivation
                        val initialDecision = appGraph.appLifecycleController.activateHeadless().await()
                        val decision = if (alreadyActivated) {
                            appGraph.appSessionCoordinator.activate()
                        } else {
                            initialDecision
                        }
                        val mayRetire = decision == AutoReconnectDecision.SKIP_USER_DISCONNECTED ||
                            decision == AutoReconnectDecision.NOTHING_TO_RECONNECT
                        if (mayRetire && !appGraph.radioTransport.wantsConnection) {
                            retireStart(startId)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                        appGraph.appLoggers.connectionLogger.warning(
                            "Background reconnect failed: ${error::class.simpleName}",
                        )
                        if (!appGraph.radioTransport.state.value.isLinkUp) {
                            postReconnectPromptNotification(this@ConnectionService)
                        }
                        if (!appGraph.radioTransport.wantsConnection) {
                            retireStart(startId)
                        }
                    }
                }
            }
        } else {
            reconnectJob?.cancel()
            reconnectJob = null
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int) {
        handleTimeout(startId, fgsType = null)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleTimeout(startId, fgsType = fgsType)
    }

    private fun handleTimeout(startId: Int, fgsType: Int?) {
        val typeNote = fgsType?.let { ", type=$it" }.orEmpty()
        appGraph.appLoggers.connectionLogger.warning(
            "Foreground service timeout (startId=$startId$typeNote)",
        )
        reconnectJob?.cancel()
        reconnectJob = null
        notificationJob?.cancel()
        notificationJob = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java)?.cancel(ConnectionNotification.NOTIFICATION_ID)
        postReconnectPromptNotification(this)
        val graph = appGraph
        graph.appScope.launch {
            graph.hostTransportCapabilities.wakeLockGuard.withOptionalWakeLock(
                TIMEOUT_DISCONNECT_WAKE_LOCK_TAG,
                TIMEOUT_DISCONNECT_WAKE_LOCK_TIMEOUT,
            ) {
                graph.radioTransport.disconnect(DisconnectReason.FOREGROUND_SERVICE_TIMEOUT)
            }
        }
        coordinator.onInstanceTerminated(this)
        if (!stopSelfResult(startId)) stopSelf()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ConnectionNotification.ensureChannel(this)
        MessageNotificationChannels.ensureChannels(this)
        localeGeneration.value += 1
    }

    override fun onDestroy() {
        coordinator.onInstanceTerminated(this)
        reconnectJob?.cancel()
        reconnectJob = null
        notificationJob?.cancel()
        notificationJob = null
        super.onDestroy()
    }

    private fun promoteToForeground(intentAction: String?, startId: Int): Boolean {
        if (!startTypedForeground(currentConnectionNotification(), intentAction, startId)) return false
        if (notificationJob?.isActive == true) return true
        getSystemService(NotificationManager::class.java)?.let(::collectConnectionNotification)
        return true
    }

    private fun retireStart(startId: Int) {
        if (startId != latestStartId || !stopSelfResult(startId)) return
        coordinator.onRetired(this)
        notificationJob?.cancel()
        notificationJob = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun currentConnectionNotification() = ConnectionNotification.build(
        context = this,
        content = ConnectionNotification.Content(
            state = appGraph.appSessionCoordinator.connectionState.value,
            nodeName = appGraph.runtimeChannels.localNodeName.value,
            battery = appGraph.appSessionCoordinator.battery.value,
            batteryOcvArray = appGraph.appSessionCoordinator.batteryOcvArray.value,
            unreadCount = appGraph.runtimeChannels.unreadCount.value,
            packetsPerMinute = appGraph.runtimeChannels.packetsPerMinute.value,
        ),
    )

    // Android 14+ requires an eligible connectedDevice start and matching foreground type;
    // do not retry untyped `0` (which resolves back to connectedDevice or fails on API 34+).
    private fun startTypedForeground(notification: Notification, intentAction: String?, startId: Int): Boolean {
        val preferredType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }
        return try {
            startForegroundCompat(notification, preferredType)
            true
        } catch (error: SecurityException) {
            rejectForegroundStart(preferredType, error, intentAction, startId)
        } catch (error: IllegalStateException) {
            rejectForegroundStart(preferredType, error, intentAction, startId)
        }
    }

    internal open fun startForegroundCompat(notification: Notification, preferredType: Int) {
        ServiceCompat.startForeground(
            this,
            ConnectionNotification.NOTIFICATION_ID,
            notification,
            preferredType,
        )
    }

    private fun rejectForegroundStart(
        preferredType: Int,
        error: RuntimeException,
        intentAction: String?,
        startId: Int,
    ): Boolean {
        appGraph.appLoggers.connectionLogger.warning(
            "Foreground service type $preferredType rejected: ${error::class.simpleName}",
        )
        if (intentAction == null || shouldReconnectAfterBootStart(intentAction)) {
            postReconnectPromptNotification(this)
        }
        stopSelfResult(startId)
        return false
    }

    private fun collectConnectionNotification(manager: NotificationManager) {
        notificationJob = lifecycleScope.launch {
            val baseContent = combine(
                appGraph.appSessionCoordinator.connectionState,
                appGraph.runtimeChannels.localNodeName,
                appGraph.appSessionCoordinator.battery,
                appGraph.appSessionCoordinator.batteryOcvArray,
                appGraph.runtimeChannels.unreadCount,
            ) { state: RadioConnectionState, name: String?, battery: BatteryInfo?, ocvArray: List<Int>, unread: Int ->
                ConnectionNotification.Content(state, name, battery, ocvArray, unread)
            }
            var lastSpokenKey: SpokenStatusKey? = null
            var lastSpokenStatus: String? = null
            combine(baseContent, localeGeneration) { content, localeGen ->
                content to localeGen
            }.distinctUntilChanged().collectLatest { (content, localeGen) ->
                val spokenKey = SpokenStatusKey(
                    state = content.state,
                    nodeName = content.nodeName,
                    battery = content.battery,
                    batteryOcvArray = content.batteryOcvArray,
                    localeGen = localeGen,
                )
                val spoken = if (spokenKey == lastSpokenKey && lastSpokenStatus != null) {
                    lastSpokenStatus
                } else {
                    statusQueryDialogText(
                        StatusQuerySnapshot(
                            appReady = true,
                            state = content.state,
                            connectedName = content.nodeName,
                            offlineName = appGraph.preferencesStore.lastConnectedDeviceName(),
                            battery = content.battery,
                            ocvArray = content.batteryOcvArray,
                        ),
                        statusQueryCopies(),
                    ).also {
                        lastSpokenKey = spokenKey
                        lastSpokenStatus = it
                    }
                }
                currentCoroutineContext().ensureActive()
                manager.notify(
                    ConnectionNotification.NOTIFICATION_ID,
                    ConnectionNotification.build(
                        this@ConnectionService,
                        content.copy(
                            packetsPerMinute = appGraph.runtimeChannels.packetsPerMinute.value,
                            spokenStatus = spoken,
                        ),
                    ),
                )
            }
        }
    }

    private fun statusQueryCopies(): StatusQueryCopies = StatusQueryCopies(
        notReady = getString(CoreR.string.tools_intent_status_dialog_not_ready),
        connectedWithBattery = getString(CoreR.string.tools_intent_status_dialog_connected_with_battery),
        connectedNoBattery = getString(CoreR.string.tools_intent_status_dialog_connected_no_battery),
        connecting = getString(CoreR.string.tools_intent_status_dialog_connecting),
        disconnectedNamed = getString(CoreR.string.tools_intent_status_dialog_disconnected_named),
        disconnectedUnknown = getString(CoreR.string.tools_intent_status_dialog_disconnected_unknown),
        radioFallbackName = getString(CoreR.string.tools_intent_status_radio_fallback_name),
    )

    companion object {
        private val RECONNECT_WAKE_LOCK_TIMEOUT = 30.seconds
        private const val RECONNECT_WAKE_LOCK_TAG = "meshcore:service-reconnect"
        private val TIMEOUT_DISCONNECT_WAKE_LOCK_TIMEOUT = 5.seconds
        private const val TIMEOUT_DISCONNECT_WAKE_LOCK_TAG = "meshcore:fgs-timeout-disconnect"

        internal var coordinator: ConnectionServiceCoordinator = ConnectionServiceCoordinator()

        fun start(context: Context): Boolean {
            val intent = Intent(context, ConnectionService::class.java)
            return startForegroundSafely(context, intent)
        }

        fun startAfterBoot(context: Context): Boolean {
            val intent = Intent(context, ConnectionService::class.java).setAction(ACTION_BOOT_RECONNECT)
            return startForegroundSafely(context, intent)
        }

        fun stop(context: Context) {
            if (coordinator.onStopRequested()) {
                try {
                    context.stopService(Intent(context, ConnectionService::class.java))
                } catch (_: IllegalStateException) {
                } catch (_: SecurityException) {
                }
            }
        }

        private fun startForegroundSafely(context: Context, intent: Intent): Boolean {
            val startGeneration = coordinator.onStartRequested()
            intent.putExtra(EXTRA_START_GENERATION, startGeneration)
            val started = try {
                context.startForegroundService(intent)
                true
            } catch (error: IllegalStateException) {
                logBlockedStart(context, error)
                false
            } catch (error: SecurityException) {
                logBlockedStart(context, error)
                false
            }
            if (!started) {
                coordinator.onStartFailed(startGeneration)
            }
            return started
        }

        private fun logBlockedStart(context: Context, error: RuntimeException) {
            val detail = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                error is android.app.ForegroundServiceStartNotAllowedException
            ) {
                "ForegroundServiceStartNotAllowedException"
            } else {
                error::class.simpleName
            }
            (context.applicationContext as? MeshCoreApplication)
                ?.appGraph
                ?.appLoggers
                ?.connectionLogger
                ?.warning(
                    "Foreground service start blocked: $detail",
                )
        }
    }
}

internal fun shouldReconnectAfterStickyRestart(intent: Intent?): Boolean = intent == null

internal const val ACTION_BOOT_COMPLETED = "android.intent.action.BOOT_COMPLETED"

internal const val ACTION_MY_PACKAGE_REPLACED = "android.intent.action.MY_PACKAGE_REPLACED"

internal const val ACTION_BOOT_RECONNECT = "one.meshcore.android.action.BOOT_RECONNECT"
private const val EXTRA_START_GENERATION = "one.meshcore.android.extra.START_GENERATION"
internal const val NO_START_GENERATION = 0L

internal fun shouldStartConnectionAfterBoot(action: String?): Boolean =
    action == ACTION_BOOT_COMPLETED || action == ACTION_MY_PACKAGE_REPLACED

internal fun shouldReconnectAfterBootStart(action: String?): Boolean = action == ACTION_BOOT_RECONNECT

private data class SpokenStatusKey(
    val state: RadioConnectionState,
    val nodeName: String?,
    val battery: BatteryInfo?,
    val batteryOcvArray: List<Int>,
    val localeGen: Int,
)

internal class ConnectionServiceCoordinator {
    private val lock = Any()
    private val pendingStartGenerations = LinkedHashSet<Long>()
    private var stopRequestedBeforeStart = false
    private var runningInstance: ConnectionService? = null
    private var generation = 0L
    private var stoppedGeneration = 0L

    val snapshot: Triple<Int, Boolean, Boolean>
        get() = synchronized(lock) {
            Triple(pendingStartGenerations.size, stopRequestedBeforeStart, runningInstance != null)
        }

    fun onStartRequested(): Long = synchronized(lock) {
        stopRequestedBeforeStart = false
        generation += 1
        pendingStartGenerations.add(generation)
        generation
    }

    fun onStartFailed(startGeneration: Long = NO_START_GENERATION) {
        synchronized(lock) {
            removePendingStartLocked(startGeneration)
            if (pendingStartGenerations.isEmpty()) {
                stopRequestedBeforeStart = false
            }
        }
    }

    fun onPromoted(
        instance: ConnectionService,
        promoted: Boolean,
        startGeneration: Long = NO_START_GENERATION,
    ): Boolean = synchronized(lock) {
        val staleStart = startGeneration != NO_START_GENERATION && startGeneration <= stoppedGeneration
        removePendingStartLocked(startGeneration)
        if (!promoted) {
            if (pendingStartGenerations.isEmpty()) {
                stopRequestedBeforeStart = false
            }
            if (runningInstance === instance) runningInstance = null
            false
        } else if (staleStart || (stopRequestedBeforeStart && pendingStartGenerations.isEmpty())) {
            if (pendingStartGenerations.isEmpty()) {
                stopRequestedBeforeStart = false
            }
            if (runningInstance === instance) runningInstance = null
            true
        } else {
            runningInstance = instance
            false
        }
    }

    fun onStopRequested(): Boolean = synchronized(lock) {
        stoppedGeneration = generation
        if (runningInstance != null || pendingStartGenerations.isEmpty()) {
            runningInstance = null
            stopRequestedBeforeStart = false
            pendingStartGenerations.clear()
            true
        } else {
            stopRequestedBeforeStart = true
            false
        }
    }

    fun onRetired(instance: ConnectionService) {
        synchronized(lock) {
            if (runningInstance === instance) {
                runningInstance = null
            }
        }
    }

    fun onInstanceTerminated(instance: ConnectionService) {
        synchronized(lock) {
            if (runningInstance === instance) {
                runningInstance = null
                pendingStartGenerations.clear()
                stopRequestedBeforeStart = false
            }
        }
    }

    private fun removePendingStartLocked(startGeneration: Long) {
        if (startGeneration != NO_START_GENERATION) {
            pendingStartGenerations.remove(startGeneration)
        } else if (pendingStartGenerations.isNotEmpty()) {
            val iterator = pendingStartGenerations.iterator()
            iterator.next()
            iterator.remove()
        }
    }
}
