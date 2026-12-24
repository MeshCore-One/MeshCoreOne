package one.meshcore.connection

import kotlin.test.Test
import kotlin.test.assertEquals

class ConnectionLinkRowsTest {
    @Test
    fun rowsFollowTheLiveLinkTheSnapshotAndTheRecord() {
        cases.forEach { row ->
            val snapshot = connectionLinkRows(
                ConnectionLinkInputs(
                    liveTransport = row.live,
                    hasSavedPeripheral = row.peripheral,
                    wifiSupport = row.support,
                    wifiAssociated = row.associated,
                    wifiDial = row.dial,
                    activeSwitch = row.record,
                ),
            )
            assertEquals(row.links, snapshot.rows.map { it.link }, row.name)
            assertEquals(row.addresses, snapshot.rows.map { it.address }, row.name)
            assertEquals(row.canSwitch, snapshot.rows.map { it.canSwitch }, row.name)
            assertEquals(row.checked, snapshot.checked, row.name)
            assertEquals(row.target, snapshot.target, row.name)
            assertEquals(row.detail, snapshot.settingsDetail, row.name)
        }
    }

    @Test
    fun aRecordHidesNothingTheTapShowed() {
        val record = heldRecord(checked = TransportType.BLUETOOTH, target = TransportType.WIFI, host = HOST_EIGHT)
        val snapshot = connectionLinkRows(
            ConnectionLinkInputs(
                liveTransport = null,
                hasSavedPeripheral = false,
                wifiSupport = WifiSettingsSupport.UNKNOWN,
                wifiAssociated = false,
                wifiDial = null,
                activeSwitch = record,
            ),
        )
        assertEquals(listOf(TransportType.BLUETOOTH, TransportType.WIFI), snapshot.rows.map { it.link })
        assertEquals(listOf(null, HOST_EIGHT), snapshot.rows.map { it.address })
        assertEquals(listOf(true, true), snapshot.rows.map { it.canSwitch })
        assertEquals(TransportType.BLUETOOTH, snapshot.checked)
        assertEquals(TransportType.WIFI, snapshot.target)
    }

    @Test
    fun savedWifiMethodAloneDoesNotProveRadioWifiSupport() {
        val snapshot = connectionLinkPresentation(
            ConnectionSettingsSnapshot(
                transportType = TransportType.BLUETOOTH,
                blePin = ConnectionSettingsSnapshot.BLE_PIN_FIRMWARE_DEFAULT,
                wifiHost = HOST_SAVED,
                wifiPort = CONNECTION_LINK_DEFAULT_WIFI_PORT,
                hasBluetoothMethod = true,
                hasWifiMethod = true,
            ),
        )
        assertEquals(listOf(TransportType.BLUETOOTH), snapshot.rows.map { it.link })
        assertEquals(listOf(null), snapshot.rows.map { it.address })
        assertEquals(listOf(false), snapshot.rows.map { it.canSwitch })
        assertEquals(TransportType.BLUETOOTH, snapshot.checked)
        assertEquals(ConnectionLinkSettingsDetail.Bluetooth, snapshot.settingsDetail)
    }

    @Test
    fun aBluetoothHandleOnAWifiLinkCanSwitch() {
        val snapshot = connectionLinkPresentation(
            ConnectionSettingsSnapshot(
                transportType = TransportType.WIFI,
                blePin = ConnectionSettingsSnapshot.BLE_PIN_FIRMWARE_DEFAULT,
                wifiHost = HOST_SAVED,
                wifiPort = CONNECTION_LINK_DEFAULT_WIFI_PORT,
                hasBluetoothMethod = true,
                hasWifiMethod = true,
                bluetoothHandle = "device-1",
            ),
        )
        assertEquals(listOf(TransportType.BLUETOOTH, TransportType.WIFI), snapshot.rows.map { it.link })
        assertEquals(listOf(true, false), snapshot.rows.map { it.canSwitch })
    }

    @Test
    fun aHeldRecordRetainsItsCapturedWifiRetryWithoutANewProbe() {
        val snapshot = connectionLinkPresentation(
            ConnectionSettingsSnapshot(
                transportType = TransportType.BLUETOOTH,
                blePin = ConnectionSettingsSnapshot.BLE_PIN_FIRMWARE_DEFAULT,
                wifiHost = HOST_SAVED,
                wifiPort = 4403,
                hasBluetoothMethod = true,
                hasWifiMethod = true,
                bluetoothHandle = "device-1",
            ),
            activeSwitch = heldRecord(checked = TransportType.BLUETOOTH, host = HOST_SAVED),
        )
        assertEquals(listOf(false, true), snapshot.rows.map { it.canSwitch })
    }
}

private data class RowCase(
    val name: String,
    val live: TransportType?,
    val peripheral: Boolean,
    val support: WifiSettingsSupport = WifiSettingsSupport.UNKNOWN,
    val associated: Boolean = false,
    val dial: ConnectionLinkWifiDial? = null,
    val record: ActiveLinkSwitch? = null,
    val links: List<TransportType>,
    val addresses: List<String?>,
    val canSwitch: List<Boolean>,
    val checked: TransportType?,
    val target: TransportType? = null,
    val detail: ConnectionLinkSettingsDetail,
)

