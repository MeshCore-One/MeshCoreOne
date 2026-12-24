package one.meshcore.android

import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.normalizeBleHandle
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

@RequiresApi(Build.VERSION_CODES.S)
class RadioPresenceService : CompanionDeviceService() {
    private val appGraph get() = (application as MeshCoreApplication).appGraph
    private val eventLock = Any()
    private val lastDispatchedAtByKey = mutableMapOf<String, Long>()

    @Deprecated("Deprecated in Java")
    override fun onDeviceAppeared(address: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        val normalized = normalizeBleHandle(address)
        dispatchPresenceAppeared(dedupeKey = "legacy:$normalized", handle = normalized.takeIf(String::isNotEmpty))
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    @Deprecated("Deprecated in Java")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) return
        val address = associationInfo.deviceMacAddress
            ?.toString()
            ?.let(::normalizeBleHandle)
            ?.takeIf(String::isNotEmpty)
        dispatchPresenceAppeared(dedupeKey = "assoc:${associationInfo.id}", handle = address)
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        val appeared = event.event == DevicePresenceEvent.EVENT_BLE_APPEARED ||
            event.event == DevicePresenceEvent.EVENT_BT_CONNECTED
        if (!appeared) return
        val cdm = getSystemService(Context.COMPANION_DEVICE_SERVICE) as? CompanionDeviceManager
        val address = cdm?.myAssociations
            ?.firstOrNull { it.id == event.associationId }
            ?.deviceMacAddress
            ?.toString()
            ?.let(::normalizeBleHandle)
            ?.takeIf(String::isNotEmpty)
        dispatchPresenceAppeared(dedupeKey = "assoc:${event.associationId}", handle = address)
    }

    private fun dispatchPresenceAppeared(dedupeKey: String, handle: String?) {
        val nowMs = SystemClock.elapsedRealtime()
        val shouldDispatch = synchronized(eventLock) {
            val previous = lastDispatchedAtByKey[dedupeKey]
            if (previous != null && nowMs - previous < PRESENCE_DEDUPE_WINDOW_MS) {
                false
            } else {
                lastDispatchedAtByKey[dedupeKey] = nowMs
                true
            }
        }
        if (shouldDispatch) {
            appGraph.hostTransportCapabilities.wakeLockGuard?.acquireLease(
                PRESENCE_WAKE_LOCK_TAG,
                PRESENCE_WAKE_LOCK_LEASE,
            )
            appGraph.appSessionCoordinator.onCompanionDeviceAppeared(handle)
        }
    }

    private companion object {
        const val PRESENCE_DEDUPE_WINDOW_MS = 2_000L
        const val PRESENCE_WAKE_LOCK_TAG = "meshcore:cdm-presence"
        val PRESENCE_WAKE_LOCK_LEASE = 10.seconds
    }
}

enum class RadioTileClickAction {
    Disconnect,
    Reconnect,
    OpenApp,
}

fun radioTileClickAction(state: RadioConnectionState): RadioTileClickAction = when (state) {
    is RadioConnectionState.Ready -> RadioTileClickAction.Disconnect
    is RadioConnectionState.Disconnected,
    is RadioConnectionState.BondLost,
    -> RadioTileClickAction.Reconnect
    is RadioConnectionState.Connecting,
    is RadioConnectionState.Syncing,
    -> RadioTileClickAction.OpenApp
}

fun radioTileIsActive(state: RadioConnectionState): Boolean = state.isReady

internal class SupersedingTaskLauncher(private val scope: CoroutineScope) {
    private val activeJob = AtomicReference<Job?>()

    fun launch(block: suspend () -> Unit) {
        val next = scope.launch(start = CoroutineStart.LAZY) { block() }
        activeJob.getAndSet(next)?.cancel()
        next.start()
    }
}
