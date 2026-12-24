package one.meshcore.settings.ui

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.meshLinkFactory
import one.meshcore.core.resources.R
import one.meshcore.meshcore.OtherParamsIntent
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.settings.DeviceOtherParamsSnapshot
import one.meshcore.settings.DeviceOtherParamsSnapshot.Companion.TELEMETRY_MODE_EVERYONE
import one.meshcore.settings.DeviceOtherParamsSnapshot.Companion.TELEMETRY_MODE_OFF
import one.meshcore.settings.DeviceOtherParamsSnapshot.Companion.TELEMETRY_MODE_TRUSTED_ONLY
import one.meshcore.settings.DeviceSettingsSnapshots
import one.meshcore.settings.RadioDeviceSnapshot
import one.meshcore.settings.SettingsHubSnapshot
import one.meshcore.settings.SettingsService
import one.meshcore.settings.setNamedOtherParams
import one.meshcore.testing.testDeviceDto
import one.meshcore.uitesting.TestLifecycleOwner
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
class TelemetryToggleIntentTest {
    @Test
    fun advancedSettingsOpensTelemetrySharingPermissions() {
        TelemetryRadioFixture(
            base = TELEMETRY_MODE_EVERYONE,
            location = TELEMETRY_MODE_OFF,
            environment = TELEMETRY_MODE_OFF,
        ).use { radio ->
            val host = TelemetryToggleHost(
                settingsService = radio.settingsService,
                shown = otherParams(
                    base = TELEMETRY_MODE_EVERYONE,
                    location = TELEMETRY_MODE_OFF,
                    environment = TELEMETRY_MODE_OFF,
                ),
            )
            var opened = false
            runComposeUiTest {
                lateinit var openLabel: String
                setContent {
                    openLabel = stringResource(R.string.settings_telemetry_open)
                    TelemetryToggleFrame {
                        AdvancedSettingsScreen(
                            viewModel = host.viewModel,
                            onOpenTelemetry = { opened = true },
                            modifier = pageModifier(),
                        )
                    }
                }
                onNodeWithText(openLabel).performClick()
            }
            assertTrue(opened)
        }
    }

    @Test
    fun locationEveryonePromptsAndConfirmWritesOnlyLocation() {
        TelemetryRadioFixture(
            base = TELEMETRY_MODE_EVERYONE,
            location = TELEMETRY_MODE_OFF,
            environment = TELEMETRY_MODE_OFF,
        ).use { radio ->
            val host = TelemetryToggleHost(
                settingsService = radio.settingsService,
                shown = otherParams(
                    base = TELEMETRY_MODE_EVERYONE,
                    location = TELEMETRY_MODE_OFF,
                    environment = TELEMETRY_MODE_OFF,
                ),
            )
            runComposeUiTest {
                lateinit var locationLabel: String
                lateinit var everyoneLabel: String
                lateinit var confirmShareLabel: String
                lateinit var cancelLabel: String
                setContent {
                    locationLabel = stringResource(R.string.settings_telemetry_location_header)
                    everyoneLabel = stringResource(R.string.settings_telemetry_audience_everyone)
                    confirmShareLabel = stringResource(R.string.settings_telemetry_location_confirm_share)
                    cancelLabel = stringResource(R.string.localizable_common_cancel)
                    TelemetryToggleFrame {
                        TelemetrySettingsScreen(
                            viewModel = host.viewModel,
                            onOpenContactSharing = {},
                            modifier = pageModifier(),
                        )
                    }
                }
                onNodeWithText(locationLabel).performClick()
                onNode(hasText(everyoneLabel) and hasAnyAncestor(isPopup())).performClick()
                onNodeWithText(confirmShareLabel).assertExists()
                assertTrue(radio.otherParamsWrites.isEmpty())

                onNodeWithText(cancelLabel).performClick()
                assertTrue(radio.otherParamsWrites.isEmpty())

                onNodeWithText(locationLabel).performClick()
                onNode(hasText(everyoneLabel) and hasAnyAncestor(isPopup())).performClick()
                onNodeWithText(confirmShareLabel).performClick()
                waitUntil(timeoutMillis = WAIT_MS) { host.named != null }
            }
            val intent = requireNotNull(host.named)
            assertEquals(TELEMETRY_MODE_EVERYONE, intent.telemetryModeLocation)
            assertNull(intent.telemetryModeBase)
            assertNull(intent.telemetryModeEnvironment)
            assertNull(intent.manualAddContacts)
            assertNull(intent.advertisementLocationPolicy)
            assertNull(intent.multiAcks)
            val wire = radio.otherParamsWrites.single()
            assertEquals(TELEMETRY_MODE_EVERYONE, wire.telemetryModeLocation)
            assertEquals(TELEMETRY_MODE_EVERYONE, wire.telemetryModeBase)
            assertEquals(TELEMETRY_MODE_OFF, wire.telemetryModeEnvironment)
        }
    }