private fun dial(host: String) = ConnectionLinkWifiDial(host = host, port = CONNECTION_LINK_DEFAULT_WIFI_PORT)

private fun heldRecord(
    checked: TransportType,
    target: TransportType? = null,
    host: String?,
    peripheral: Boolean = true,
) = ActiveLinkSwitch(
    previousTransport = checked,
    target = target,
    hasBluetoothPeripheral = peripheral,
    wifi = host?.let { ConnectionLinkWifiDial(host = it, port = CONNECTION_LINK_DEFAULT_WIFI_PORT) },
)

private const val HOST_EIGHT = "10.0.0.8"
private const val HOST_FOUR = "10.0.0.4"
private const val HOST_LOCAL = "radio.local"
private const val HOST_SAVED = "10.1.2.3"

private val cases = listOf(
    RowCase(
        name = "Bluetooth before support is known",
        live = TransportType.BLUETOOTH,
        peripheral = true,
        links = listOf(TransportType.BLUETOOTH),
        addresses = listOf(null),
        canSwitch = listOf(false),
        checked = TransportType.BLUETOOTH,
        detail = ConnectionLinkSettingsDetail.Bluetooth,
    ),
    RowCase(
        name = "unknown support ignores a saved endpoint",
        live = TransportType.BLUETOOTH,
        peripheral = true,
        dial = dial("192.168.1.9"),
        links = listOf(TransportType.BLUETOOTH),
        addresses = listOf(null),
        canSwitch = listOf(false),
        checked = TransportType.BLUETOOTH,
        detail = ConnectionLinkSettingsDetail.Bluetooth,
    ),
    RowCase(
        name = "unavailable support ignores association and an endpoint",
        live = TransportType.BLUETOOTH,
        peripheral = true,
        support = WifiSettingsSupport.UNAVAILABLE,
        associated = true,
        dial = dial(HOST_EIGHT),
        links = listOf(TransportType.BLUETOOTH),
        addresses = listOf(null),
        canSwitch = listOf(false),
        checked = TransportType.BLUETOOTH,
        detail = ConnectionLinkSettingsDetail.Bluetooth,
    ),
    RowCase(
        name = "supported radio with no association keeps Wi-Fi configuration",
        live = TransportType.BLUETOOTH,
        peripheral = true,
        support = WifiSettingsSupport.SUPPORTED,
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, null),
        canSwitch = listOf(false, false),
        checked = TransportType.BLUETOOTH,
        detail = ConnectionLinkSettingsDetail.Bluetooth,
    ),
    RowCase(
        name = "a saved host stays visible before association",
        live = TransportType.BLUETOOTH,
        peripheral = true,
        support = WifiSettingsSupport.SUPPORTED,
        dial = ConnectionLinkWifiDial(host = HOST_LOCAL, port = 4242),
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, HOST_LOCAL),
        canSwitch = listOf(false, false),
        checked = TransportType.BLUETOOTH,
        detail = ConnectionLinkSettingsDetail.Bluetooth,
    ),
    RowCase(
        name = "supported radio can switch after association and an endpoint",
        live = TransportType.BLUETOOTH,
        peripheral = true,
        support = WifiSettingsSupport.SUPPORTED,
        associated = true,
        dial = dial(HOST_EIGHT),
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, HOST_EIGHT),
        canSwitch = listOf(false, true),
        checked = TransportType.BLUETOOTH,
        detail = ConnectionLinkSettingsDetail.Bluetooth,
    ),
    RowCase(
        name = "association without a usable endpoint stays configuration only",
        live = TransportType.BLUETOOTH,
        peripheral = true,
        support = WifiSettingsSupport.SUPPORTED,
        associated = true,
        dial = dial("   "),
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, null),
        canSwitch = listOf(false, false),
        checked = TransportType.BLUETOOTH,
        detail = ConnectionLinkSettingsDetail.Bluetooth,
    ),
    RowCase(
        name = "Wi-Fi with a host",
        live = TransportType.WIFI,
        peripheral = true,
        dial = dial(HOST_FOUR),
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, HOST_FOUR),
        canSwitch = listOf(true, false),
        checked = TransportType.WIFI,
        detail = ConnectionLinkSettingsDetail.Host(HOST_FOUR),
    ),
    RowCase(
        name = "Wi-Fi stays available when settings are unavailable",
        live = TransportType.WIFI,
        peripheral = true,
        support = WifiSettingsSupport.UNAVAILABLE,
        dial = dial(HOST_FOUR),
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, HOST_FOUR),
        canSwitch = listOf(true, false),
        checked = TransportType.WIFI,
        detail = ConnectionLinkSettingsDetail.Host(HOST_FOUR),
    ),
    RowCase(
        name = "Wi-Fi with an empty host",
        live = TransportType.WIFI,
        peripheral = true,
        dial = dial(""),
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, null),
        canSwitch = listOf(true, false),
        checked = TransportType.WIFI,
        detail = ConnectionLinkSettingsDetail.Wifi,
    ),
    RowCase(
        name = "no peripheral id",
        live = TransportType.WIFI,
        peripheral = false,
        support = WifiSettingsSupport.UNAVAILABLE,
        dial = dial(HOST_FOUR),
        links = listOf(TransportType.WIFI),
        addresses = listOf(HOST_FOUR),
        canSwitch = listOf(false),
        checked = TransportType.WIFI,
        detail = ConnectionLinkSettingsDetail.Host(HOST_FOUR),
    ),
    RowCase(
        name = "nil transport and nil peripheral",
        live = null,
        peripheral = false,
        links = emptyList(),
        addresses = emptyList(),
        canSwitch = emptyList(),
        checked = null,
        detail = ConnectionLinkSettingsDetail.Bluetooth,
    ),
    RowCase(
        name = "supported configuration remains when the live transport is nil",
        live = null,
        peripheral = false,
        support = WifiSettingsSupport.SUPPORTED,
        links = listOf(TransportType.WIFI),
        addresses = listOf(null),
        canSwitch = listOf(false),
        checked = null,
        detail = ConnectionLinkSettingsDetail.Bluetooth,
    ),
    RowCase(
        name = "held record while the live transport is nil",
        live = null,
        peripheral = false,
        record = heldRecord(checked = TransportType.BLUETOOTH, target = TransportType.WIFI, host = HOST_EIGHT),
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, HOST_EIGHT),
        canSwitch = listOf(true, true),
        checked = TransportType.BLUETOOTH,
        target = TransportType.WIFI,
        detail = ConnectionLinkSettingsDetail.Bluetooth,
    ),
    RowCase(
        name = "held retry keeps the captured Wi-Fi endpoint",
        live = null,
        peripheral = false,
        support = WifiSettingsSupport.UNAVAILABLE,
        record = heldRecord(checked = TransportType.BLUETOOTH, host = HOST_EIGHT),
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, HOST_EIGHT),
        canSwitch = listOf(true, true),
        checked = TransportType.BLUETOOTH,
        detail = ConnectionLinkSettingsDetail.Bluetooth,
    ),
    RowCase(
        name = "no live link makes a captured Wi-Fi check selectable too",
        live = null,
        peripheral = false,
        record = heldRecord(checked = TransportType.WIFI, host = HOST_LOCAL),
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, HOST_LOCAL),
        canSwitch = listOf(true, true),
        checked = TransportType.WIFI,
        detail = ConnectionLinkSettingsDetail.Host(HOST_LOCAL),
    ),
    RowCase(
        name = "live Bluetooth disables only the Bluetooth row",
        live = TransportType.BLUETOOTH,
        peripheral = false,
        support = WifiSettingsSupport.UNAVAILABLE,
        record = heldRecord(checked = TransportType.WIFI, host = HOST_LOCAL),
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, HOST_LOCAL),
        canSwitch = listOf(false, true),
        checked = TransportType.WIFI,
        detail = ConnectionLinkSettingsDetail.Host(HOST_LOCAL),
    ),
    RowCase(
        name = "live Wi-Fi disables only the Wi-Fi row",
        live = TransportType.WIFI,
        peripheral = true,
        support = WifiSettingsSupport.SUPPORTED,
        associated = true,
        dial = dial("10.9.9.9"),
        record = heldRecord(checked = TransportType.BLUETOOTH, host = HOST_LOCAL),
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, HOST_LOCAL),
        canSwitch = listOf(true, false),
        checked = TransportType.BLUETOOTH,
        detail = ConnectionLinkSettingsDetail.Bluetooth,
    ),
    RowCase(
        name = "a missing peripheral stays ineligible",
        live = null,
        peripheral = true,
        support = WifiSettingsSupport.SUPPORTED,
        record = heldRecord(checked = TransportType.BLUETOOTH, host = HOST_LOCAL, peripheral = false),
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, HOST_LOCAL),
        canSwitch = listOf(false, true),
        checked = TransportType.BLUETOOTH,
        detail = ConnectionLinkSettingsDetail.Bluetooth,
    ),
    RowCase(
        name = "a missing Wi-Fi endpoint stays ineligible",
        live = null,
        peripheral = false,
        support = WifiSettingsSupport.SUPPORTED,
        associated = true,
        dial = dial("10.9.9.9"),
        record = heldRecord(checked = TransportType.WIFI, host = null),
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, null),
        canSwitch = listOf(true, false),
        checked = TransportType.WIFI,
        detail = ConnectionLinkSettingsDetail.Wifi,
    ),
    RowCase(
        name = "held record keeps an empty Wi-Fi host",
        live = null,
        peripheral = false,
        support = WifiSettingsSupport.SUPPORTED,
        associated = true,
        dial = dial("10.9.9.9"),
        record = heldRecord(checked = TransportType.WIFI, host = ""),
        links = listOf(TransportType.BLUETOOTH, TransportType.WIFI),
        addresses = listOf(null, null),
        canSwitch = listOf(true, false),
        checked = TransportType.WIFI,
        detail = ConnectionLinkSettingsDetail.Wifi,
    ),
)
