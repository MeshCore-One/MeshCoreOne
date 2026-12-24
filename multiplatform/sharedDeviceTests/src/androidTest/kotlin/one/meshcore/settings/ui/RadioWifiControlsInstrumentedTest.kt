package one.meshcore.settings.ui

import android.os.ParcelFileDescriptor
import android.util.Base64
import android.view.KeyEvent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.ConnectionSettingsSnapshot
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.TransportType
import one.meshcore.connection.meshLinkFactory
import one.meshcore.core.resources.R
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.settings.RadioWifiStateStore
import one.meshcore.settings.RadioWifiViewModel
import one.meshcore.settings.SettingsService
import one.meshcore.settings.noteSessionReadiness
import one.meshcore.testing.testDeviceDto
import one.meshcore.transport.MeshLink
import one.meshcore.transport.MeshLinkListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class RadioWifiControlsInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()
    private lateinit var fixture: RadioWifiControlsFixture
    private val copy = mutableMapOf<String, String>()
    private var mounted by mutableStateOf(true)
    private var dark by mutableStateOf(false)
    private var largeFont by mutableStateOf(false)

    @Test
    fun wifiSaveRequiresConfirmationAndPreservesCapturedEditor() = withFixture(TransportType.WIFI) {
        capture("wifi-controls-light")
        openNetwork()
        compose.onNodeWithContentDescription(copy.getValue("show")).performTouchInput { click() }
        compose.onNodeWithContentDescription(copy.getValue("hide")).assertIsDisplayed()
        compose.onNodeWithContentDescription(copy.getValue("hide")).performTouchInput { click() }
        compose.onNode(hasSetTextAction() and hasText(copy.getValue("name"))).performTextReplacement(NEW_SSID)
        compose.onNodeWithText(copy.getValue("save")).performScrollTo().performTouchInput { click() }
        compose.onNodeWithText(copy.getValue("saveTitle")).assertIsDisplayed()
        compose.runOnIdle { assertTrue(fixture.session.writes().isEmpty()) }
        capture("wifi-save-warning")
        alertButton("cancel", "saveTitle").performTouchInput { click() }
        compose.runOnIdle { assertTrue(fixture.session.writes().isEmpty()) }
        compose.onNodeWithText(copy.getValue("save")).performScrollTo().performTouchInput { click() }
        alertButton("save", "saveTitle").performTouchInput { click() }
        compose.waitUntil(WAIT_MS) { !fixture.model.state.value.editorOpen }
        compose.runOnIdle {
            assertEquals(listOf("set wifi.ssid $NEW_SSID"), fixture.session.writes())
            assertEquals(NEW_SSID, fixture.model.state.value.networkName)
            assertTrue(fixture.model.state.value.rebootPending)
        }
        capture("wifi-save-applied")
    }

    @Test
    fun clearRebootAndFailureUseNativeConfirmation() = withFixture {
        compose.runOnIdle { dark = true }
        capture("radio-controls-dark")
        compose.onNode(hasText(copy.getValue("enabled")) and isToggleable()).assertIsOn().performTouchInput { click() }
        compose.waitUntil(WAIT_MS) { !fixture.model.state.value.wifiEnabled }
        compose.onNode(hasText(copy.getValue("enabled")) and isToggleable()).assertIsOff()
        compose.onNodeWithText(copy.getValue("clear")).performScrollTo().performTouchInput { click() }
        alertButton("cancel", "clearTitle").performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf("set wifi.enabled 0"), fixture.session.writes()) }
        compose.onNodeWithText(copy.getValue("clear")).performTouchInput { click() }
        capture("clear-confirmation-dark")
        alertButton("clear", "clearTitle").performTouchInput { click() }
        compose.waitUntil(WAIT_MS) { fixture.model.state.value.networkName == null }
        compose.onNodeWithText(copy.getValue("clear")).assertIsNotEnabled()
        compose.onNodeWithText(copy.getValue("reboot")).performScrollTo().performTouchInput { click() }
        alertButton("cancel", "rebootTitle").performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(0, fixture.rebootCount)
            fixture.rebootError = MeshBridgeException(BridgeErrorCode.CONNECTION_LOST, "synthetic reset")
        }
        compose.onNodeWithText(copy.getValue("reboot")).performTouchInput { click() }
        alertButton("rebootConfirm", "rebootTitle").performTouchInput { click() }
        compose.waitUntil(WAIT_MS) { !fixture.model.state.value.isBusy }
        compose.runOnIdle {
            assertEquals(1, fixture.rebootCount)
            assertEquals(null, fixture.model.state.value.errorMessage)
            fixture.rebootError = MeshBridgeException(BridgeErrorCode.DEVICE_ERROR, "synthetic rejection")
        }
        compose.onNodeWithText(copy.getValue("reboot")).performTouchInput { click() }
        alertButton("rebootConfirm", "rebootTitle").performTouchInput { click() }
        compose.onNodeWithText(RadioWifiControlsFixture.SYNTHETIC_ERROR).assertIsDisplayed()
        compose.onAllNodesWithText(RadioWifiControlsFixture.SYNTHETIC_ERROR).assertCountEquals(1)
        capture("reboot-error-dark")
        alertButton("ok", "errorTitle").performTouchInput { click() }
        compose.runOnIdle { assertEquals(null, fixture.model.state.value.errorMessage) }
    }

    @Test
    fun pendingSaveSurvivesUnmountAndBlocksBackUntilSettled() = withFixture {
        compose.runOnIdle { largeFont = true }
        capture("radio-controls-large-font")
        openNetwork()
        compose.onNode(hasSetTextAction() and hasText(copy.getValue("name"))).performTextReplacement(NEW_SSID)
        compose.runOnIdle { fixture.session.heldCommand = "set wifi.ssid $NEW_SSID" }
        compose.onNodeWithText(copy.getValue("save")).performScrollTo().performTouchInput { click() }
        compose.waitUntil(WAIT_MS) { fixture.session.entered.isCompleted }
        compose.onNodeWithText(copy.getValue("save")).assertIsNotEnabled()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(fixture.model.state.value.editorOpen) }
        capture("pending-save-first-back-large-font")
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(fixture.model.state.value.editorOpen) }
        capture("pending-save-second-back-large-font")
        compose.runOnIdle { mounted = false }
        compose.onNodeWithText(HIDDEN).assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(fixture.model.state.value.isWriting)
            fixture.session.release.complete(Unit)
        }
        compose.waitUntil(WAIT_MS) { !fixture.model.state.value.isWriting }
        compose.runOnIdle {
            mounted = true
            assertFalse(fixture.model.state.value.editorOpen)
            assertEquals(listOf("set wifi.ssid $NEW_SSID"), fixture.session.writes())
        }
        compose.onNodeWithText(NEW_SSID).assertIsDisplayed()
        capture("remounted-after-save-large-font")
    }

    private fun withFixture(transport: TransportType = TransportType.BLUETOOTH, block: () -> Unit) {
        fixture = RadioWifiControlsFixture(transport)
        try {
            compose.setContent {
                copy["enabled"] = stringResource(R.string.settings_radio_wi_fi_enabled)
                copy["network"] = stringResource(R.string.settings_radio_wi_fi_network)
                copy["name"] = stringResource(R.string.settings_radio_wi_fi_network_name)
                copy["show"] = stringResource(R.string.settings_radio_wi_fi_show_password)
                copy["hide"] = stringResource(R.string.settings_radio_wi_fi_hide_password)
                copy["save"] = stringResource(R.string.localizable_common_save)
                copy["cancel"] = stringResource(R.string.localizable_common_cancel)
                copy["clear"] = stringResource(R.string.settings_radio_wi_fi_clear)
                copy["clearTitle"] = stringResource(R.string.settings_radio_wi_fi_alert_clear_title)
                copy["reboot"] = stringResource(R.string.settings_radio_wi_fi_reboot_to_apply)
                copy["rebootTitle"] = stringResource(R.string.settings_radio_wi_fi_alert_reboot_title)
                copy["rebootConfirm"] = stringResource(R.string.settings_device_actions_alert_reboot_confirm)
                copy["saveTitle"] = stringResource(R.string.settings_radio_wi_fi_alert_save_title)
                copy["ok"] = stringResource(R.string.chats_common_ok)
                copy["errorTitle"] = stringResource(R.string.settings_alert_error_title)
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, if (largeFont) 1.5f else 1f)) {
                    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            Column {
                                if (mounted) {
                                    ConnectionWifiLinkScreen(
                                        snapshot = fixture.snapshot,
                                        onSaveWifi = { _, _ -> },
                                        radioWifiViewModel = fixture.model,
                                    )
                                    RadioWifiDialogHost(fixture.model)
                                } else {
                                    Text(HIDDEN)
                                }
                            }
                        }
                    }
                }
            }
            compose.runOnIdle { fixture.load() }
            compose.waitUntil(WAIT_MS) { fixture.model.canEditNetwork }
            block()
        } finally {
            fixture.session.release.complete(Unit)
            fixture.close()
        }
    }

    private fun openNetwork() {
        compose.onNodeWithText(copy.getValue("network"))
            .performScrollTo()
            .performTouchInput { click() }
        compose.waitUntil(WAIT_MS) { fixture.model.state.value.editorOpen && !fixture.model.state.value.isBusy }
    }

    private fun alertButton(label: String, title: String) = compose.onNode(
        hasText(
            copy.getValue(label),
        ) and hasAnyAncestor(isDialog() and hasAnyDescendant(hasText(copy.getValue(title)))),
    )

    private fun capture(name: String) {
        Class.forName("androidx.test.espresso.Espresso").getMethod("closeSoftKeyboard").invoke(null)
        compose.waitForIdle()
        val directory = InstrumentationRegistry.getArguments().getString("radioWifiEvidenceDirectory")
            ?: return
        require(directory.matches(Regex("/data/local/tmp/mc1-radio-wifi-[a-zA-Z0-9-]+")))
        require(name.matches(Regex("[a-zA-Z0-9-]+")))
        val hierarchy = compose.onAllNodes(isRoot(), useUnmergedTree = true).printToString(maxDepth = Int.MAX_VALUE)
        val encoded = Base64.encodeToString(hierarchy.toByteArray(), Base64.NO_WRAP)
        check(shell("sh $directory/capture.sh $name $encoded").trim() == "captured")
    }

    private fun shell(command: String): String {
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val NEW_SSID = "Fixture Updated"
        const val HIDDEN = "Synthetic fixture temporarily hidden"
    }
}

