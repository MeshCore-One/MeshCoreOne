package one.meshcore.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.meshcore.DeviceCapabilities
import one.meshcore.meshcore.SelfInfo
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.remotenode.CLIOutputType
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.testing.testContactDto
import one.meshcore.tools.ui.CliEscapeAction
import one.meshcore.tools.ui.ToolsCliState
import one.meshcore.tools.ui.cliEscapeAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration

private const val FLOOD_SENTINEL = 0xFF
private val TEST_RADIO_ID = Uuid.normalized("A0000000-0000-0000-0000-000000000001")

class ToolsCliSessionTest {
    @Test
    fun cancelWhileIdleIsNoOp() = runTest {
        val session = emptySession()
        val before = session.outputLines.size
        session.cancelCurrentCommand()
        assertFalse(session.isWaitingForResponse)
        assertEquals(before, session.outputLines.size)
    }

    @Test
    fun cancelCurrentCommandClearsArmedPasswordPromptAndPreventsPasswordLeak() = runTest {
        val bridge = FakeRemoteBridge(storedPassword = null)
        val session = ToolsCliSession(
            deviceName = "Radio",
            messages = toolsCliTestMessages(),
            fetchContacts = { listOf(contact("R1", ContactType.REPEATER)) },
            fetchChannels = { emptyList() },
            options = ToolsCliSession.Options(remote = bridge, local = FakeLocalBridge()),
        )
        session.executeCommand("login R1")
        assertTrue(session.hasPendingPrompt)
        assertEquals("Password: ", session.promptText)

        session.cancelCurrentCommand()

        assertFalse(session.hasPendingPrompt)
        assertEquals("Radio> ", session.promptText)
        assertEquals(CLIOutputType.ERROR, session.outputLines.last().type)
        assertEquals("Command cancelled", session.outputLines.last().text)

        session.executeCommand("help")
        assertNull(bridge.loginPassword)
        assertTrue(session.outputLines.any { it.text.contains("Available") })
    }

    @Test
    fun cliEscapeActionCancelsWhenPendingPromptOrWaiting() {
        assertEquals(CliEscapeAction.CLEAR_TAB, cliEscapeAction(ToolsCliState(tabSuggestions = listOf("a", "b"))))
        assertEquals(CliEscapeAction.CANCEL, cliEscapeAction(ToolsCliState(isWaitingForResponse = true)))
        assertEquals(CliEscapeAction.CANCEL, cliEscapeAction(ToolsCliState(hasPendingPrompt = true)))
        assertEquals(CliEscapeAction.DISMISS, cliEscapeAction(ToolsCliState()))
    }

    @Test
    fun helpClearUnknownNodesChannelsAndSessionList() = runTest {
        val contacts = listOf(
            contact("Alice", ContactType.CHAT),
            contact("Fire-RPT-1", ContactType.REPEATER).copy(nickname = "Hilltop"),
            contact("RoomA", ContactType.ROOM),
        )
        val channels = listOf(channel(2, "beta"), channel(0, "public"), channel(1, ""))
        val session = ToolsCliSession(
            deviceName = "Radio",
            messages = toolsCliTestMessages(),
            fetchContacts = { contacts },
            fetchChannels = { channels },
        )
        session.executeCommand("help")
        assertTrue(session.outputLines.any { it.text.contains("Local radio commands:") })
        assertTrue(session.outputLines.none { it.text.contains("Repeater commands:") })
        session.executeCommand("clear")
        assertTrue(session.outputLines.isEmpty())

        session.executeCommand("foobar")
        assertEquals(CLIOutputType.ERROR, session.outputLines.last().type)

        session.executeCommand("nodes")
        val nodeLines = session.outputLines.map { it.text }
        assertTrue(nodeLines.any { it.contains("Nodes (2)") })
        assertTrue(nodeLines.any { it.contains("Fire-RPT-1") && it.contains("Repeater") })
        assertTrue(nodeLines.any { it.contains("RoomA") && it.contains("Room") })
        assertTrue(nodeLines.none { it.contains("Alice") || it.contains("Hilltop") })

        session.executeCommand("channels")
        val chanLines = session.outputLines.map { it.text }
        assertTrue(chanLines.any { it.contains("Channels (3)") })
        assertTrue(chanLines.any { it.contains("[0] public") })
        assertTrue(chanLines.any { it.contains("[1] (empty)") })
        assertTrue(chanLines.any { it.contains("[2] beta") })

        session.executeCommand("session list")
        assertTrue(session.outputLines.any { it.text.contains("Radio") && it.text.contains("local") })
    }