    @Test
    fun batteryContactsSelectionWritesOnlyBase() {
        TelemetryRadioFixture(
            base = TELEMETRY_MODE_EVERYONE,
            location = TELEMETRY_MODE_OFF,
            environment = TELEMETRY_MODE_OFF,
        ).use { radio ->
            val host = TelemetryToggleHost(
                settingsService = radio.settingsService,
                shown = otherParams(
                    base = TELEMETRY_MODE_EVERYONE,
                    location = TELEMETRY_MODE_OFF,
                    environment = TELEMETRY_MODE_OFF,
                ),
            )
            runComposeUiTest {
                lateinit var batteryLabel: String
                lateinit var contactsLabel: String
                setContent {
                    batteryLabel = stringResource(R.string.settings_telemetry_requests_header)
                    contactsLabel = stringResource(R.string.settings_telemetry_audience_contacts)
                    TelemetryToggleFrame {
                        TelemetrySettingsScreen(
                            viewModel = host.viewModel,
                            onOpenContactSharing = {},
                            modifier = pageModifier(),
                        )
                    }
                }
                onNodeWithText(batteryLabel).performClick()
                onNode(hasText(contactsLabel) and hasAnyAncestor(isPopup())).performClick()
                waitUntil(timeoutMillis = WAIT_MS) { host.named != null }
            }
            val intent = requireNotNull(host.named)
            assertEquals(TELEMETRY_MODE_TRUSTED_ONLY, intent.telemetryModeBase)
            assertNull(intent.telemetryModeLocation)
            assertNull(intent.telemetryModeEnvironment)
            assertNull(intent.manualAddContacts)
            assertNull(intent.advertisementLocationPolicy)
            assertNull(intent.multiAcks)
            val wire = radio.otherParamsWrites.single()
            assertEquals(TELEMETRY_MODE_TRUSTED_ONLY, wire.telemetryModeBase)
            assertEquals(TELEMETRY_MODE_OFF, wire.telemetryModeLocation)
            assertEquals(TELEMETRY_MODE_OFF, wire.telemetryModeEnvironment)
        }
    }

    private companion object {
        const val WAIT_MS = 5_000L
    }
}

private class TelemetryToggleHost(settingsService: SettingsService, shown: DeviceOtherParamsSnapshot) {
    var named: OtherParamsIntent? = null
    private val radioId = Uuid.normalized("B0000000-0000-0000-0000-000000000001")
    private val initialSnapshot = SettingsHubSnapshot(
        device = DeviceSettingsSnapshots(
            radio = RADIO,
            otherParams = shown,
        ),
    )

    val viewModel: AdvancedSettingsViewModel = AdvancedSettingsViewModel(
        connectionState = MutableStateFlow(RadioConnectionState.Ready("test")),
        initialSettingsState = initialSnapshot,
        settingsStateUpdates = MutableStateFlow(initialSnapshot),
        currentRadioId = { radioId },
        setNamedTelemetryMode = { intent ->
            settingsService.setNamedOtherParams(intent)
            named = intent
        },
    )
}

@Composable
private fun TelemetryToggleFrame(content: @Composable () -> Unit) {
    val lifecycleOwner = remember { TestLifecycleOwner() }
    CompositionLocalProvider(
        LocalDensity provides Density(DENSITY_ONE),
        LocalLifecycleOwner provides lifecycleOwner,
    ) {
        MaterialTheme { content() }
    }
}

private fun otherParams(base: Int, location: Int, environment: Int) = DeviceOtherParamsSnapshot(
    telemetryModeBase = base,
    telemetryModeLocation = location,
    telemetryModeEnvironment = environment,
    multiAcks = 0,
    pathHashMode = 0,
    firmwareVersion = 0,
)

private fun pageModifier() = Modifier.width(WIDTH_DP.dp).height(HEIGHT_DP.dp)

private const val DENSITY_ONE = 1f
private const val WIDTH_DP = 1024
private const val HEIGHT_DP = 768

