package one.meshcore.android

import android.content.Intent
import one.meshcore.connection.CONNECTION_LINK_DEFAULT_WIFI_PORT
import one.meshcore.model.ContactType
import one.meshcore.navigation.LaunchRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WiFiLaunchConnectTest {
    @Test
    fun parseWiFiLaunchTargetHandlesExplicitAndDefaultPorts() {
        assertEquals(
            WiFiLaunchTarget(host = "127.0.0.1", port = 64610),
            parseWiFiLaunchTarget("127.0.0.1:64610"),
        )
        assertEquals(
            WiFiLaunchTarget(host = "radio.local", port = CONNECTION_LINK_DEFAULT_WIFI_PORT),
            parseWiFiLaunchTarget("  radio.local  "),
        )
        assertEquals(
            WiFiLaunchTarget(host = "127.0.0.1", port = 5001),
            parseWiFiLaunchTarget(" 127.0.0.1 : 5001 "),
        )
    }

    @Test
    fun parseWiFiLaunchTargetRejectsMalformedInputs() {
        assertNull(parseWiFiLaunchTarget(null))
        assertNull(parseWiFiLaunchTarget(""))
        assertNull(parseWiFiLaunchTarget("   "))
        assertNull(parseWiFiLaunchTarget("127.0.0.1:0"))
        assertNull(parseWiFiLaunchTarget("127.0.0.1:99999"))
        assertNull(parseWiFiLaunchTarget("127.0.0.1:abc"))
        assertNull(parseWiFiLaunchTarget(":5000"))
        assertNull(parseWiFiLaunchTarget("999.999.999.999:5000"))
    }

    @Test
    fun extractDebugWiFiLaunchTargetRequiresDebuggableBuild() {
        val intent = Intent().putExtra(EXTRA_WIFI_CONNECT, "127.0.0.1:64610")
        assertNull(extractDebugWiFiLaunchTarget(intent, isDebuggable = false))
        assertEquals(
            WiFiLaunchTarget(host = "127.0.0.1", port = 64610),
            extractDebugWiFiLaunchTarget(intent, isDebuggable = true),
        )
        assertNull(extractDebugWiFiLaunchTarget(null, isDebuggable = true))
    }

    @Test
    fun extractDebugLaunchRouteRequiresDebuggableBuild() {
        val intent = Intent().putExtra(EXTRA_LAUNCH_ROUTE, "repeater-admin/Hercules")
        assertNull(extractDebugLaunchRoute(intent, isDebuggable = false))
        assertEquals(
            LaunchRoute.Contact(
                query = "Hercules",
                typeFilter = ContactType.REPEATER,
                action = LaunchRoute.ContactAction.ADMIN,
            ),
            extractDebugLaunchRoute(intent, isDebuggable = true),
        )
        assertNull(extractDebugLaunchRoute(Intent().putExtra(EXTRA_LAUNCH_ROUTE, "invalid"), isDebuggable = true))
        assertNull(extractDebugLaunchRoute(null, isDebuggable = true))
    }
}
