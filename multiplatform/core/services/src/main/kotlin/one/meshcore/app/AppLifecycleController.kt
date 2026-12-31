package one.meshcore.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// First activation shares one Deferred across foreground and headless callers.
// onForegroundChanged fires synchronously before suspending hooks so racers see the new state.
class AppLifecycleController(
    private val scope: CoroutineScope,
    private val onActivate: suspend () -> AutoReconnectDecision,
    private val onForeground: suspend () -> Unit,
    private val onBackground: () -> Unit,
    private val onReady: () -> Unit = {},
    private val onForegroundChanged: (Boolean) -> Unit = {},
) {
    private val activationLock = ReentrantLock()

    @kotlin.concurrent.Volatile
    private var activation: Deferred<AutoReconnectDecision>? = null
    private var foregroundGeneration = 0L

    @kotlin.concurrent.Volatile
    private var isForeground = false

    val isInForeground: Boolean
        get() = isForeground

    val hasCompletedActivation: Boolean
        get() = activation?.isCompleted == true

    fun activateHeadless(): Deferred<AutoReconnectDecision> = ensureActivated()

    fun onEnterForeground() {
        val generation = activationLock.withLock {
            isForeground = true
            ++foregroundGeneration
        }
        onForegroundChanged(true)
        val readiness = ensureActivated()
        scope.launch {
            readiness.await()
            val stillLive = activationLock.withLock { isForeground && generation == foregroundGeneration }
            if (!stillLive) return@launch
            onForeground()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun ensureActivated(): Deferred<AutoReconnectDecision> {
        var created: Deferred<AutoReconnectDecision>? = null
        val deferred = activationLock.withLock {
            activation?.let { return@withLock it }
            lateinit var newDeferred: Deferred<AutoReconnectDecision>
            newDeferred = scope.async(start = CoroutineStart.LAZY) {
                try {
                    val decision = onActivate()
                    onReady()
                    decision
                } catch (error: Throwable) {
                    activationLock.withLock {
                        if (activation === newDeferred) activation = null
                    }
                    throw error
                }
            }
            activation = newDeferred
            created = newDeferred
            newDeferred
        }
        created?.start()
        return deferred
    }

    fun onEnterBackground() {
        activationLock.withLock {
            isForeground = false
            foregroundGeneration++
        }
        onForegroundChanged(false)
        onBackground()
    }
}

enum class AutoReconnectDecision {
    SKIP_USER_DISCONNECTED,

    // The connect/pair sheet owns the radio; last-radio activate must not start GATT.
    SKIP_PAIRING_IN_PROGRESS,

    NOTHING_TO_RECONNECT,

    RECONNECT_WIFI,

    RECONNECT_BLE,

    RECONNECT_SIMULATOR,
}
