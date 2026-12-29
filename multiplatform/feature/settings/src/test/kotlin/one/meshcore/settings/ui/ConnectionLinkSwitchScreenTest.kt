package one.meshcore.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.app.beginLinkSwitch
import one.meshcore.connection.ActiveLinkSwitch
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.BleMac
import one.meshcore.connection.ConnectionIntentStore
import one.meshcore.connection.ConnectionSettingsSnapshot
import one.meshcore.connection.ConnectionUiState
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.RadioEndpoint
import one.meshcore.connection.TransportType
import one.meshcore.connection.meshLinkFactory
import one.meshcore.connection.persistLastConnection
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.SettingsDestination
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testDeviceDto
import one.meshcore.uitesting.TestLifecycleOwner
import one.meshcore.uitesting.ui.testing.runSizedComposeUiTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h4000dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class ConnectionLinkSwitchScreenTest {
    @Test
    fun bluetoothRowDialsTheSavedHandle() {
        val bleCalls = AtomicInteger()
        val wifiCalls = AtomicInteger()
        withRadio(TransportType.WIFI, bleCalls, wifiCalls) { viewModel ->
            runSizedComposeUiTest {
                lateinit var bluetoothTitle: String
                setContent {
                    bluetoothTitle = stringResource(R.string.settings_bluetooth_header)
                    LinkSwitchPage(
                        snapshot = linkSnapshot(TransportType.WIFI),
                        onSwitchLink = viewModel::beginLinkSwitch,
                        activeSwitch = viewModel.activeLinkSwitch,
                    )
                }
                waitUntil(timeoutMillis = LINK_SWITCH_WAIT_MS) {
                    onAllNodesWithText(bluetoothTitle, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText(bluetoothTitle).performClick()
                waitUntil(timeoutMillis = LINK_SWITCH_WAIT_MS) { bleCalls.get() == 1 }
                assertEquals(0, wifiCalls.get())
            }
        }
    }

    @Test
    fun unknownWifiSupportDoesNotOfferDial() {
        val bleCalls = AtomicInteger()
        val wifiCalls = AtomicInteger()
        withRadio(TransportType.BLUETOOTH, bleCalls, wifiCalls) { viewModel ->
            runSizedComposeUiTest {
                lateinit var wifiTitle: String
                lateinit var bluetoothTitle: String
                setContent {
                    wifiTitle = stringResource(R.string.settings_connection_link_wifi)
                    bluetoothTitle = stringResource(R.string.settings_bluetooth_header)
                    LinkSwitchPage(
                        snapshot = linkSnapshot(TransportType.BLUETOOTH),
                        onSwitchLink = viewModel::beginLinkSwitch,
                        activeSwitch = viewModel.activeLinkSwitch,
                    )
                }
                waitUntil(timeoutMillis = LINK_SWITCH_WAIT_MS) {
                    onAllNodesWithText(bluetoothTitle, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText(wifiTitle).assertDoesNotExist()
                assertEquals(0, bleCalls.get())
                assertEquals(0, wifiCalls.get())
            }
        }
    }

    @Test
    fun pendingRowsRemainVisibleWithoutTheSnapshot() = runSizedComposeUiTest {
        lateinit var bluetoothTitle: String
        lateinit var inUse: String
        val record = ActiveLinkSwitch(
            previousTransport = TransportType.WIFI,
            target = TransportType.BLUETOOTH,
            hasBluetoothPeripheral = true,
        )
        setContent {
            bluetoothTitle = stringResource(R.string.settings_bluetooth_header)
            inUse = stringResource(R.string.settings_connection_link_in_use)
            LinkSwitchPage(snapshot = null, activeSwitch = MutableStateFlow(record))
        }
        waitUntil(timeoutMillis = LINK_SWITCH_WAIT_MS) {
            onAllNodesWithText(bluetoothTitle, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText(bluetoothTitle).assertIsNotEnabled()
        assertEquals(0, onAllNodesWithContentDescription(inUse).fetchSemanticsNodes().size)
    }

    @Test
    fun infoButtonsOpenTheLinkPages() = runSizedComposeUiTest {
        lateinit var bluetoothTitle: String
        lateinit var bluetoothInfo: String
        lateinit var wifiInfo: String
        lateinit var pinType: String
        lateinit var addressLabel: String
        lateinit var back: String
        val snapshot = linkSnapshot(TransportType.WIFI)
        setContent {
            bluetoothTitle = stringResource(R.string.settings_bluetooth_header)
            bluetoothInfo = stringResource(R.string.settings_connection_link_bluetooth_info)
            wifiInfo = stringResource(R.string.settings_connection_link_wifi_info)
            pinType = stringResource(R.string.settings_bluetooth_pin_type)
            addressLabel = stringResource(R.string.settings_wifi_address)
            back = stringResource(R.string.android_chats_thread_back_accessibility)
            LinkSwitchPage(
                snapshot = snapshot,
            )
        }
        waitUntil(timeoutMillis = LINK_SWITCH_WAIT_MS) {
            onAllNodesWithText(bluetoothTitle, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(0, onAllNodesWithText(pinType).fetchSemanticsNodes().size)
        onNodeWithContentDescription(bluetoothInfo).performClick()
        waitUntil(timeoutMillis = LINK_SWITCH_WAIT_MS) {
            onAllNodesWithText(pinType, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithContentDescription(back).performClick()
        waitUntil(timeoutMillis = LINK_SWITCH_WAIT_MS) {
            onAllNodesWithText(pinType, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() &&
                onAllNodesWithContentDescription(wifiInfo, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(0, onAllNodesWithText(addressLabel).fetchSemanticsNodes().size)
        onNodeWithContentDescription(wifiInfo).performClick()
        waitUntil(timeoutMillis = LINK_SWITCH_WAIT_MS) {
            onAllNodesWithText(addressLabel, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun connectedWifiOmitsDuplicateConnectionRowAndUsesHyphenatedWifiLabel() = runSizedComposeUiTest {
        lateinit var connectionHeader: String
        lateinit var wifiTitle: String
        val lifecycleOwner = TestLifecycleOwner()
        setContent {
            connectionHeader = stringResource(R.string.android_settings_device_info_connection_header)
            wifiTitle = stringResource(R.string.settings_connection_link_wifi)
            CompositionLocalProvider(
                LocalLifecycleOwner provides lifecycleOwner,
                LocalDensity provides Density(LINK_SWITCH_DENSITY),
            ) {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    Column(Modifier.width(LINK_SWITCH_WIDTH_DP.dp).height(LINK_SWITCH_HEIGHT_DP.dp)) {
                        ConnectionSettingsScreen(
                            snapshot = linkSnapshot(TransportType.WIFI),
                            connectionState = MutableStateFlow(RadioConnectionState.Ready("test")),
                        )
                    }
                }
            }
        }
        waitUntil(timeoutMillis = LINK_SWITCH_WAIT_MS) {
            onAllNodesWithText(wifiTitle, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(
            1,
            onAllNodesWithText(connectionHeader, useUnmergedTree = true).fetchSemanticsNodes().size,
        )
        assertEquals(
            R.string.settings_connection_link_wifi,
            settingsHubTitleResource(SettingsDestination.Device.Connection, TransportType.WIFI),
        )
    }
}

private fun withRadio(
    live: TransportType,
    bleCalls: AtomicInteger,
    wifiCalls: AtomicInteger,
    block: (AppSessionCoordinator) -> Unit,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val runtime = TestRustRuntime(
        prefix = "mesh-link-switch-",
        initialDevices = listOf(
            testDeviceDto(
                radioID = RADIO_ID,
                publicKey = ByteArray(PUBLIC_KEY_LENGTH) { 0x01 },
                endpoints = listOf(
                    RadioEndpoint.Wifi(HOST, PORT, null),
                    RadioEndpoint.Ble(BleMac.parse(BLE_HANDLE), BLE_HANDLE),
                ),
            ),
        ),
    )
    val prefs = InMemoryPreferencesStore()
    try {
        runBlocking {
            prefs.persistLastConnection(RADIO_ID, "Radio", handle = "$HOST:$PORT")
        }
        val manager = AndroidRadioTransport(
            scope = scope,
            links = meshLinkFactory(
                ble = {
                    bleCalls.incrementAndGet()
                    TestMeshLink(publicKey = ByteArray(PUBLIC_KEY_LENGTH) { 0x01 })
                },
                wifi = { _, _, _ ->
                    wifiCalls.incrementAndGet()
                    TestMeshLink(publicKey = ByteArray(PUBLIC_KEY_LENGTH) { 0x01 })
                },
            ),
            nowEpochSeconds = { 1_000.0 },
            preferences = prefs,
            intentStore = ConnectionIntentStore(prefs),
            rustHostProvider = runtime.hostProvider,
            rustBridgeProvider = runtime.bridgeProvider,
        )
        runBlocking {
            if (live == TransportType.WIFI) {
                manager.connectWifi(HOST, PORT)
            } else {
                manager.connectBle(BleMac.parse(BLE_HANDLE))
            }
        }
        bleCalls.set(0)
        wifiCalls.set(0)
        val viewModel = AppSessionCoordinator(
            radioTransport = manager,
            intentStore = ConnectionIntentStore(prefs),
            prefs = prefs,
            scope = scope,
            connectionUi = ConnectionUiState(scope),
            navigation = NavigationCoordinator(scope),
            deviceStore = runtime.deviceStore,
            contactStore = runtime.contactStore,
        )
        block(viewModel)
    } finally {
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        runtime.close()
    }
}

@Composable
private fun LinkSwitchPage(
    snapshot: ConnectionSettingsSnapshot?,
    onOpenLinkInfo: (TransportType) -> Unit = {},
    onSwitchLink: (suspend (TransportType) -> Unit)? = null,
    activeSwitch: StateFlow<ActiveLinkSwitch?>? = null,
    page: SettingsDestination? = null,
) {
    val lifecycleOwner = remember { TestLifecycleOwner() }
    CompositionLocalProvider(
        LocalLifecycleOwner provides lifecycleOwner,
        LocalDensity provides Density(LINK_SWITCH_DENSITY),
    ) {
        MaterialTheme(colorScheme = lightColorScheme()) {
            Column(Modifier.width(LINK_SWITCH_WIDTH_DP.dp).height(LINK_SWITCH_HEIGHT_DP.dp)) {
                var selected by remember(page) { mutableStateOf(page ?: SettingsDestination.Device.Connection) }
                ConnectionLinkTestHost(snapshot, onSwitchLink, activeSwitch) { hubViewModel ->
                    SettingsHubDetailScreen(
                        selected = selected,
                        onSelect = { next ->
                            if (next != null) selected = next
                            if (next == SettingsDestination.Device.BluetoothLink) {
                                onOpenLinkInfo(TransportType.BLUETOOTH)
                            }
                            if (next == SettingsDestination.Device.WifiLink) onOpenLinkInfo(TransportType.WIFI)
                        },
                        viewModel = hubViewModel,
                    )
                }
            }
        }
    }
}

private fun linkSnapshot(transport: TransportType) = ConnectionSettingsSnapshot(
    transportType = transport,
    blePin = ConnectionSettingsSnapshot.BLE_PIN_FIRMWARE_DEFAULT,
    wifiHost = HOST,
    wifiPort = PORT,
    hasBluetoothMethod = true,
    hasWifiMethod = true,
    bluetoothHandle = BLE_HANDLE,
)

private const val HOST = "10.0.0.5"
private const val PORT = 4403
private const val BLE_HANDLE = "AA:BB:CC:DD:EE:01"
private const val PUBLIC_KEY_LENGTH = 32
private const val LINK_SWITCH_DENSITY = 1f
private const val LINK_SWITCH_WIDTH_DP = 420
private const val LINK_SWITCH_HEIGHT_DP = 1400
private const val LINK_SWITCH_WAIT_MS = 5_000L

private val LAST_ID = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
private val RADIO_ID = Uuid.normalized("B0000000-0000-0000-0000-000000000002")
private val PERIPHERAL_ID = Uuid.normalized("C0000000-0000-0000-0000-000000000003")
