package one.meshcore.transport.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import one.meshcore.transport.TcpConnectBinding
import one.meshcore.transport.TcpSocketNetworkBinder
import one.meshcore.urlsafety.IpAddressClassifier
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.Socket

// Binds local/LAN TCP sockets to Wi-Fi so offline radio APs work while cellular is default.
// Never calls bindProcessToNetwork so public traffic keeps default routing.
class AndroidWifiSocketBinder(context: Context) :
    TcpSocketNetworkBinder,
    Closeable {
    private val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val networksLock = Any()
    private val wifiNetworks = LinkedHashSet<Network>()
    private val boundNetworkLostListeners = LinkedHashMap<Network, MutableSet<() -> Unit>>()
    private val availabilityListeners = LinkedHashSet<WifiAvailabilityListener>()
    private var callbackRegistered = false

    private class WifiAvailabilityListener(val onAvailable: () -> Unit, val onLost: () -> Unit)

    internal val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (connectivity?.let { isVpn(it, network) } == true) return
            val availableCallbacks = synchronized(networksLock) {
                wifiNetworks.add(network)
                availabilityListeners.map { it.onAvailable }
            }
            availableCallbacks.forEach { callback -> runCatching { callback() } }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val isNonVpnWifi = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            var availableCallbacks: List<() -> Unit> = emptyList()
            var lostCallbacks: List<() -> Unit> = emptyList()
            var availabilityLostCallbacks: List<() -> Unit> = emptyList()
            synchronized(networksLock) {
                if (isNonVpnWifi) {
                    if (wifiNetworks.add(network)) {
                        availableCallbacks = availabilityListeners.map { it.onAvailable }
                    }
                } else {
                    val removed = wifiNetworks.remove(network)
                    lostCallbacks = boundNetworkLostListeners.remove(network)?.toList().orEmpty()
                    if (removed) {
                        availabilityLostCallbacks = availabilityListeners.map { it.onLost }
                    }
                }
            }
            availableCallbacks.forEach { callback -> runCatching { callback() } }
            lostCallbacks.forEach { callback -> runCatching { callback() } }
            availabilityLostCallbacks.forEach { callback -> runCatching { callback() } }
        }

        override fun onLost(network: Network) {
            val (lostCallbacks, availabilityLostCallbacks) = synchronized(networksLock) {
                val removed = wifiNetworks.remove(network)
                val bound = boundNetworkLostListeners.remove(network)?.toList().orEmpty()
                val availability = if (removed) availabilityListeners.map { it.onLost } else emptyList()
                bound to availability
            }
            lostCallbacks.forEach { callback -> runCatching { callback() } }
            availabilityLostCallbacks.forEach { callback -> runCatching { callback() } }
        }
    }

    init {
        connectivity?.let { manager ->
            manager.activeNetwork?.takeIf { isWifi(manager, it) }?.let { activeWifi ->
                synchronized(networksLock) {
                    wifiNetworks.add(activeWifi)
                }
            }
            // Omit NET_CAPABILITY_INTERNET so captive or offline radio Wi-Fi APs are still delivered.
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            runCatching {
                manager.registerNetworkCallback(request, wifiCallback)
                callbackRegistered = true
            }.onFailure { error ->
                Log.w(TAG, "Failed to register Wi-Fi network callback", error)
            }
        }
    }

    override fun openBinding(host: String): TcpConnectBinding {
        if (isLoopbackHost(host)) return LoopbackBinding
        val snapshot = findWifiNetwork(host)
        val localHost = isLocalOrLanHost(host)
        val numericLiteral = isIpLiteral(host)
        val allowDefaultRouteLan = isVpnOrEthernetActive()
        return object : TcpConnectBinding {
            @Volatile
            private var boundNetwork: Network? = null

            override fun resolveAll(): Array<InetAddress>? {
                if (snapshot == null) {
                    return if (localHost && !numericLiteral && !allowDefaultRouteLan) emptyArray() else null
                }
                val resolved = runCatching { snapshot.getAllByName(host) }
                    .onFailure { error ->
                        Log.w(TAG, "Failed to resolve $host on Wi-Fi network", error)
                    }
                    .getOrNull()
                if (resolved != null && resolved.isNotEmpty()) return resolved
                return if (localHost && !numericLiteral && !allowDefaultRouteLan) emptyArray() else null
            }

            override fun bindSocket(socket: Socket) {
                val primary = snapshot ?: findWifiNetwork(host)
                if (primary == null) {
                    if (localHost && !numericLiteral && !isVpnOrEthernetActive()) {
                        throw IOException("No active Wi-Fi network available to bind local host $host")
                    }
                    return
                }
                val boundPrimary = runCatching { primary.bindSocket(socket) }
                if (boundPrimary.isSuccess) {
                    recordBoundNetwork(primary)
                    return
                }
                val fresh = findWifiNetwork(host)?.takeIf { it != primary }
                if (fresh != null && runCatching { fresh.bindSocket(socket) }.isSuccess) {
                    recordBoundNetwork(fresh)
                    return
                }
                val failure = boundPrimary.exceptionOrNull()
                Log.w(TAG, "Failed to bind TCP socket to Wi-Fi network for $host", failure)
                if (localHost) {
                    throw IOException("Failed to bind TCP socket to Wi-Fi network for $host", failure)
                }
            }

            override fun observeBoundNetworkLost(onLost: () -> Unit): AutoCloseable {
                val target = boundNetwork ?: return AutoCloseable {}
                return registerNetworkLostListener(target, onLost)
            }

            private fun recordBoundNetwork(network: Network) {
                boundNetwork = network
                val manager = connectivity
                if (manager != null && isWifi(manager, network)) {
                    synchronized(networksLock) { wifiNetworks.add(network) }
                }
            }
        }
    }

    fun observeWifiAvailability(onAvailable: () -> Unit, onLost: () -> Unit = {}): AutoCloseable {
        val listener = WifiAvailabilityListener(onAvailable = onAvailable, onLost = onLost)
        synchronized(networksLock) {
            availabilityListeners.add(listener)
        }
        return AutoCloseable {
            synchronized(networksLock) {
                availabilityListeners.remove(listener)
            }
        }
    }

    override fun close() {
        val manager = connectivity ?: return
        if (!callbackRegistered) return
        callbackRegistered = false
        runCatching { manager.unregisterNetworkCallback(wifiCallback) }
        synchronized(networksLock) {
            wifiNetworks.clear()
            boundNetworkLostListeners.clear()
            availabilityListeners.clear()
        }
    }

    private fun registerNetworkLostListener(network: Network, onLost: () -> Unit): AutoCloseable {
        val alreadyLost = synchronized(networksLock) {
            if (network !in wifiNetworks) {
                true
            } else {
                boundNetworkLostListeners.getOrPut(network) { LinkedHashSet() }.add(onLost)
                false
            }
        }
        if (alreadyLost) {
            runCatching { onLost() }
            return AutoCloseable {}
        }
        return AutoCloseable {
            synchronized(networksLock) {
                val listeners = boundNetworkLostListeners[network] ?: return@synchronized
                listeners.remove(onLost)
                if (listeners.isEmpty()) boundNetworkLostListeners.remove(network)
            }
        }
    }

    internal fun findWifiNetwork(host: String): Network? {
        val manager = connectivity ?: return null
        val active = manager.activeNetwork
        val localHost = isLocalOrLanHost(host)
        return when {
            active != null && isVpn(manager, active) -> if (localHost) latestWifiNetwork(manager) else null
            active != null && isWifi(manager, active) -> active
            active != null && isEthernet(manager, active) -> null
            !localHost -> null
            else -> latestWifiNetwork(manager)
        }
    }

    private fun latestWifiNetwork(manager: ConnectivityManager): Network? = synchronized(networksLock) {
        wifiNetworks.toList().asReversed().firstOrNull { isWifi(manager, it) }
    }

    private fun isVpnOrEthernetActive(): Boolean {
        val manager = connectivity ?: return false
        val active = manager.activeNetwork ?: return false
        return isVpn(manager, active) || isEthernet(manager, active)
    }

    private fun isVpn(manager: ConnectivityManager, network: Network): Boolean =
        manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

    private fun isEthernet(manager: ConnectivityManager, network: Network): Boolean =
        manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true

    internal fun isLocalOrLanHost(host: String): Boolean {
        val trimmed = host.trim().removeSurrounding("[", "]")
        if (trimmed.isEmpty()) return false
        val withoutZone = trimmed.substringBefore('%')
        return IpAddressClassifier.isPrivateOrReserved(withoutZone) ||
            trimmed.equals("localhost", ignoreCase = true) ||
            trimmed.endsWith(".local", ignoreCase = true) ||
            trimmed.endsWith(".lan", ignoreCase = true) ||
            ('.' !in trimmed && ':' !in trimmed)
    }

    internal fun isIpLiteral(host: String): Boolean {
        val unbracketed = host.trim().removeSurrounding("[", "]").substringBefore('%')
        if (unbracketed.isEmpty()) return false
        return IpAddressClassifier.isIpLiteral(unbracketed)
    }

    internal fun isLoopbackHost(host: String): Boolean {
        val unbracketed = host.trim().removeSurrounding("[", "]").substringBefore('%')
        if (unbracketed.equals("localhost", ignoreCase = true)) return true
        if (!isIpLiteral(unbracketed)) return false
        return unbracketed.startsWith(LOOPBACK_V4_PREFIX) ||
            unbracketed == LOOPBACK_V6_SHORT ||
            unbracketed.equals(LOOPBACK_V6_FULL, ignoreCase = true) ||
            unbracketed.startsWith(LOOPBACK_V6_MAPPED_PREFIX, ignoreCase = true)
    }

    private fun isWifi(manager: ConnectivityManager, network: Network): Boolean {
        val caps = manager.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private object LoopbackBinding : TcpConnectBinding {
        override fun resolveAll(): Array<InetAddress>? = null

        override fun bindSocket(socket: Socket) = Unit
    }

    private companion object {
        const val TAG = "AndroidWifiSocketBinder"
        const val LOOPBACK_V4_PREFIX = "127."
        const val LOOPBACK_V6_SHORT = "::1"
        const val LOOPBACK_V6_FULL = "0:0:0:0:0:0:0:1"
        const val LOOPBACK_V6_MAPPED_PREFIX = "::ffff:127."
    }
}