    @Test
    fun remoteLoginPassthroughShortcutsRebootTimeoutAndLogout() = runTest {
        val nicknamed = contact("Fire-RPT-1", ContactType.REPEATER).copy(nickname = "Hilltop")
        val bridge = FakeRemoteBridge(timeoutCommandPrefix = "reboot", rawReply = { "ver 1.0" })
        val session = ToolsCliSession(
            deviceName = "Radio",
            messages = toolsCliTestMessages(),
            fetchContacts = { listOf(nicknamed) },
            fetchChannels = { emptyList() },
            options = ToolsCliSession.Options(remote = bridge),
        )
        session.executeCommand("login Hilltop")
        assertEquals(CLIOutputType.ERROR, session.outputLines.last().type)

        session.executeCommand("login Fire-RPT-1")
        assertTrue(session.outputLines.any { it.text.contains("Logged in to") && it.text.contains("Fire-RPT-1") })
        assertFalse(session.isLocalSession)

        session.executeCommand("help")
        assertTrue(session.outputLines.any { it.text.contains("Repeater commands:") })

        session.executeCommand("ver")
        assertTrue(bridge.commands.contains("ver"))
        assertEquals("ver 1.0", session.outputLines.last().text)

        session.executeCommand("reboot")
        assertEquals(CLIOutputType.SUCCESS, session.outputLines.last().type)
        assertTrue(session.outputLines.last().text.contains("Reboot command sent"))

        session.executeCommand("s1")
        assertTrue(session.isLocalSession)
        session.executeCommand("s2")
        assertFalse(session.isLocalSession)

        session.executeCommand("logout")
        assertTrue(session.isLocalSession)
        assertTrue(session.outputLines.any { it.text.contains("Logged out") })
    }

    @Test
    fun emptyPasswordCancelsLoginAndCountdownReplacesPrompt() = runTest {
        val bridge = FakeRemoteBridge(storedPassword = null)
        val session = ToolsCliSession(
            deviceName = "Radio",
            messages = toolsCliTestMessages(),
            fetchContacts = { listOf(contact("R1", ContactType.REPEATER)) },
            fetchChannels = { emptyList() },
            options = ToolsCliSession.Options(remote = bridge),
        )
        session.startCountdown(8)
        assertEquals("Logging in... (8s)", session.promptText)
        session.tickCountdown()
        assertEquals("Logging in... (7s)", session.promptText)
        session.stopCountdown()
        assertEquals("disconnected> ", session.promptText)

        session.executeCommand("login R1")
        assertEquals("Password: ", session.promptText)
        session.executeCommand("")
        assertEquals(CLIOutputType.ERROR, session.outputLines.last().type)

        session.executeCommand("help")
        assertNull(bridge.loginPassword)
        assertTrue(session.outputLines.any { it.text.contains("Available") })
    }

