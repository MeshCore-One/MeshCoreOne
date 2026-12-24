package one.meshcore.android

import android.content.Context
import android.content.pm.PackageInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.map.NetworkOfflineState
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.milliseconds

class NetworkAvailabilityMonitor(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val state = NetworkOfflineState(initialHasInternet = readActiveHasInternet())
    val offline: StateFlow<Boolean> = state.isOffline

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            report(network)
        }

        override fun onLost(network: Network) {
            state.onRouteLost(readActiveHasInternet())
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            state.onReportedInternet(hasValidatedInternet(networkCapabilities))
        }
    }

    fun start() {
        try {
            connectivity?.registerDefaultNetworkCallback(callback)
        } catch (_: SecurityException) {
        } catch (_: RuntimeException) {
        }
        state.onStartupProbe(readActiveHasInternet())
    }

    fun close() {
        try {
            connectivity?.unregisterNetworkCallback(callback)
        } catch (_: IllegalArgumentException) {
        }
    }

    private fun report(network: Network) {
        val caps = connectivity?.getNetworkCapabilities(network) ?: return
        state.onReportedInternet(hasValidatedInternet(caps))
    }

    private fun readActiveHasInternet(): Boolean? {
        val network = connectivity?.activeNetwork ?: return null
        val caps = connectivity.getNetworkCapabilities(network) ?: return null
        return hasValidatedInternet(caps)
    }

    private fun hasValidatedInternet(caps: NetworkCapabilities): Boolean =
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}

internal class NodeConfigDocumentPickWaiter<T> {
    private val lock = Any()
    private var reservation: CompletableDeferred<T?>? = null

    suspend fun pick(launch: () -> Unit): T? {
        currentCoroutineContext().ensureActive()
        val request = CompletableDeferred<T?>()
        synchronized(lock) {
            check(reservation == null)
            reservation = request
        }
        var launched = false
        try {
            launch()
            launched = true
            return request.await()
        } finally {
            if (!launched) {
                synchronized(lock) {
                    if (reservation === request) reservation = null
                }
            }
            request.cancel()
        }
    }

    fun offer(value: T?): Boolean {
        val request = synchronized(lock) {
            reservation.also { reservation = null }
        } ?: return false
        request.complete(value)
        return true
    }
}

internal class NotificationPublication(
    private val scope: CoroutineScope,
    private val reportFailure: (Throwable) -> Unit,
    private val dispatchContext: CoroutineContext = EmptyCoroutineContext,
) {
    suspend fun submit(operation: suspend () -> Unit) {
        val publication = scope.async(context = dispatchContext, start = CoroutineStart.DEFAULT) { operation() }
        publication.invokeOnCompletion { failure ->
            if (failure != null && failure !is CancellationException) reportFailure(failure)
        }
        withTimeoutOrNull(CALLER_WAIT_MS) { publication.await() }
    }

    private companion object {
        const val CALLER_WAIT_MS = 1_000L
    }
}

internal fun PackageInfo.appBuildNumber(): String = longVersionCode.toString()

internal fun PackageInfo.appVersionNameOrMissing(): String = versionName ?: MISSING_APP_VERSION_NAME

private const val MISSING_APP_VERSION_NAME = "0.0.0"

internal suspend fun <T> withPartialWakeLock(
    context: Context,
    tag: String,
    timeoutMs: Long,
    block: suspend () -> T,
): T {
    val guard = (context.applicationContext as? MeshCoreApplication)
        ?.appGraph
        ?.hostTransportCapabilities
        ?.wakeLockGuard
        ?: AndroidWakeLockGuard(context)
    return guard.withWakeLock(tag, timeoutMs.milliseconds, block)
}
