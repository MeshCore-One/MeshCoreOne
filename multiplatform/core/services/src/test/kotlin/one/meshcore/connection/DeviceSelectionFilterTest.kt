package one.meshcore.connection

import one.meshcore.backup.ConnectionMethod
import one.meshcore.model.Uuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeviceSelectionFilterTest {
    private val rowId = Uuid.normalized("11111111-1111-1111-1111-111111111111")

    @Test
    fun wifiCapableIsConnectableWithoutBleHandle() {
        val methods = listOf(ConnectionMethod.WiFi("10.0.0.2", 5000, "Home"))
        assertTrue(DeviceSelectionFilter.isConnectable(methods, bleHandle = null))
    }

    @Test
    fun bleWithStoredHandleIsConnectable() {
        val methods = listOf(ConnectionMethod.Bluetooth(rowId, displayName = "AA:BB:CC:DD:EE:FF"))
        val handle = DeviceSelectionFilter.bleHandle(methods, lastHandleIfThisDevice = null)
        assertEquals("AA:BB:CC:DD:EE:FF", handle)
        assertTrue(DeviceSelectionFilter.isConnectable(methods, handle))
    }

    @Test
    fun legacyBleRowUsesLastConnectionHandle() {
        val methods = listOf(ConnectionMethod.Bluetooth(rowId, displayName = null))
        val handle = DeviceSelectionFilter.bleHandle(methods, lastHandleIfThisDevice = "11:22:33:44:55:66")
        assertEquals("11:22:33:44:55:66", handle)
        assertTrue(DeviceSelectionFilter.isConnectable(methods, handle))
    }

    @Test
    fun backupShadowWithEmptyMethodsIsHidden() {
        val methods = emptyList<ConnectionMethod>()
        val handle = DeviceSelectionFilter.bleHandle(methods, lastHandleIfThisDevice = null)
        assertNull(handle)
        assertFalse(DeviceSelectionFilter.isConnectable(methods, handle))
    }

    @Test
    fun bluetoothWithoutHandleIsHidden() {
        val methods = listOf(ConnectionMethod.Bluetooth(rowId, displayName = "  "))
        val handle = DeviceSelectionFilter.bleHandle(methods, lastHandleIfThisDevice = null)
        assertNull(handle)
        assertFalse(DeviceSelectionFilter.isConnectable(methods, handle))
    }

    @Test
    fun wifiPlusBlePrefersWifiPrimary() {
        val methods = listOf(
            ConnectionMethod.Bluetooth(rowId, displayName = "AA:BB:CC:DD:EE:FF"),
            ConnectionMethod.WiFi("10.0.0.2", 5000, null),
        )
        assertEquals("10.0.0.2", DeviceSelectionFilter.primaryWifi(methods)?.host)
        assertTrue(DeviceSelectionFilter.isConnectable(methods, bleHandle = null))
    }

    @Test
    fun blankLastHandleIsIgnored() {
        val methods = listOf(ConnectionMethod.Bluetooth(rowId, displayName = null))
        assertNull(DeviceSelectionFilter.bleHandle(methods, lastHandleIfThisDevice = " "))
    }

    @Test
    fun lastWifiTransportHandleIsNotABleHandle() {
        val methods = listOf(
            ConnectionMethod.WiFi("10.0.0.2", 5000, null),
            ConnectionMethod.Bluetooth(rowId, displayName = null),
        )
        val last = DeviceSelectionFilter.wifiTransportHandle("10.0.0.2", 5000)
        assertNull(DeviceSelectionFilter.bleHandle(methods, lastHandleIfThisDevice = last))
    }

    @Test
    fun bluetoothDisplayNameWinsOverAWifiLastHandle() {
        val methods = listOf(
            ConnectionMethod.WiFi("10.0.0.2", 5000, null),
            ConnectionMethod.Bluetooth(rowId, displayName = "AA:BB:CC:DD:EE:FF"),
        )
        val last = DeviceSelectionFilter.wifiTransportHandle("10.0.0.2", 5000)
        assertEquals(
            "AA:BB:CC:DD:EE:FF",
            DeviceSelectionFilter.bleHandle(methods, lastHandleIfThisDevice = last),
        )
    }

    @Test
    fun wifiListDescriptionOmitsDefaultPort() {
        val wifi = ConnectionMethod.WiFi("radio.local", 5000, null)
        assertEquals("radio.local", wifiShortDescription(wifi))
    }

    @Test
    fun wifiListDescriptionIncludesNonDefaultPort() {
        val wifi = ConnectionMethod.WiFi("10.0.0.2", 5001, null)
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
