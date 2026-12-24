package one.meshcore.android

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.lastConnectedDeviceId
import one.meshcore.connection.lastConnectedDeviceName
import java.lang.ref.WeakReference
import one.meshcore.core.resources.R as CoreR
class RadioTileService : TileService() {
    private val lazyScope = lazy {
        val mainDispatcher = (application as? MeshCoreApplication)?.appGraph?.mainDispatcher
            ?: Dispatchers.Main.immediate
        CoroutineScope(SupervisorJob() + mainDispatcher)
    }
    private val scope: CoroutineScope by lazyScope
    private var listeningJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        listeningJob?.cancel()
        val app = application as? MeshCoreApplication
        listeningJob = scope.launch {
            val stateFlow = app?.appGraph?.appSessionCoordinator?.connectionState
            if (stateFlow != null) {
                stateFlow.collect { refreshTile(it) }
            } else {
                refreshTile(null)
            }
        }
    }

    override fun onStopListening() {
        listeningJob?.cancel()
        listeningJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { performClickAction() }
        } else {
            performClickAction()
        }
    }

    private fun performClickAction() {
        val app = application as? MeshCoreApplication ?: return
        val appGraph = app.appGraph
        val action = radioTileClickAction(appGraph.appSessionCoordinator.connectionState.value)
        if (action == RadioTileClickAction.OpenApp) {
            runCatching { collapseToApp() }
            requestRefresh(appGraph.appContext)
            return
        }
        // Run action on process-lifetime appScope so closing the Quick Settings shade cannot cancel
        // reconnect/disconnect mid-flight; hold only a WeakReference to the TileService.
        val tileRef = WeakReference(this)
        appGraph.appScope.launch {
            withPartialWakeLock(appGraph.appContext, TILE_WAKE_LOCK_TAG, TILE_WAKE_LOCK_TIMEOUT_MS) {
                try {
                    when (action) {
                        RadioTileClickAction.Disconnect -> appGraph.appSessionCoordinator.disconnect()
                        RadioTileClickAction.Reconnect -> performTileReconnect(appGraph, tileRef)
                        RadioTileClickAction.OpenApp -> Unit
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                    appGraph.appLoggers.connectionLogger.warning(
                        "Quick Settings tile action failed: ${error::class.simpleName}",
                    )
                } finally {
                    requestRefresh(appGraph.appContext)
                }
            }
        }
    }

    override fun onDestroy() {
        if (lazyScope.isInitialized()) {
            scope.cancel()
        }
        super.onDestroy()
    }

    private suspend fun refreshTile(state: RadioConnectionState?) {
        val label = getString(CoreR.string.android_radio_tile_label)
        val subtitle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val status = when (state) {
                is RadioConnectionState.Ready -> getString(CoreR.string.localizable_common_status_ready)
                is RadioConnectionState.Syncing -> getString(CoreR.string.localizable_common_status_syncing)
                is RadioConnectionState.Connecting -> getString(CoreR.string.localizable_common_status_connecting)
                is RadioConnectionState.Disconnected,
                is RadioConnectionState.BondLost,
                null,
                -> getString(CoreR.string.localizable_common_status_disconnected)
            }
            val app = application as? MeshCoreApplication
            val deviceName = if (state?.isReady == true) {
                app?.appGraph?.preferencesStore?.lastConnectedDeviceName()?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            deviceName ?: status
        } else {
            null
        }
        val tile = qsTile ?: return
        tile.state = if (state != null && radioTileIsActive(state)) {
            Tile.STATE_ACTIVE
        } else {
            Tile.STATE_INACTIVE
        }
        tile.label = label
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitle
        }
        runCatching { tile.updateTile() }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    internal fun collapseToApp(): Boolean = runCatching {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this,
                OPEN_APP_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pending)
        } else {
            startActivityAndCollapse(intent)
        }
        true
    }.getOrDefault(false)

    companion object {
        private const val OPEN_APP_REQUEST_CODE = 0
        private const val TILE_WAKE_LOCK_TIMEOUT_MS = 15_000L
        private const val TILE_WAKE_LOCK_TAG = "meshcore:qs-tile"

        private suspend fun performTileReconnect(
            appGraph: one.meshcore.android.di.AndroidAppGraph,
            tileRef: WeakReference<RadioTileService>,
        ) {
            if (appGraph.preferencesStore.lastConnectedDeviceId() == null) {
                withContext(appGraph.mainDispatcher) { tileRef.get()?.collapseToApp() }
                return
            }
            val started = ConnectionService.start(appGraph.appContext)
            if (!started) {
                val collapsed = withContext(appGraph.mainDispatcher) {
                    tileRef.get()?.collapseToApp() == true
                }
                if (!collapsed) {
                    postReconnectPromptNotification(appGraph.appContext)
                }
                return
            }
            try {
                appGraph.appLifecycleController.activateHeadless().await()
                appGraph.appSessionCoordinator.reconnectLastDevice()
            } finally {
                if (!appGraph.radioTransport.shouldMaintainConnectionService) {
                    ConnectionService.stop(appGraph.appContext)
                }
            }
        }

        fun requestRefresh(context: Context) {
            requestListeningState(context, ComponentName(context, RadioTileService::class.java))
        }
    }
}
