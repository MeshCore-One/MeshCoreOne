@file:OptIn(ExperimentalUuidApi::class)

package one.meshcore.transport.android

import kotlinx.coroutines.CoroutineScope
import no.nordicsemi.kotlin.ble.client.android.CentralManager
import no.nordicsemi.kotlin.ble.client.android.mock.MockCentralManager
import no.nordicsemi.kotlin.ble.client.android.mock.mock
import no.nordicsemi.kotlin.ble.client.mock.MockServerScope
import no.nordicsemi.kotlin.ble.client.mock.PeripheralSpec
import no.nordicsemi.kotlin.ble.client.mock.PeripheralSpecEventHandler
import no.nordicsemi.kotlin.ble.client.mock.Proximity
import no.nordicsemi.kotlin.ble.core.CharacteristicProperty
import no.nordicsemi.kotlin.ble.core.LegacyAdvertisingSetParameters
import no.nordicsemi.kotlin.ble.core.Permission
import no.nordicsemi.kotlin.ble.environment.android.mock.MockAndroidEnvironment
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.ExperimentalUuidApi

internal data class MockBleGattPeripheral(val spec: PeripheralSpec<String>, val txHandle: Int?, val rxHandle: Int?)

internal fun simulateMeshCoreRadio(
    address: String = TEST_RADIO_ADDRESS,
    includeNordicUart: Boolean = true,
    txWriteWithoutResponse: Boolean = true,
    rxNotify: Boolean = true,
    rxIndicate: Boolean = false,
    maxAttMtu: Int = 517,
    isBonded: Boolean = true,
    proximity: Proximity = Proximity.IMMEDIATE,
    eventHandler: PeripheralSpecEventHandler = object : PeripheralSpecEventHandler {},
): MockBleGattPeripheral {
    var txHandle: Int? = null
    var rxHandle: Int? = null
    val spec = PeripheralSpec.simulatePeripheral(
        identifier = address,
        proximity = proximity,
    ) {
        advertising(
            parameters = LegacyAdvertisingSetParameters(
                connectable = true,
                interval = 100.milliseconds,
            ),
        ) {
            CompleteLocalName("MeshCore-Mock")
            ServiceUuid(NORDIC_UART_SERVICE)
        }
        allowForRetrieval()
        if (isBonded) {
            connectable(
                name = "MeshCore-Mock",
                maxAttMtu = maxAttMtu,
                isBonded = true,
                eventHandler = eventHandler,
                cachedServices = {
                    GenericAttributeService(true)
                    if (includeNordicUart) {
                        addNordicUartService(
                            txWriteWithoutResponse = txWriteWithoutResponse,
                            rxNotify = rxNotify,
                            rxIndicate = rxIndicate,
                            onHandles = { tx, rx ->
                                txHandle = tx
                                rxHandle = rx
                            },
                        )
                    }
                },
            )
        } else {
            connectable(
                name = "MeshCore-Mock",
                maxAttMtu = maxAttMtu,
                eventHandler = eventHandler,
                services = {
                    GenericAttributeService(true)
                    if (includeNordicUart) {
                        addNordicUartService(
                            txWriteWithoutResponse = txWriteWithoutResponse,
                            rxNotify = rxNotify,
                            rxIndicate = rxIndicate,
                            onHandles = { tx, rx ->
                                txHandle = tx
                                rxHandle = rx
                            },
                        )
                    }
                },
            )
        }
    }
    return MockBleGattPeripheral(spec = spec, txHandle = txHandle, rxHandle = rxHandle)
}

internal fun MockServerScope.addNordicUartService(
    txWriteWithoutResponse: Boolean = true,
    rxNotify: Boolean = true,
    rxIndicate: Boolean = false,
    onHandles: (tx: Int, rx: Int) -> Unit = { _, _ -> },
) {
    Service(NORDIC_UART_SERVICE) {
        val txProps = buildSet {
            add(CharacteristicProperty.WRITE)
            if (txWriteWithoutResponse) add(CharacteristicProperty.WRITE_WITHOUT_RESPONSE)
        }
        val rxProps = buildSet {
            if (rxNotify) add(CharacteristicProperty.NOTIFY)
            if (rxIndicate) add(CharacteristicProperty.INDICATE)
        }
        val tx = Characteristic(
            uuid = NORDIC_UART_TX,
            properties = txProps,
            permissions = setOf(Permission.WRITE),
        )
        val rx = Characteristic(
            uuid = NORDIC_UART_RX,
            properties = rxProps,
            permissions = setOf(Permission.READ),
        )
        onHandles(tx, rx)
    }
}

internal fun createMockCentralManager(
    scope: CoroutineScope,
    vararg specs: PeripheralSpec<String>,
): MockCentralManager {
    val environment = MockAndroidEnvironment.Api36()
    return CentralManager.Factory.mock(environment, scope).apply {
        simulatePeripherals(specs.toList())
    }
}

internal const val TEST_RADIO_ADDRESS: String = "AA:BB:CC:DD:EE:01"
