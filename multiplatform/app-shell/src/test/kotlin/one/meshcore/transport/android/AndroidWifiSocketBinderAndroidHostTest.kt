package one.meshcore.transport.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.IOException
import java.net.Socket
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidWifiSocketBinderAndroidHostTest {
    @Test
    fun classifiesLocalAndLanHosts() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val binder = AndroidWifiSocketBinder(context)
        try {
            assertTrue(binder.isLocalOrLanHost("192.168.4.1"))
            assertTrue(binder.isLocalOrLanHost("10.0.0.5"))
            assertTrue(binder.isLocalOrLanHost("[fe80::1%wlan0]"))
            assertTrue(binder.isLocalOrLanHost("meshcore.local"))
            assertTrue(binder.isLocalOrLanHost("repeater.lan"))
            assertTrue(binder.isLocalOrLanHost("meshcore-ap"))
            assertTrue(binder.isLocalOrLanHost("localhost"))
            assertFalse(binder.isLocalOrLanHost("example.com"))
            assertFalse(binder.isLocalOrLanHost("8.8.8.8"))
            assertFalse(binder.isLocalOrLanHost(""))
            assertTrue(binder.isIpLiteral("8.8.8.8"))
            assertTrue(binder.isIpLiteral("192.168.4.1"))
            assertTrue(binder.isIpLiteral("[fe80::1%wlan0]"))
            assertFalse(binder.isIpLiteral("example.com"))
            assertFalse(binder.isIpLiteral("radio.local"))
        } finally {
            binder.close()
        }
    }

    @Test
    fun tracksWifiNetworkCallbackAndRefusesCellularDnsFallbackForLanHostnames() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadowConnectivity = Shadows.shadowOf(connectivity)
        val cellularNetwork = ShadowNetwork.newInstance(10)
        val cellularCaps = ShadowNetworkCapabilities.newInstance().apply {
            Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        }
        shadowConnectivity.setNetworkCapabilities(cellularNetwork, cellularCaps)
        shadowConnectivity.setDefaultNetworkActive(true)

        val binder = AndroidWifiSocketBinder(context)
        try {
            val offlineResolve = binder.openBinding("meshcore-ap").resolveAll()
            assertEquals(0, offlineResolve?.size)
            assertNull(binder.openBinding("192.168.4.1").resolveAll())

            val wifiNetwork = ShadowNetwork.newInstance(20)
            val wifiCaps = ShadowNetworkCapabilities.newInstance().apply {
                Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            }
            shadowConnectivity.setNetworkCapabilities(wifiNetwork, wifiCaps)

            binder.wifiCallback.onAvailable(wifiNetwork)
            assertNull(binder.openBinding("example.com").resolveAll())
            binder.openBinding("192.168.4.1").bindSocket(Socket())

            binder.wifiCallback.onLost(wifiNetwork)
            assertEquals(0, binder.openBinding("radio.local").resolveAll()?.size)
        } finally {
            binder.close()
        }
    }

    @Test
    fun prunesNonWifiCapabilitiesAndPropagatesBindFailureForLocalHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadowConnectivity = Shadows.shadowOf(connectivity)
        val binder = AndroidWifiSocketBinder(context)
        try {
            assertFailsWith<IOException> {
                binder.openBinding("radio.local").bindSocket(Socket())
            }

            val flakyWifi = ShadowNetwork.newInstance(30)
            val wifiCaps = ShadowNetworkCapabilities.newInstance().apply {
                Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            }
            shadowConnectivity.setNetworkCapabilities(flakyWifi, wifiCaps)
            binder.wifiCallback.onAvailable(flakyWifi)
            binder.openBinding("192.168.4.1").bindSocket(Socket())

            val cellCaps = ShadowNetworkCapabilities.newInstance().apply {
                Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            }
            shadowConnectivity.setNetworkCapabilities(flakyWifi, cellCaps)
            binder.wifiCallback.onCapabilitiesChanged(flakyWifi, cellCaps)
            assertEquals(0, binder.openBinding("radio.local").resolveAll()?.size)
            assertFailsWith<IOException> {
                binder.openBinding("radio.local").bindSocket(Socket())
            }
        } finally {
            binder.close()
        }
    }

    @Test
    fun localIpAndLoopbackHostsWorkWithoutAndWithWifiWhileLanHostnamesRequireWifi() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadowConnectivity = Shadows.shadowOf(connectivity)
        val binder = AndroidWifiSocketBinder(context)
        try {
            listOf("127.0.0.1", "localhost", "[::1]").forEach { loopback ->
                assertTrue(binder.isLoopbackHost(loopback))
                val binding = binder.openBinding(loopback)
                assertNull(binding.resolveAll())
                binding.bindSocket(Socket())
            }

            listOf("10.0.2.2", "192.168.4.1", "[fe80::1%wlan0]", "[fd00::1]").forEach { ip ->
                assertFalse(binder.isLoopbackHost(ip))
                val binding = binder.openBinding(ip)
                assertNull(binding.resolveAll())
                binding.bindSocket(Socket())
            }

            assertEquals(0, binder.openBinding("meshcore.local").resolveAll()?.size)
            assertFailsWith<IOException> {
                binder.openBinding("meshcore.local").bindSocket(Socket())
            }

            val wifiNetwork = ShadowNetwork.newInstance(40)
            val wifiCaps = ShadowNetworkCapabilities.newInstance().apply {
                Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            }
            shadowConnectivity.setNetworkCapabilities(wifiNetwork, wifiCaps)
            binder.wifiCallback.onAvailable(wifiNetwork)

            listOf("127.0.0.1", "localhost", "[::1]").forEach { loopback ->
                val binding = binder.openBinding(loopback)
                assertNull(binding.resolveAll())
                binding.bindSocket(Socket())
            }

            listOf("10.0.2.2", "192.168.4.1", "[fe80::1%wlan0]", "[fd00::1]").forEach { ip ->
                binder.openBinding(ip).bindSocket(Socket())
            }
            binder.openBinding("meshcore.local").bindSocket(Socket())
        } finally {
            binder.close()
        }
    }

    @Test
    fun activeVpnBindsLocalRadioHostsToWifiWhileKeepingPublicHostsOnVpn() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadowConnectivity = Shadows.shadowOf(connectivity)
        val active = checkNotNull(connectivity.activeNetwork)

        val wifiNetwork = ShadowNetwork.newInstance(50)
        val wifiCaps = ShadowNetworkCapabilities.newInstance().apply {
            Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        }
        shadowConnectivity.setNetworkCapabilities(wifiNetwork, wifiCaps)

        val vpnCaps = ShadowNetworkCapabilities.newInstance().apply {
            Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        }
        shadowConnectivity.setNetworkCapabilities(active, vpnCaps)
        shadowConnectivity.setDefaultNetworkActive(true)

        val binder = AndroidWifiSocketBinder(context)
        try {
            binder.wifiCallback.onAvailable(wifiNetwork)
            assertEquals(wifiNetwork, binder.findWifiNetwork("192.168.4.1"))
            assertEquals(wifiNetwork, binder.findWifiNetwork("radio.local"))
            assertEquals(wifiNetwork, binder.findWifiNetwork("[fe80::1%wlan0]"))
            assertNull(binder.findWifiNetwork("example.com"))
            assertNull(binder.findWifiNetwork("8.8.8.8"))
            binder.openBinding("192.168.4.1").bindSocket(Socket())
            binder.openBinding("radio.local").bindSocket(Socket())

            val cellCaps = ShadowNetworkCapabilities.newInstance().apply {
                Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            }
            shadowConnectivity.setNetworkCapabilities(active, cellCaps)
            binder.wifiCallback.onLost(wifiNetwork)

            val vpnCandidate = ShadowNetwork.newInstance(51)
            shadowConnectivity.setNetworkCapabilities(vpnCandidate, vpnCaps)
            binder.wifiCallback.onAvailable(vpnCandidate)
            assertEquals(0, binder.openBinding("radio.local").resolveAll()?.size)
            assertFailsWith<IOException> {
                binder.openBinding("radio.local").bindSocket(Socket())
            }
        } finally {
            binder.close()
        }
    }

    @Test
    fun activeEthernetAllowsDefaultRouteLanResolutionWhileCellularOnlyBlocksLocal() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadowConnectivity = Shadows.shadowOf(connectivity)
        val active = checkNotNull(connectivity.activeNetwork)
        val ethernetCaps = ShadowNetworkCapabilities.newInstance().apply {
            Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
        }
        shadowConnectivity.setNetworkCapabilities(active, ethernetCaps)
        shadowConnectivity.setDefaultNetworkActive(true)

        val binder = AndroidWifiSocketBinder(context)
        try {
            assertNull(binder.openBinding("meshcore.local").resolveAll())
            binder.openBinding("meshcore.local").bindSocket(Socket())

            val cellCaps = ShadowNetworkCapabilities.newInstance().apply {
                Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            }
            shadowConnectivity.setNetworkCapabilities(active, cellCaps)
            assertEquals(0, binder.openBinding("meshcore.local").resolveAll()?.size)
            assertFailsWith<IOException> {
                binder.openBinding("meshcore.local").bindSocket(Socket())
            }
        } finally {
            binder.close()
        }
    }

    @Test
    fun observeWifiAvailabilityReusesSingleNonVpnCallbackAndSeedsActiveWifi() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadowConnectivity = Shadows.shadowOf(connectivity)
        val active = checkNotNull(connectivity.activeNetwork)
        val wifiCaps = ShadowNetworkCapabilities.newInstance().apply {
            Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        }
        shadowConnectivity.setNetworkCapabilities(active, wifiCaps)

        val binder = AndroidWifiSocketBinder(context)
        try {
            binder.openBinding("meshcore.local").bindSocket(Socket())
            assertEquals(1, shadowConnectivity.networkCallbacks.size)

            var availableCalls = 0
            var lostCalls = 0
            val reg = binder.observeWifiAvailability(
                onAvailable = { availableCalls++ },
                onLost = { lostCalls++ },
            )
            assertEquals(1, shadowConnectivity.networkCallbacks.size, "Must reuse single NetworkCallback")

            val vpnNetwork = ShadowNetwork.newInstance(78)
            val vpnCaps = ShadowNetworkCapabilities.newInstance().apply {
                Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            }
            shadowConnectivity.setNetworkCapabilities(vpnNetwork, vpnCaps)
            binder.wifiCallback.onAvailable(vpnNetwork)
            assertEquals(0, availableCalls, "VPN networks must be ignored by Wi-Fi availability observers")

            val offlineRadioWifi = ShadowNetwork.newInstance(77)
            shadowConnectivity.setNetworkCapabilities(offlineRadioWifi, wifiCaps)
            binder.wifiCallback.onAvailable(offlineRadioWifi)
            assertEquals(1, availableCalls)

            binder.wifiCallback.onLost(offlineRadioWifi)
            assertEquals(1, lostCalls)

            reg.close()
            binder.wifiCallback.onAvailable(offlineRadioWifi)
            assertEquals(1, availableCalls)
        } finally {
            binder.close()
        }
    }

    @Test
    fun boundNetworkOnLostAndCapabilityDropNotifyActiveBindingObservers() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadowConnectivity = Shadows.shadowOf(connectivity)
        val binder = AndroidWifiSocketBinder(context)
        try {
            val wifiA = ShadowNetwork.newInstance(80)
            val wifiCaps = ShadowNetworkCapabilities.newInstance().apply {
                Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            }
            shadowConnectivity.setNetworkCapabilities(wifiA, wifiCaps)
            binder.wifiCallback.onAvailable(wifiA)

            var lostCalls = 0
            val binding = binder.openBinding("192.168.4.1")
            binding.bindSocket(Socket())
            val reg = binding.observeBoundNetworkLost { lostCalls++ }
            assertEquals(0, lostCalls, "Positive witness: bound Wi-Fi network is live before onLost")

            binder.wifiCallback.onLost(wifiA)
            assertEquals(1, lostCalls, "Bound network onLost must fire observer immediately")
            reg.close()

            val wifiB = ShadowNetwork.newInstance(81)
            shadowConnectivity.setNetworkCapabilities(wifiB, wifiCaps)
            binder.wifiCallback.onAvailable(wifiB)
            var capLostCalls = 0
            val bindingB = binder.openBinding("192.168.4.1")
            bindingB.bindSocket(Socket())
            bindingB.observeBoundNetworkLost { capLostCalls++ }
            val cellCaps = ShadowNetworkCapabilities.newInstance().apply {
                Shadows.shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            }
            shadowConnectivity.setNetworkCapabilities(wifiB, cellCaps)
            binder.wifiCallback.onCapabilitiesChanged(wifiB, cellCaps)
            assertEquals(1, capLostCalls)
        } finally {
            binder.close()
        }
    }
}
