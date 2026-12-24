package one.meshcore.transport

import one.meshcore.connection.RadioEndpoint
import one.meshcore.connection.deriveBleDeviceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class BleTransportTest {
    @Test
    fun connectTimeoutsMatchGattDiscoveryAndAutoReconnectClocks() {
        assertEquals(12.seconds, BleLinkDefaults.DEFAULT_GATT_CONNECT_TIMEOUT)
        assertEquals(40.seconds, BleLinkDefaults.DEFAULT_DISCOVERY_WINDOW)
        assertEquals(15.seconds, BleLinkDefaults.AUTO_RECONNECT_DISCOVERY_WINDOW)
        assertEquals(Duration.INFINITE, BleConnectMode.gattConnectTimeout(autoConnect = true, isBonded = true))
        assertEquals(12.seconds, BleConnectMode.gattConnectTimeout(autoConnect = true, isBonded = false))
        assertEquals(12.seconds, BleConnectMode.gattConnectTimeout(autoConnect = false, isBonded = true))
        assertEquals(12.seconds, BleConnectMode.gattConnectTimeout(autoConnect = false, isBonded = false))
    }

    @Test
    fun radioEndpointNormalizesCaseVariantBleMacAddressesToIdenticalDeviceId() {
        val lower = RadioEndpoint.Ble("aa:bb:cc:dd:ee:ff")
        val upper = RadioEndpoint.Ble("AA:BB:CC:DD:EE:FF")
        val padded = RadioEndpoint.Ble("  aA:bB:cC:dD:eE:fF  ")
        val other = RadioEndpoint.Ble("11:22:33:44:55:66")

        assertEquals("AA:BB:CC:DD:EE:FF", lower.macAddress)
        assertEquals(upper, lower)
        assertEquals(upper, padded)
        assertEquals(upper.deriveDeviceId(), lower.deriveDeviceId())
        assertEquals(upper.deriveDeviceId(), padded.deriveDeviceId())
        assertEquals(upper.deriveDeviceId(), deriveBleDeviceId("aa:bb:cc:dd:ee:ff"))
        assertNotEquals(upper.deriveDeviceId(), other.deriveDeviceId())
    }
}