internal class RadioWifiControlsFixture(val transport: TransportType = TransportType.BLUETOOTH) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wifiStateStore = RadioWifiStateStore()
    var rebootCount = 0
    var rebootError: MeshBridgeException? = null
    val session = RadioWifiControlsSession(
        scope = ioScope,
        onReboot = {
            rebootCount++
            rebootError?.let { err ->
                if (err.code == BridgeErrorCode.CONNECTION_LOST) null else 0x05.toByte()
            }
        },
    )
    private val runtime = TestRustRuntime(
        prefix = "mc1-radio-wifi-controls-",
        initialDevices = listOf(
            testDeviceDto(
                id = DEVICE_ID,
                radioID = RADIO_ID,
                publicKey = RADIO_PK,
                nodeName = "ControlsWifiRadio",
                firmwareVersion = 14,
                firmwareVersionString = "1.14.0",
                isActive = true,
            ),
        ),
    )
    private val manager = AndroidRadioTransport(
        scope = ioScope,
        links = meshLinkFactory(
            ble = { error("unexpected BLE") },
            wifi = { _, _, _ -> session },
        ),
        nowEpochSeconds = { 1_700_000_000.0 },
        radioWifiStateStore = wifiStateStore,
        utcOffsetSeconds = { 0 },
        rustHostProvider = runtime.hostProvider,
        rustBridgeProvider = runtime.bridgeProvider,
    )
    private val service: SettingsService

    init {
        runBlocking {
            manager.connectWifi("127.0.0.1", 5000)
            withTimeoutOrNull(TZ_SYNC_WAIT_MS) { session.tzSyncSeen.await() }
        }
        service = SettingsService(
            firmwareVersionProvider = { 14 },
            engine = runtime.host,
            radioIdProvider = { RADIO_ID },
            radioWifiStateStore = wifiStateStore,
        )
    }

    val model = RadioWifiViewModel(
        dependencies = RadioWifiViewModel.Dependencies(
            settingsService = { service },
            radioId = { RADIO_ID },
            connectionState = { RadioConnectionState.Ready("127.0.0.1:5000") },
            transport = { transport },
            errorText = { SYNTHETIC_ERROR },
        ),
        stateStore = wifiStateStore,
    )
    val snapshot = ConnectionSettingsSnapshot(
        transportType = transport,
        blePin = ConnectionSettingsSnapshot.BLE_PIN_FIRMWARE_DEFAULT,
        wifiHost = PHONE_HOST,
        wifiPort = 4403,
        hasBluetoothMethod = true,
        hasWifiMethod = true,
        bluetoothHandle = "synthetic-radio-handle",
    )

    fun load() {
        scope.launch { model.noteSessionReadiness() }
    }

    fun close() {
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        ioScope.cancel()
        runtime.close()
    }

    companion object {
        const val PHONE_HOST = "10.0.0.5"
        const val SYNTHETIC_ERROR = "Synthetic radio Wi-Fi error"
        val RADIO_ID = Uuid.normalized("A0000000-0000-0000-0000-000000000099")
        private val DEVICE_ID = Uuid.normalized("A0000000-0000-0000-0000-000000000098")
        private val RADIO_PK = ByteArray(32) { 0x62 }
        private const val TZ_SYNC_WAIT_MS = 1_000L
    }
}

