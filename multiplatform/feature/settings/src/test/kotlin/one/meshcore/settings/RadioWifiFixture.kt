package one.meshcore.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.TransportType
import one.meshcore.connection.meshLinkFactory
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testDeviceDto
import java.util.concurrent.CopyOnWriteArrayList

class RadioWifiFixture(private val firmwareVersion: Int = 14) : AutoCloseable {
    val commands = CopyOnWriteArrayList<String>()
    var readValues = mutableMapOf(
        RadioCliKey.WIFI_ENABLED to "1",
        RadioCliKey.WIFI_SSID to " Field ",
        RadioCliKey.WIFI_STATUS to " connected ",
        RadioCliKey.WIFI_IP to "192.0.2.8",
        RadioCliKey.WIFI_PASSWORD to "secret",
    )
    var handler: (suspend (String) -> String)? = null
    var failureOn: String? = null
    var reboots = 0
    var rebootFailure: Throwable? = null

    var radioId: Uuid? = DEFAULT_RADIO_ID
    var readiness: RadioConnectionState = RadioConnectionState.Ready("test")
    var transport = TransportType.BLUETOOTH
    var errorText: suspend (Throwable) -> String = { "localized failure" }

    private val wifiStateStore = RadioWifiStateStore()
    private val sessions = mutableListOf<ConnectedRadioSession>()

    var service: SettingsService? = openConnectedSession(firmwareVersion)
    var serviceProvider: () -> SettingsService? = { service }

    val model = RadioWifiViewModel(
        dependencies = RadioWifiViewModel.Dependencies(
            settingsService = { serviceProvider() },
            radioId = { radioId },
            connectionState = { readiness },
            transport = { transport },
            errorText = { errorText(it) },
        ),
        stateStore = wifiStateStore,
    )

    fun reply(command: String): String = if (command.startsWith("get ")) {
        readValues[command.removePrefix("get ")]?.let { "> $it" } ?: "Unknown command"
    } else {
        "OK"
    }

    fun replaceService() {
        radioId = Uuid.random()
        service = openConnectedSession(RADIO_CLI_MIN_FIRMWARE_VERSION)
    }

    override fun close() {
        sessions.forEach(ConnectedRadioSession::close)
        sessions.clear()
    }

    private fun openConnectedSession(fw: Int): SettingsService {
        val linkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tzSyncSeen = CompletableDeferred<Unit>()
        val radioLink = TestMeshLink(
            publicKey = RADIO_PUBLIC_KEY,
            nodeName = "WifiFixtureRadio",
            firmwareVersion = fw,
            firmwareVersionString = "1.$fw.0",
            manufacturerName = "WifiFixtureRadio",
            maxChannels = 2,
        )
        radioLink.commandInterceptor = { cmd, frame ->
            when (cmd) {
                TestMeshLink.CMD_RUN_CLI -> {
                    val raw = frame.copyOfRange(1, frame.size).decodeToString().trimStart(' ')
                    val pipe = raw.indexOf('|')
                    val (prefix, body) = if (pipe == 2) {
                        raw.substring(0, 3) to raw.substring(3).trim()
                    } else {
                        "" to raw.trim()
                    }
                    linkScope.launch {
                        val replyFrame = when {
                            body == "get tz.offset" -> {
                                tzSyncSeen.complete(Unit)
                                byteArrayOf(TestMeshLink.RESP_CLI_REPLY) + (prefix + "> 0").encodeToByteArray()
                            }
                            body.startsWith("set tz.offset ") ->
                                byteArrayOf(TestMeshLink.RESP_CLI_REPLY) + (prefix + "OK").encodeToByteArray()
                            else -> {
                                commands += body
                                if (body == failureOn) {
                                    byteArrayOf(TestMeshLink.RESP_ERR, 0x05)
                                } else {
                                    val text = handler?.invoke(body) ?: reply(body)
                                    byteArrayOf(TestMeshLink.RESP_CLI_REPLY) + (prefix + text).encodeToByteArray()
                                }
                            }
                        }
                        radioLink.pushFrame(replyFrame)
                    }
                    emptyList()
                }
                TestMeshLink.CMD_REBOOT -> {
                    reboots++
                    val err = rebootFailure
                    if (err != null && !(err is MeshBridgeException && err.code == BridgeErrorCode.CONNECTION_LOST)) {
                        listOf(byteArrayOf(TestMeshLink.RESP_ERR, 0x05))
                    } else {
                        listOf(byteArrayOf(TestMeshLink.RESP_OK))
                    }
                }
                else -> null
            }
        }
        val runtime = TestRustRuntime(
            prefix = "mc1-radio-wifi-fixture-",
            initialDevices = listOf(
                testDeviceDto(
                    id = DEFAULT_DEVICE_ID,
                    radioID = DEFAULT_RADIO_ID,
                    publicKey = RADIO_PUBLIC_KEY,
                    nodeName = "WifiFixtureRadio",
                    firmwareVersion = fw,
                    firmwareVersionString = "1.$fw.0",
                    isActive = true,
                ),
            ),
        )
        val manager = AndroidRadioTransport(
            scope = managerScope,
            links = meshLinkFactory(
                ble = { error("unexpected BLE") },
                wifi = { _, _, _ -> radioLink },
            ),
            nowEpochSeconds = { 1_700_000_000.0 },
            radioWifiStateStore = wifiStateStore,
            utcOffsetSeconds = { 0 },
            rustHostProvider = runtime.hostProvider,
            rustBridgeProvider = runtime.bridgeProvider,
        )
        val session = ConnectedRadioSession(linkScope, managerScope, runtime)
        sessions += session
        runBlocking {
            manager.connectWifi("127.0.0.1", 5000)
            if (fw >= RADIO_CLI_MIN_FIRMWARE_VERSION) {
                withTimeoutOrNull(TZ_SYNC_WAIT_MS) { tzSyncSeen.await() }
            }
        }
        return SettingsService(
            firmwareVersion = fw,
            engine = runtime.host,
            radioIdProvider = { radioId },
            rebootRadio = {
                reboots++
                rebootFailure?.let { throw it }
            },
            radioWifiStateStore = wifiStateStore,
        )
    }

    private class ConnectedRadioSession(
        private val linkScope: CoroutineScope,
        private val managerScope: CoroutineScope,
        private val runtime: TestRustRuntime,
    ) : AutoCloseable {
        override fun close() {
            linkScope.cancel()
            managerScope.cancel()
            runtime.close()
        }
    }

    private companion object {
        val DEFAULT_RADIO_ID = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
        val DEFAULT_DEVICE_ID = Uuid.normalized("A0000000-0000-0000-0000-000000000011")
        val RADIO_PUBLIC_KEY = ByteArray(32) { 0x61 }
        const val TZ_SYNC_WAIT_MS = 1_000L
        const val RADIO_CLI_MIN_FIRMWARE_VERSION = 14
    }
}