private val RADIO = RadioDeviceSnapshot(
    frequencyKHz = 910_525L,
    bandwidthHz = 62_500L,
    spreadingFactor = 7,
    codingRate = 5,
    txPower = 22,
    maxTxPower = 30,
    firmwareVersion = 10,
    firmwareVersionString = "1.10.0",
    manufacturerName = "Test",
    buildDate = "2026-01-01",
    maxContacts = 100,
    maxChannels = 8,
    clientRepeat = false,
)

private data class SetOtherParamsWireWrite(
    val manualAddContacts: Boolean,
    val telemetryModeBase: Int,
    val telemetryModeLocation: Int,
    val telemetryModeEnvironment: Int,
    val advertLocationPolicy: Int,
    val multiAcks: Int,
)

private class TelemetryRadioFixture(base: Int, location: Int, environment: Int) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialDevice = testDeviceDto(
        id = DEVICE_ID,
        radioID = RADIO_ID,
        publicKey = PUBLIC_KEY,
        nodeName = "TelemetryRadio",
        firmwareVersion = 10,
        firmwareVersionString = "1.10.0",
        manufacturerName = "TelemetryRadio",
        frequency = 910_525,
        bandwidth = 62_500,
        spreadingFactor = 7,
        codingRate = 5,
        txPower = 22,
        maxTxPower = 30,
        telemetryModeBase = base,
        telemetryModeLoc = location,
        telemetryModeEnv = environment,
        isActive = true,
    )
    private val currentDevice = AtomicReference(initialDevice)
    private val writes = CopyOnWriteArrayList<SetOtherParamsWireWrite>()
    private val link = TestMeshLink(
        publicKey = PUBLIC_KEY,
        nodeName = "TelemetryRadio",
        firmwareVersion = 10,
        firmwareVersionString = "1.10.0",
        manufacturerName = "TelemetryRadio",
        maxChannels = 2,
    ).apply {
        commandInterceptor = { cmd, bytes ->
            when (cmd) {
                TestMeshLink.CMD_APP_START -> listOf(TestMeshLink.selfInfoFrame(currentDevice.get()))
                CMD_SET_OTHER_PARAMS -> {
                    val manual = bytes.getOrNull(1)?.toInt()?.and(0xFF) != 0
                    val tm = bytes.getOrNull(2)?.toInt()?.and(0xFF) ?: 0
                    val nextBase = tm and 0x03
                    val nextLoc = (tm ushr 2) and 0x03
                    val nextEnv = (tm ushr 4) and 0x03
                    val policy = bytes.getOrNull(3)?.toInt()?.and(0xFF) ?: 0
                    val acks = bytes.getOrNull(4)?.toInt()?.and(0xFF) ?: currentDevice.get().multiAcks
                    currentDevice.updateAndGet {
                        it.copy(
                            manualAddContacts = manual,
                            telemetryModeBase = nextBase,
                            telemetryModeLoc = nextLoc,
                            telemetryModeEnv = nextEnv,
                            advertLocationPolicy = policy,
                            multiAcks = acks,
                        )
                    }
                    writes += SetOtherParamsWireWrite(
                        manualAddContacts = manual,
                        telemetryModeBase = nextBase,
                        telemetryModeLocation = nextLoc,
                        telemetryModeEnvironment = nextEnv,
                        advertLocationPolicy = policy,
                        multiAcks = acks,
                    )
                    listOf(byteArrayOf(TestMeshLink.RESP_OK))
                }
                else -> null
            }
        }
    }
    private val runtime = TestRustRuntime(
        prefix = "mc1-telemetry-toggle-",
        initialDevices = listOf(initialDevice),
    )
    private val manager = AndroidRadioTransport(
        scope = scope,
        links = meshLinkFactory(
            ble = { error("unexpected BLE") },
            wifi = { _, _, _ -> link },
        ),
        nowEpochSeconds = { 1_700_000_000.0 },
        rustHostProvider = runtime.hostProvider,
        rustBridgeProvider = runtime.bridgeProvider,
    )

    val otherParamsWrites: List<SetOtherParamsWireWrite> get() = writes
    val settingsService: SettingsService

    init {
        runBlocking { manager.connectWifi("127.0.0.1", 5000) }
        settingsService = checkNotNull(manager.services?.settingsService)
    }

    override fun close() {
        scope.cancel()
        runtime.close()
    }

    private companion object {
        const val CMD_SET_OTHER_PARAMS = 0x26
        val RADIO_ID = Uuid.normalized("B0000000-0000-0000-0000-000000000001")
        val DEVICE_ID = Uuid.normalized("B0000000-0000-0000-0000-000000000011")
        val PUBLIC_KEY = ByteArray(32) { 0x42 }
    }
}
