package one.meshcore.transport.android

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import no.nordicsemi.kotlin.ble.client.mock.ConnectionResult
import no.nordicsemi.kotlin.ble.client.mock.MockPeripheral
import no.nordicsemi.kotlin.ble.client.mock.PeripheralSpecEventHandler
import no.nordicsemi.kotlin.ble.core.PrimaryPhy
import one.meshcore.transport.MeshLinkConnectException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertIs
import kotlin.uuid.ExperimentalUuidApi

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@OptIn(ExperimentalUuidApi::class)
class AndroidBleHandleAndConnectWrapAndroidHostTest {
    @Test
    fun lowercaseMacHandleResolvesForOpenCentralManagerAndBondCheckWithoutError() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        val remote = adapter.getRemoteDevice(UPPERCASE_MAC)
        shadowOf(remote).setBondState(BluetoothDevice.BOND_BONDED)

        assertTrue(app.isBleDeviceBonded(LOWERCASE_MAC))

        val radio = simulateMeshCoreRadio(address = UPPERCASE_MAC)
        var openedAddress: String? = null
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = app,
            rawDeviceId = LOWERCASE_MAC,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            customOpenCentralManager = { address, _, managerScope ->
                openedAddress = address
                createMockCentralManager(managerScope, radio.spec)
            },
        )

        link.connect()
        assertEquals(UPPERCASE_MAC, openedAddress)
        assertTrue(link.isConnected)
        link.disconnect()
    }

    @Test
    fun connectPhaseDeniedConnectionWrapsIntoMeshLinkConnectException() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val radio = simulateMeshCoreRadio(
            address = UPPERCASE_MAC,
            isBonded = false,
            eventHandler = object : PeripheralSpecEventHandler {
                override fun onConnectionRequest(peripheral: MockPeripheral, phy: PrimaryPhy): ConnectionResult =
                    ConnectionResult.Deny
            },
        )
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = app,
            rawDeviceId = LOWERCASE_MAC,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            customOpenCentralManager = { _, _, managerScope ->
                createMockCentralManager(managerScope, radio.spec)
            },
        )

        val thrown = runCatching { link.connect() }.exceptionOrNull()
        assertIs<MeshLinkConnectException>(thrown)
    }

    private companion object {
        const val LOWERCASE_MAC = "aa:bb:cc:dd:ee:ff"
        const val UPPERCASE_MAC = "AA:BB:CC:DD:EE:FF"
    }
}
