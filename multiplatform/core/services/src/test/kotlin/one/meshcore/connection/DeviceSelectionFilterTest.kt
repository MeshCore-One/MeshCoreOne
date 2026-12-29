package one.meshcore.connection

import one.meshcore.model.Uuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeviceSelectionFilterTest {
    private val iosUuid = Uuid.normalized("11111111-1111-1111-1111-111111111111")

    @Test
    fun wifiCapableIsConnectableWithoutBleMac() {
        val endpoints = listOf(RadioEndpoint.Wifi("10.0.0.2", 5000, "Home"))
        assertTrue(DeviceSelectionFilter.isConnectable(endpoints))
        assertNull(DeviceSelectionFilter.bleMac(endpoints))
    }

    @Test
    fun bleWithSixByteMacIsConnectable() {
        val mac = BleMac.parse("AA:BB:CC:DD:EE:FF")
        val endpoints = listOf(RadioEndpoint.Ble(mac, displayName = "FieldNode"))
        assertEquals(mac, DeviceSelectionFilter.bleMac(endpoints))
        assertEquals("AA:BB:CC:DD:EE:FF", DeviceSelectionFilter.bleHandle(endpoints))
        assertTrue(DeviceSelectionFilter.isConnectable(endpoints))
    }

    @Test
    fun backupShadowWithEmptyEndpointsIsHidden() {
        val endpoints = emptyList<RadioEndpoint>()
        assertNull(DeviceSelectionFilter.bleHandle(endpoints))
        assertFalse(DeviceSelectionFilter.isConnectable(endpoints))
    }

    @Test
    fun coreBluetoothOnlyEndpointIsNotConnectableOnAndroid() {
        val endpoints = listOf(RadioEndpoint.CoreBluetooth(iosUuid, displayName = "iOS Radio"))
        assertNull(DeviceSelectionFilter.bleMac(endpoints))
        assertNull(DeviceSelectionFilter.bleHandle(endpoints))
        assertFalse(DeviceSelectionFilter.isConnectable(endpoints))
    }

    @Test
    fun wifiPlusBlePrefersWifiPrimaryAndExposesBleMac() {
        val endpoints = listOf(
            RadioEndpoint.Ble("AA:BB:CC:DD:EE:FF"),
            RadioEndpoint.Wifi("10.0.0.2", 5000),
        )
        assertEquals("10.0.0.2", DeviceSelectionFilter.primaryWifi(endpoints)?.host)
        assertEquals(BleMac.parse("AA:BB:CC:DD:EE:FF"), DeviceSelectionFilter.bleMac(endpoints))
        assertTrue(DeviceSelectionFilter.isConnectable(endpoints))
    }

    @Test
    fun wifiListDescriptionOmitsDefaultPort() {
        val wifi = RadioEndpoint.Wifi("radio.local", 5000)
        assertEquals("radio.local", wifiShortDescription(wifi))
    }

    @Test
    fun wifiListDescriptionIncludesNonDefaultPort() {
        val wifi = RadioEndpoint.Wifi("10.0.0.2", 5001)
        assertEquals("10.0.0.2:5001", wifiShortDescription(wifi))
    }

    @Test
    fun foregroundDoesNotStealADisconnectedBleWatchdogForWifi() {
        assertFalse(
            shouldRunForegroundWifiOrBleArm(canArmBle = true, bleReconnectInProgress = true),
        )
        assertTrue(
            shouldRunForegroundWifiOrBleArm(canArmBle = true, bleReconnectInProgress = false),
        )
        assertFalse(
            shouldRunForegroundWifiOrBleArm(canArmBle = false, bleReconnectInProgress = false),
        )
    }

    @Test
    fun scanRssiMatchesHandleIgnoringCase() {
        val signals = mapOf("aa:bb:cc:dd:ee:ff" to -62)
        assertEquals(-62, bleScanRssiForHandle("AA:BB:CC:DD:EE:FF", signals))
        assertEquals(-62, bleScanRssiForHandle("aa:bb:cc:dd:ee:ff", signals))
        assertNull(bleScanRssiForHandle("11:22:33:44:55:66", signals))
        assertNull(bleScanRssiForHandle("  ", signals))
        assertNull(bleScanRssiForHandle(null, signals))
    }
}
