package one.meshcore.android

import android.content.Intent
import one.meshcore.connection.CONNECTION_LINK_DEFAULT_WIFI_PORT
import one.meshcore.connection.WifiAddressValidator
import one.meshcore.navigation.LaunchRoute

internal const val EXTRA_WIFI_CONNECT = "one.meshcore.android.WIFI_CONNECT"
internal const val EXTRA_LAUNCH_ROUTE = "one.meshcore.android.LAUNCH_ROUTE"

internal data class WiFiLaunchTarget(val host: String, val port: Int)

internal data class DebugLaunchArgs(val wifiTarget: WiFiLaunchTarget?, val route: LaunchRoute?)

internal fun parseWiFiLaunchTarget(raw: String?): WiFiLaunchTarget? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val colonIndex = trimmed.lastIndexOf(':')
    if (colonIndex >= 0) {
        val host = trimmed.substring(0, colonIndex).trim()
        val portString = trimmed.substring(colonIndex + 1).trim()
        if (!WifiAddressValidator.isValidHost(host) || !WifiAddressValidator.isValidPort(portString)) {
            return null
        }
        val port = portString.toIntOrNull() ?: return null
        return WiFiLaunchTarget(host = host, port = port)
    }
    if (!WifiAddressValidator.isValidHost(trimmed)) return null
    return WiFiLaunchTarget(host = trimmed, port = CONNECTION_LINK_DEFAULT_WIFI_PORT)
}

internal fun extractDebugWiFiLaunchTarget(intent: Intent?, isDebuggable: Boolean): WiFiLaunchTarget? {
    if (!isDebuggable) return null
    return parseWiFiLaunchTarget(intent?.getStringExtra(EXTRA_WIFI_CONNECT))
}

internal fun extractDebugLaunchRoute(intent: Intent?, isDebuggable: Boolean): LaunchRoute? {
    if (!isDebuggable) return null
    return LaunchRoute.parse(intent?.getStringExtra(EXTRA_LAUNCH_ROUTE))
}

internal fun extractDebugLaunchArgs(
    intent: Intent?,
    isDebuggable: Boolean,
    launchedFromHistory: Boolean = false,
): DebugLaunchArgs? {
    if (launchedFromHistory || !isDebuggable) return null
    val wifiTarget = extractDebugWiFiLaunchTarget(intent, isDebuggable = true)
    val route = extractDebugLaunchRoute(intent, isDebuggable = true)
    return if (wifiTarget != null || route != null) DebugLaunchArgs(wifiTarget, route) else null
}