    @Test
    fun completionCatalogGhostTextTabCyclingAndHistoryCaps() = runTest {
        val contacts = mutableListOf(contact("R1", ContactType.REPEATER))
        val bridge = FakeLocalBridge().apply { customVars["gpsMode"] = "1" }
        val session = ToolsCliSession(
            deviceName = "Radio",
            messages = toolsCliTestMessages(),
            fetchContacts = { contacts.toList() },
            fetchChannels = { emptyList() },
            options = ToolsCliSession.Options(local = bridge),
        )
        session.refreshCompletionCatalog()
        session.setInput("get gp")
        session.tabComplete()
        assertEquals("get gpsMode ", session.currentInput)

        contacts += contact("R2", ContactType.REPEATER)
        session.refreshCompletionCatalog()
        session.setInput("login R")
        session.tabComplete()
        assertEquals(listOf("R1", "R2"), session.tabSuggestions)
        assertNull(session.tabSelectionIndex)
        assertFalse(session.applySelectedSuggestion())
        session.tabComplete()
        assertEquals(0, session.tabSelectionIndex)
        session.tabComplete()
        assertEquals(1, session.tabSelectionIndex)
        assertTrue(session.applySelectedSuggestion())
        assertEquals("login R2 ", session.currentInput)
        assertNull(session.tabSuggestions)

        session.setInput("session li")
        assertEquals("st", session.ghostText)
        session.acceptGhostText()
        assertEquals("session list", session.currentInput)

        session.executeCommand("first")
        session.executeCommand("second")
        session.historyUp()
        assertEquals("second", session.currentInput)
        session.historyUp()
        assertEquals("first", session.currentInput)
        session.historyDown()
        assertEquals("second", session.currentInput)

        repeat(150) { session.executeCommand("cmd$it") }
        assertEquals(100, session.commandHistory.size)
        assertEquals("cmd50", session.commandHistory.first())
        assertTrue(session.outputLines.size <= 1000)
    }

    @Test
    fun cancelledCustomVarRefreshPropagatesWhileFirmwareErrorIsSwallowed() = runTest {
        val errorSession = localSession(FakeLocalBridge(failGetCustomVarsWith = Exception("old firmware")))
        errorSession.refreshCustomVarKeys()
        assertTrue(errorSession.completionEngine.customVarKeys.isEmpty())

        val cancelled = CancellationException("stop")
        val cancelledSession = localSession(FakeLocalBridge(failGetCustomVarsWith = cancelled))
        assertSame(cancelled, assertFailsWith<CancellationException> { cancelledSession.refreshCustomVarKeys() })
    }

    @Test
    fun localRadioCommandsFormatValuesConfirmDangerousOpsAndHandleCustomVars() = runTest {
        val bridge = FakeLocalBridge(
            info = testSelfInfo().copy(
                publicKey = byteArrayOf(0xAB.toByte(), 0x01, 0xFF.toByte()).toImmutableBytes(),
                latitude = 37.774929,
                longitude = -122.41941,
            ),
            time = 1_000_000_000L,
        )
        val session = localSession(bridge)

        val expectedResponses = listOf(
            "ver" to "1.11.0 (Build: abc123)",
            "board" to "MyBoard",
            "clock" to "01:46 - 9/9/2001 UTC",
            "clock sync" to "OK - clock set: 01:46 - 9/9/2001 UTC",
            "get name" to "> Radio Node",
            "get tx" to "> 22",
            "get bat" to "> 4100 mV",
            "get radio" to "> 869.525,250,11,5",
            "get public.key" to "> AB01FF",
            "get lat" to "> 37.774929",
            "get lon" to "> -122.41941",
            "get custom" to "no custom var",
            "get _gps" to "Unknown var gps",
            "set wifi_ssid MeshNet" to "Var wifi_ssid set to MeshNet",
            "get wifi_ssid" to "> MeshNet",
            "get custom" to "1 vars\nwifi_ssid=MeshNet",
            "set tx 18" to "OK",
            "set name Field" to "OK",
            "advert" to "OK - flood advert sent",
            "advert.zerohop" to "OK - zero-hop advert sent",
            "floodadv" to "OK - flood advert sent",
        )
        for ((cmd, expected) in expectedResponses) {
            session.executeCommand(cmd)
            assertEquals(expected, lastResponse(session), "command: $cmd")
        }
        assertEquals("Field> ", session.promptText)
        assertTrue(session.completionEngine.customVarKeys.contains("wifi_ssid"))

        session.executeCommand("reboot")
        assertTrue(session.promptText.contains("confirm reboot?"))
        session.setInput("ve")
        assertEquals("", session.ghostText)
        session.tabComplete()
        assertNull(session.tabSuggestions)
        session.cancelCurrentCommand()
        assertNull(session.pendingConfirmation)
        assertFalse(bridge.calls.contains("reboot"))

        session.executeCommand("reboot")
        session.executeCommand("no")
        assertNull(session.pendingConfirmation)
        assertFalse(bridge.calls.contains("reboot"))

        session.executeCommand("reboot")
        session.executeCommand("y")
        assertNull(session.pendingConfirmation)
        assertEquals("OK - rebooting", lastResponse(session))
        assertTrue(bridge.calls.contains("reboot"))
    }

