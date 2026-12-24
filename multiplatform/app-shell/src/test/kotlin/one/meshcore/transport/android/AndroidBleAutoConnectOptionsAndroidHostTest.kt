package one.meshcore.transport.android

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.transport.CharacteristicNotFoundException
import one.meshcore.transport.NotificationsNotEnabledException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("MagicNumber")
class AndroidBleAutoConnectOptionsAndroidHostTest {
    @Test
    fun autoConnectFlagForwardsAndDisconnectsImmediatelyOnMissingNordicUart() = runTest {
        val observedAutoConnect = mutableListOf<Boolean>()
        for (autoConnect in listOf(true, false)) {
            val emptyRadio = simulateMeshCoreRadio(
                address = TEST_RADIO_ADDRESS,
                includeNordicUart = false,
            )
            val link = AndroidBleMeshLink(
                scope = backgroundScope,
                context = null,
                rawDeviceId = TEST_RADIO_ADDRESS,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                options = AndroidBleMeshLink.Options(autoConnect = autoConnect),
                customOpenCentralManager = { _, auto, managerScope ->
                    observedAutoConnect += auto
                    createMockCentralManager(managerScope, emptyRadio.spec)
                },
            )
            assertFailsWith<CharacteristicNotFoundException> { link.connect() }
            assertFalse(link.isConnected, "failed discovery must disconnect immediately (autoConnect=$autoConnect)")
            link.disconnect()
        }
        assertEquals(listOf(true, false), observedAutoConnect)
    }

    @Test
    fun initialHandshakeNegotiatesFullAttMtu517() = runTest {
        val radio = simulateMeshCoreRadio(address = TEST_RADIO_ADDRESS, maxAttMtu = 517)
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_RADIO_ADDRESS,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, radio.spec) },
        )

        link.connect()
        assertEquals(517, link.negotiatedMtu)
        link.disconnect()
    }

    @Test
    fun bothAutoConnectAndDirectConnectDisconnectImmediatelyOnNotificationsNotEnabled() = runTest {
        for (autoConnect in listOf(true, false)) {
            val noNotifyRadio = simulateMeshCoreRadio(
                address = TEST_RADIO_ADDRESS,
                rxNotify = false,
                rxIndicate = false,
            )
            val link = AndroidBleMeshLink(
                scope = backgroundScope,
                context = null,
                rawDeviceId = TEST_RADIO_ADDRESS,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                options = AndroidBleMeshLink.Options(autoConnect = autoConnect),
                customOpenCentralManager = { _, _, managerScope ->
                    createMockCentralManager(managerScope, noNotifyRadio.spec)
                },
            )
            assertFailsWith<NotificationsNotEnabledException> { link.connect() }
            assertFalse(link.isConnected, "must tear down GATT immediately on NotificationsNotEnabledException")
            link.disconnect()
            assertFalse(link.isConnected)
        }
    }
}