internal class RadioWifiControlsSession(private val scope: CoroutineScope, private val onReboot: () -> Byte?) :
    MeshLink {
    private val connected = AtomicBoolean(false)
    private val listenerRef = AtomicReference<MeshLinkListener?>(null)
    private val unixSecs: UInt = 1_700_000_000u
    private val recorded = mutableListOf<String>()
    val tzSyncSeen = CompletableDeferred<Unit>()
    var ssid = "Fixture Network"
    var password = "test-only-password"
    var enabled = true
    var heldCommand: String? = null
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()

    override val isConnected: Boolean get() = connected.get()

    override fun setListener(listener: MeshLinkListener?) {
        listenerRef.set(listener)
    }

    override suspend fun connect() {
        connected.set(true)
    }

    override suspend fun disconnect() {
        connected.set(false)
    }

    fun writes(): List<String> = synchronized(recorded) { recorded.filter { it.startsWith("set ") } }

    override suspend fun writeFrame(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return true
        val cmd = bytes[0].toInt() and 0xFF
        when (cmd) {
            0x42 -> {
                val raw = bytes.copyOfRange(1, bytes.size).decodeToString().trimStart(' ')
                val pipe = raw.indexOf('|')
                val (prefix, body) = if (pipe == 2) {
                    raw.substring(0, 3) to raw.substring(3).trim()
                } else {
                    "" to raw.trim()
                }
                scope.launch {
                    val replyText = handleCli(body)
                    listenerRef.get()?.onReceived(byteArrayOf(0x1D) + (prefix + replyText).encodeToByteArray())
                }
                return true
            }
            0x13 -> {
                val errorCode = onReboot()
                val reply = if (errorCode != null) byteArrayOf(0x01, errorCode) else byteArrayOf(0x00)
                listenerRef.get()?.onReceived(reply)
                return true
            }
        }
        val replies = when (cmd) {
            0x01 -> listOf(buildSelfInfo())
            0x16 -> listOf(buildDeviceInfo())
            0x05 -> listOf(byteArrayOf(0x09) + leU32(unixSecs))
            0x17 -> listOf(byteArrayOf(0x01, 0x01))
            0x04 -> listOf(byteArrayOf(0x02, 0, 0, 0, 0), byteArrayOf(0x04) + leU32(unixSecs))
            0x1F -> {
                val idx = if (bytes.size > 1) bytes[1] else 0
                if (idx == 0.toByte()) {
                    listOf(buildChannelInfo(0, "Public", ByteArray(16) { 0x11 }))
                } else {
                    listOf(buildChannelInfo(idx, "", ByteArray(16)))
                }
            }
            0x0A -> listOf(byteArrayOf(0x0A))
            0x14 -> listOf(byteArrayOf(0x0C) + leU16(4_050u))
            0x38 -> listOf(byteArrayOf(0x18, 0x00) + leU16(4_050u) + leU32(600u) + leU16(0u) + byteArrayOf(0x00))
            else -> listOf(byteArrayOf(0x00))
        }
        replies.forEach { listenerRef.get()?.onReceived(it) }
        return true
    }

    private suspend fun handleCli(command: String): String {
        if (command == "get tz.offset") {
            tzSyncSeen.complete(Unit)
            return "> 0"
        }
        if (command.startsWith("set tz.offset ")) return "OK"
        synchronized(recorded) { recorded += command }
        if (command == heldCommand) {
            entered.complete(Unit)
            release.await()
        }
        return when {
            command == "get wifi.enabled" -> if (enabled) "> 1" else "> 0"
            command == "get wifi.ssid" -> "> ${ssid.ifEmpty { "(not set)" }}"
            command == "get wifi.status" -> "> connected"
            command == "get wifi.ip" -> "> 10.0.0.8"
            command == "get wifi.pwd" -> "> $password"
            command == "set wifi.enabled 0" -> {
                enabled = false
                "OK"
            }
            command == "set wifi.enabled 1" -> {
                enabled = true
                "OK"
            }
            command == "set wifi.clear" -> {
                ssid = ""
                password = ""
                "OK"
            }
            command.startsWith("set wifi.ssid ") -> {
                ssid = command.removePrefix("set wifi.ssid ")
                "OK"
            }
            command.startsWith("set wifi.pwd ") -> {
                password = command.removePrefix("set wifi.pwd ")
                "OK"
            }
            else -> error("Unexpected synthetic fixture command: $command")
        }
    }

    private fun buildSelfInfo(): ByteArray {
        val nameBytes = "ControlsWifiRadio".encodeToByteArray()
        val out = ArrayList<Byte>(64 + nameBytes.size)
        out.add(0x05)
        out.add(0x01)
        out.add(20)
        out.add(22)
        ByteArray(32) { 0x62 }.forEach(out::add)
        repeat(12) { out.add(0) }
        leU32(915_000u).forEach(out::add)
        leU32(250_000u).forEach(out::add)
        out.add(10)
        out.add(5)
        nameBytes.forEach(out::add)
        return out.toByteArray()
    }

    private fun buildDeviceInfo(): ByteArray {
        val out = ArrayList<Byte>(80)
        out.add(0x0D)
        out.add(14)
        out.add(50)
        out.add(2)
        leU32(123_456u).forEach(out::add)
        fun appendPadded(s: String, len: Int) {
            val raw = s.encodeToByteArray()
            val take = minOf(raw.size, len)
            for (i in 0 until take) out.add(raw[i])
            repeat(len - take) { out.add(0) }
        }
        appendPadded("2026-01-01", 12)
        appendPadded("ControlsWifiRadio", 40)
        appendPadded("1.14.0", 20)
        return out.toByteArray()
    }

    private fun buildChannelInfo(index: Byte, name: String, secret: ByteArray): ByteArray {
        val out = ArrayList<Byte>(50)
        out.add(0x12)
        out.add(index)
        val raw = name.encodeToByteArray()
        val take = minOf(raw.size, 32)
        for (i in 0 until take) out.add(raw[i])
        repeat(32 - take) { out.add(0) }
        secret.forEach(out::add)
        return out.toByteArray()
    }

    private fun leU32(v: UInt): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()

    private fun leU16(v: UShort): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
}