    @Test
    fun localCommandsWhileDisconnectedReportNotConnectedWithoutTouchingBridge() = runTest {
        val session = emptySession()
        val commands = listOf(
            "clock",
            "board",
            "get name",
            "set tx 20",
            "reboot",
            "get custom",
            "get gps",
            "set wifi_ssid MeshNet",
        )
        for (cmd in commands) {
            session.executeCommand(cmd)
            assertEquals(CLIOutputType.ERROR, session.outputLines.last().type, "cmd: $cmd")
            assertEquals("Not Connected", session.outputLines.last().text, "cmd: $cmd")
        }
        assertNull(session.pendingConfirmation)
    }

    @Test
    fun remoteSessionPassesLocalCommandNamesThroughInsteadOfRunningLocally() = runTest {
        val local = FakeLocalBridge()
        val remote = FakeRemoteBridge(rawReply = { "> remote:$it" })
        val session = ToolsCliSession(
            deviceName = "Radio",
            messages = toolsCliTestMessages(),
            fetchContacts = { listOf(contact("R1", ContactType.REPEATER)) },
            fetchChannels = { emptyList() },
            options = ToolsCliSession.Options(remote = remote, local = local),
        )
        session.executeCommand("login R1")
        session.executeCommand("get custom")
        session.executeCommand("get name")

        assertEquals(listOf("get custom", "get name"), remote.commands)
        assertTrue(local.calls.isEmpty())
    }

    @Test
    fun deviceErrorTranslatorOverridesRawExceptionMessage() = runTest {
        val bridge = FakeLocalBridge(failSyncClockWith = IllegalStateException("device error code=6"))
        val session = ToolsCliSession(
            deviceName = "Radio",
            messages = toolsCliTestMessages().copy(deviceErrorText = { "The radio rejected the request." }),
            fetchContacts = { emptyList() },
            fetchChannels = { emptyList() },
            options = ToolsCliSession.Options(local = bridge),
        )
        session.executeCommand("clock sync")
        assertEquals("The radio rejected the request.", session.outputLines.last().text)
    }
}

private fun localSession(bridge: FakeLocalBridge): ToolsCliSession = ToolsCliSession(
    deviceName = "Radio",
    messages = toolsCliTestMessages(),
    fetchContacts = { emptyList() },
    fetchChannels = { emptyList() },
    options = ToolsCliSession.Options(local = bridge),
)

private fun emptySession(): ToolsCliSession = ToolsCliSession(
    deviceName = "Radio",
    messages = toolsCliTestMessages(),
    fetchContacts = { emptyList() },
    fetchChannels = { emptyList() },
)

private fun lastResponse(session: ToolsCliSession): String =
    session.outputLines.last { it.type == CLIOutputType.RESPONSE }.text

private class FakeLocalBridge(
    private var info: SelfInfo = testSelfInfo(),
    private val capabilities: DeviceCapabilities = testCapabilities(),
    private var time: Long = 1_700_000_000L,
    private val battery: Int = 4100,
    private val failSyncClockWith: Throwable? = null,
    private val failGetCustomVarsWith: Throwable? = null,
    val customVars: MutableMap<String, String> = mutableMapOf(),
) : ToolsCliLocalBridge {
    val calls = mutableListOf<String>()

    override suspend fun selfInfo(): SelfInfo = info.also { calls += "selfInfo" }
    override suspend fun deviceCapabilities(): DeviceCapabilities = capabilities
    override suspend fun getTime(): Long = time
    override suspend fun syncClock(): Long {
        failSyncClockWith?.let { throw it }
        calls += "syncClock"
        return time
    }
    override suspend fun batteryMillivolts(): Int = battery
    override suspend fun setName(name: String): String {
        calls += "setName:$name"
        info = info.copy(name = name)
        return name
    }
    override suspend fun setLatitude(latitude: Double) {
        calls += "setLat:$latitude"
    }
    override suspend fun setLongitude(longitude: Double) {
        calls += "setLon:$longitude"
    }
    override suspend fun setTxPower(power: Int) {
        calls += "setTx:$power"
    }
    override suspend fun setRadio(frequencyMHz: Double, bandwidthKHz: Double, spreadingFactor: Int, codingRate: Int) {
        calls += "setRadio"
    }
    override suspend fun setFrequency(frequencyMHz: Double) {
        calls += "setFreq:$frequencyMHz"
    }
    override suspend fun setMultiAcks(value: Int) {
        calls += "setMultiAcks:$value"
    }
    override suspend fun setPathHashMode(mode: Int) {
        calls += "setPathHashMode:$mode"
    }
    override suspend fun getCustomVars(): Map<String, String> {
        failGetCustomVarsWith?.let { throw it }
        calls += "getCustomVars"
        return customVars.toMap()
    }
    override suspend fun setCustomVar(key: String, value: String): Boolean {
        calls += "setCustomVar:$key=$value"
        customVars[key] = value
        return true
    }
    override suspend fun sendAdvert(flood: Boolean) {
        calls += "advert:$flood"
    }
    override suspend fun reboot() {
        calls += "reboot"
    }
}

