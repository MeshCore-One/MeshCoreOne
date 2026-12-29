package one.meshcore.transport

import one.meshcore.connection.BleMac
import one.meshcore.connection.RadioEndpoint
import one.meshcore.model.Uuid
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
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
    fun radioEndpointBleParsesAndNormalizesNativeSixByteMac() {
        val lower = RadioEndpoint.Ble("aa:bb:cc:dd:ee:ff")
        val upper = RadioEndpoint.Ble("AA:BB:CC:DD:EE:FF")
        val padded = RadioEndpoint.Ble("  aA:bB:cC:dD:eE:fF  ")
        val other = RadioEndpoint.Ble("11:22:33:44:55:66")

        assertEquals("AA:BB:CC:DD:EE:FF", lower.macAddress)
        assertEquals(upper, lower)
        assertEquals(upper, padded)
        assertEquals(upper.mac, lower.mac)
        assertContentEquals(
            byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()),
            lower.mac.toBytes(),
        )
        assertEquals(upper.mac, BleMac.fromBytes(lower.mac.toBytes()))
        assertNotEquals(upper, other)
        assertNull(BleMac.parseOrNull("not-a-mac"))
        assertNull(BleMac.parseOrNull("AA:BB:CC:DD:EE"))
        assertFailsWith<IllegalArgumentException> { BleMac.parse("11111111-1111-1111-1111-111111111111") }
    }

    @Test
    fun uuidValidatesCanonicalFormatStrictly() {
        val valid = Uuid.normalized("a0000000-0000-0000-0000-000000000001")
        assertEquals("A0000000-0000-0000-0000-000000000001", valid.value)
        assertNull(Uuid.parseOrNull("AA:BB:CC:DD:EE:FF"))
        assertNull(Uuid.parseOrNull("not-a-uuid"))
        assertFailsWith<IllegalArgumentException> { Uuid.normalized("AA:BB:CC:DD:EE:FF") }
        assertFailsWith<IllegalArgumentException> { Uuid("not-a-uuid") }
    }
}