private class FakeRemoteBridge(
    private val timeoutCommandPrefix: String? = null,
    private val storedPassword: String? = "secret",
    private val rawReply: (String) -> String = { "> $it ok" },
) : ToolsCliRemoteBridge {
    val commands = mutableListOf<String>()
    var loginPassword: String? = null
    private val sessionId = Uuid.normalized("B0000000-0000-0000-0000-0000000000AA")

    override suspend fun radioId(): Uuid = TEST_RADIO_ID
    override suspend fun retrievePassword(publicKey: ByteArray): String? = storedPassword
    override suspend fun deletePassword(publicKey: ByteArray) = Unit
    override suspend fun storePassword(password: String, publicKey: ByteArray) = Unit
    override suspend fun createSession(radioID: Uuid, contact: ContactDto): Uuid = sessionId
    override suspend fun login(sessionID: Uuid, password: String): Boolean {
        loginPassword = password
        return true
    }
    override suspend fun logout(sessionID: Uuid) = Unit
    override suspend fun sendRawCommand(sessionID: Uuid, command: String, timeout: Duration?): String {
        commands += command
        if (timeoutCommandPrefix != null && command.startsWith(timeoutCommandPrefix)) {
            throw RemoteNodeError.Timeout
        }
        return rawReply(command)
    }
}

private fun contact(name: String, type: ContactType): ContactDto = testContactDto(
    id = Uuid.normalized("C0000000-0000-0000-0000-00000000000${type.raw}"),
    radioID = TEST_RADIO_ID,
    publicKey = ByteArray(32) { type.raw.toByte() },
    name = name,
    typeRawValue = type.raw,
    outPathLength = FLOOD_SENTINEL,
)

private fun channel(index: Int, name: String): ChannelDto = ChannelDto(
    id = Uuid.normalized("D0000000-0000-0000-0000-00000000000$index"),
    radioID = TEST_RADIO_ID,
    slotIndex = index,
    name = name,
    secret = ByteArray(16),
    isEnabled = true,
    unreadCount = 0,
)

private fun testSelfInfo(): SelfInfo = SelfInfo(
    advertisementType = 1,
    txPower = 22,
    maxTxPower = 30,
    publicKey = ByteArray(32) { 0xAB.toByte() }.toImmutableBytes(),
    latitude = 47.49,
    longitude = -120.33,
    multiAcks = 1,
    advertisementLocationPolicy = 0,
    telemetryModeEnvironment = 0,
    telemetryModeLocation = 0,
    telemetryModeBase = 0,
    manualAddContacts = false,
    radioFrequency = 869.525,
    radioBandwidth = 250.0,
    radioSpreadingFactor = 11,
    radioCodingRate = 5,
    name = "Radio Node",
)

private fun testCapabilities(): DeviceCapabilities = DeviceCapabilities(
    firmwareVersion = 7,
    maxContacts = 100,
    maxChannels = 8,
    blePin = 0,
    firmwareBuild = "abc123",
    model = "MyBoard",
    version = "1.11.0",
    clientRepeat = false,
    pathHashMode = 1,
)
