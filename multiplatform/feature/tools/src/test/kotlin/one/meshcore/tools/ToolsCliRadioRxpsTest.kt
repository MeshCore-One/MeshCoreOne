package one.meshcore.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.DeviceCapabilities
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.SelfInfo
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.remotenode.CLIOutputType
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.testing.testContactDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration

class RxLogNodeNamesTest {
    private val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000001")

    @Test
    fun emptyContactsProduceAnEmptyMap() {
        val map = buildRxLogNodeNames(emptyList())
        assertTrue(map.isEmpty())
    }

    @Test
    fun oneContactMapsOneTwoAndThreeBytePrefixes() {
        val map = buildRxLogNodeNames(
            listOf(
                contact(
                    "Alice",
                    byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()),
                ),
            ),
        )
        assertEquals("Alice", map["AA"])
        assertEquals("Alice", map["AABB"])
        assertEquals("Alice", map["AABBCC"])
    }

    @Test
    fun differentFirstBytesMapAtAllPrefixLengths() {
        val map = buildRxLogNodeNames(
            listOf(
                contact(
                    "Alice",
                    byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()),
                ),
                contact(
                    "Bob",
                    byteArrayOf(0x11, 0x22, 0x33, 0x44),
                ),
            ),
        )
        assertEquals("Alice", map["AA"])
        assertEquals("Bob", map["11"])
        assertEquals("Alice", map["AABB"])
        assertEquals("Bob", map["1122"])
        assertEquals("Alice", map["AABBCC"])
        assertEquals("Bob", map["112233"])
    }

    @Test
    fun sharedFirstByteOmitsOneByteAndMapsLongerPrefixes() {
        val map = buildRxLogNodeNames(
            listOf(
                contact(
                    "Alice",
                    byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()),
                ),
                contact(
                    "Bob",
                    byteArrayOf(0xAA.toByte(), 0x22, 0x33, 0x44),
                ),
            ),
        )
        assertFalse(map.containsKey("AA"))
        assertEquals("Alice", map["AABB"])
        assertEquals("Bob", map["AA22"])
        assertEquals("Alice", map["AABBCC"])
        assertEquals("Bob", map["AA2233"])
    }

    @Test
    fun sharedFirstTwoBytesOmitShorterPrefixes() {
        val map = buildRxLogNodeNames(
            listOf(
                contact(
                    "Alice",
                    byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()),
                ),
                contact(
                    "Bob",
                    byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0x33, 0x44),
                ),
            ),
        )
        assertFalse(map.containsKey("AA"))
        assertFalse(map.containsKey("AABB"))
        assertEquals("Alice", map["AABBCC"])
        assertEquals("Bob", map["AABB33"])
    }

    @Test
    fun twoByteKeyMapsOnlyTheAvailablePrefixes() {
        val map = buildRxLogNodeNames(
            listOf(
                contact("Short", byteArrayOf(0xAA.toByte(), 0xBB.toByte())),
            ),
        )
        assertEquals("Short", map["AA"])
        assertEquals("Short", map["AABB"])
        assertEquals(2, map.size)
    }

    @Test
    fun nicknameWinsOverTheContactName() {
        val map = buildRxLogNodeNames(
            listOf(
                contact(
                    "Alice Jones",
                    byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()),
                    nickname = "AJ",
                ),
            ),
        )
        assertEquals("AJ", map["AA"])
    }

    @Test
    fun distinctFirstByteMapsAtOneBytePrefix() {
        val map = buildRxLogNodeNames(
            listOf(
                contact("Alice", byteArrayOf(0x0A, 0x11)),
                contact("Bob", byteArrayOf(0x0B, 0x22)),
            ),
        )
        assertEquals("Alice", map["0A"])
        assertEquals("Bob", map["0B"])
    }

    @Test
    fun sharedFirstByteFallsToUniqueLongerPrefix() {
        val map = buildRxLogNodeNames(
            listOf(
                contact("Alice", byteArrayOf(0x01, 0x02, 0x03)),
                contact("Bob", byteArrayOf(0x01, 0x99.toByte(), 0x03)),
            ),
        )
        assertFalse(map.containsKey("01"))
        assertEquals("Alice", map["0102"])
        assertEquals("Bob", map["0199"])
    }

    private fun contact(name: String, publicKey: ByteArray, nickname: String? = null): ContactDto = testContactDto(
        id = Uuid.normalized("C0000000-0000-0000-0000-000000000001"),
        radioID = radio,
        publicKey = publicKey,
        name = name,
        nickname = nickname,
        typeRawValue = ContactType.REPEATER.raw,
        outPathLength = 0xFF,
    )
}

class ToolsCliLoginFaultTest {
    @Test
    fun aCancelledStoredLoginPropagatesAndLeavesTheTranscript() = runTest {
        val cancelled = CancellationException("stopped")
        val bridge = LoginFaultBridge(cancelled)
        val session = session(bridge)
        val before = session.outputLines.size

        val thrown = assertFailsWith<CancellationException> {
            session.completeLogin(repeater(), "secret")
        }

        assertSame(cancelled, thrown)
        assertEquals(before, session.outputLines.size)
        assertFalse(session.isWaitingForResponse)
        assertNull(session.remainingSeconds)
        assertTrue(session.remoteSessions.isEmpty())
        assertNull(session.activeRemote)
        assertEquals(0, bridge.storedPasswords)
    }

    @Test
    fun aLoginTimeoutPrintsTheFailureAndKeepsNoSession() = runTest {
        val bridge = LoginFaultBridge(RemoteNodeError.Timeout)
        val session = session(bridge)

        session.completeLogin(repeater(), "secret")

        assertEquals(listOf("Login failed: Request timed out"), errorLines(session))
        assertFalse(session.isWaitingForResponse)
        assertNull(session.remainingSeconds)
        assertTrue(session.remoteSessions.isEmpty())
        assertNull(session.activeRemote)
        assertEquals(0, bridge.storedPasswords)
    }

    @Test
    fun aBlankLoginFailurePrintsTheTimeoutCopy() = runTest {
        val session = session(LoginFaultBridge(Exception()))

        session.completeLogin(repeater(), "secret")

        assertEquals(listOf("Login failed: Timeout"), errorLines(session))
        assertFalse(session.isWaitingForResponse)
        assertNull(session.remainingSeconds)
    }

    @Test
    fun reLoginReplacesExistingSessionInPlacePreservingSlotIndices() = runTest {
        val alphaId = Uuid.normalized("20000000-0000-4000-8000-000000000001")
        val bravoId = Uuid.normalized("20000000-0000-4000-8000-000000000002")
        val alphaKey = ByteArray(32) { 0x11 }
        val bravoKey = ByteArray(32) { 0x22 }
        val bridge = object : ToolsCliRemoteBridge {
            override suspend fun radioId(): Uuid = RADIO_ID
            override suspend fun retrievePassword(publicKey: ByteArray): String? = null
            override suspend fun deletePassword(publicKey: ByteArray) = Unit
            override suspend fun storePassword(password: String, publicKey: ByteArray) = Unit
            override suspend fun createSession(radioID: Uuid, contact: ContactDto): Uuid =
                if (contact.publicKey.contentEquals(alphaKey)) alphaId else bravoId
            override suspend fun login(sessionID: Uuid, password: String): Boolean = true
            override suspend fun logout(sessionID: Uuid) = Unit
            override suspend fun sendRawCommand(
                sessionID: Uuid,
                command: String,
                timeout: kotlin.time.Duration?,
            ): String = ""
        }
        val session = session(bridge)
        val alpha = repeater().copy(publicKey = alphaKey, name = "Alpha", outPathLength = 1)
        val bravo = repeater().copy(publicKey = bravoKey, name = "Bravo", outPathLength = 2)
        val alphaRenamed = alpha.copy(name = "Alpha Renamed", outPathLength = 3)

        session.completeLogin(alpha, "secret")
        session.completeLogin(bravo, "secret")
        session.completeLogin(alphaRenamed, "secret")

        assertEquals(2, session.remoteSessions.size)
        assertEquals(alphaId, session.remoteSessions[0].id)
        assertEquals("Alpha Renamed", session.remoteSessions[0].name)
        assertEquals(3, session.remoteSessions[0].outPathLength)
        assertEquals(bravoId, session.remoteSessions[1].id)
        assertEquals(session.remoteSessions[0], session.activeRemote)
    }

    private fun session(bridge: ToolsCliRemoteBridge) = ToolsCliSession(
        deviceName = "Radio",
        messages = toolsCliTestMessages(),
        fetchContacts = { emptyList() },
        fetchChannels = { emptyList() },
        options = ToolsCliSession.Options(remote = bridge),
    )

    private fun errorLines(session: ToolsCliSession) =
        session.outputLines.filter { it.type == CLIOutputType.ERROR }.map { it.text }
}

private const val LOGIN_BUDGET_SECONDS = 40

private class LoginFaultBridge(private val failure: Throwable) : ToolsCliRemoteBridge {
    var storedPasswords = 0

    override suspend fun radioId(): Uuid = RADIO_ID

    override suspend fun retrievePassword(publicKey: ByteArray): String = "secret"

    override suspend fun deletePassword(publicKey: ByteArray) = Unit

    override suspend fun storePassword(password: String, publicKey: ByteArray) {
        storedPasswords += 1
    }

    override suspend fun createSession(radioID: Uuid, contact: ContactDto): Uuid = SESSION_ID

    override suspend fun login(sessionID: Uuid, password: String): Boolean = throw failure

    override suspend fun logout(sessionID: Uuid) = Unit

    override suspend fun sendRawCommand(sessionID: Uuid, command: String, timeout: Duration?): String = error("unused")
}

private val RADIO_ID = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
private val SESSION_ID = Uuid.normalized("B0000000-0000-0000-0000-000000000099")

private fun repeater(): ContactDto = testContactDto(
    id = Uuid.normalized("C0000000-0000-0000-0000-000000000002"),
    radioID = RADIO_ID,
    publicKey = ByteArray(PUBLIC_KEY_LENGTH) { ContactType.REPEATER.raw.toByte() },
    name = "R1",
    typeRawValue = ContactType.REPEATER.raw,
)

private const val PUBLIC_KEY_LENGTH = 32

class ToolsCliRadioRxpsTest {
    @Test
    fun unescapedGetAndSetReachTheRadioWhenCliIsSupported() = runTest {
        val bridge = RxpsBridge(
            supported = true,
            replies = mapOf(
                "get radio.rxgain" to "> on",
                "set radio.rxgain on" to "OK - on",
            ),
        )
        val session = session(bridge)

        session.executeCommand("get radio.rxgain")
        assertEquals("> on", last(session, CLIOutputType.RESPONSE))
        session.executeCommand("set radio.rxgain on")
        assertEquals("OK - on", last(session, CLIOutputType.RESPONSE))

        assertEquals(listOf("get radio.rxgain", "set radio.rxgain on"), bridge.radioCommands)
        assertEquals(0, bridge.customReads)
        assertTrue(bridge.customWrites.isEmpty())
        assertFalse(session.isWaitingForResponse)
    }

    @Test
    fun peerGetAlsoReachesTheRadio() = runTest {
        val bridge = RxpsBridge(supported = true, replies = mapOf("get af" to "> 1"))
        val session = session(bridge)

        session.executeCommand("get af")

        assertEquals(listOf("get af"), bridge.radioCommands)
        assertEquals("> 1", last(session, CLIOutputType.RESPONSE))
        assertEquals(0, bridge.customReads)
        assertFalse(session.isWaitingForResponse)
    }

    @Test
    fun unsupportedFirmwareKeepsRadioRxpsOnCustomVars() = runTest {
        val bridge = RxpsBridge(supported = false)
        val session = session(bridge)

        session.executeCommand("get radio.rxps")
        assertEquals("Unknown var radio.rxps", last(session, CLIOutputType.RESPONSE))
        session.executeCommand("set radio.rxps balanced")
        assertEquals("Var radio.rxps set to balanced", last(session, CLIOutputType.RESPONSE))

        assertEquals(1, bridge.customReads)
        assertEquals(listOf("radio.rxps" to "balanced"), bridge.customWrites)
        assertTrue(bridge.radioCommands.isEmpty())
        assertFalse(session.isWaitingForResponse)
    }

    @Test
    fun escapedAndOrdinaryKeysStayCustomVarsWhenCliIsSupported() = runTest {
        val bridge = RxpsBridge(supported = true)
        val session = session(bridge)

        session.executeCommand("set _radio.rxps kept")
        assertEquals(listOf("radio.rxps" to "kept"), bridge.customWrites)
        session.executeCommand("get _radio.rxps")
        assertEquals("> kept", last(session, CLIOutputType.RESPONSE))
        session.executeCommand("set mykey kept")
        assertEquals("mykey" to "kept", bridge.customWrites.last())
        session.executeCommand("get mykey")
        assertEquals("> kept", last(session, CLIOutputType.RESPONSE))

        assertTrue(bridge.radioCommands.isEmpty())
        assertFalse(session.isWaitingForResponse)
    }

    @Test
    fun typedNameStaysOnSelfInfoWhenCliIsSupported() = runTest {
        val bridge = RxpsBridge(supported = true)
        val session = session(bridge)

        session.executeCommand("get name")

        assertEquals("> $NODE_NAME", last(session, CLIOutputType.RESPONSE))
        assertTrue(bridge.radioCommands.isEmpty())
        assertEquals(0, bridge.customReads)
        assertFalse(session.isWaitingForResponse)
    }

    @Test
    fun unknownFirstWordStaysOffTheRadio() = runTest {
        val bridge = RxpsBridge(supported = true)
        val session = session(bridge)

        session.executeCommand("blarg")

        assertEquals("Unknown command: blarg", last(session, CLIOutputType.ERROR))
        assertTrue(bridge.radioCommands.isEmpty())
        assertTrue(bridge.customWrites.isEmpty())
        assertFalse(session.isWaitingForResponse)
    }

    @Test
    fun remoteSessionDoesNotSendRadioRxpsToTheLocalRadio() = runTest {
        val bridge = RxpsBridge(supported = true, replies = mapOf("get radio.rxps" to "> balanced"))
        val session = session(bridge)
        session.activeRemote = ToolsCliSession.RemoteCliSession(Uuid.random(), "Repeater", 0)

        session.executeCommand("get radio.rxps")

        assertEquals("Unknown command: get", last(session, CLIOutputType.ERROR))
        assertTrue(bridge.radioCommands.isEmpty())
        assertEquals(0, bridge.customReads)
        assertFalse(session.isWaitingForResponse)
    }

    @Test
    fun radioFailurePrintsDeviceTextAndClearsWaiting() = runTest {
        val failure = MeshBridgeException(BridgeErrorCode.TIMEOUT, "slow")
        val bridge = RxpsBridge(supported = true, failure = failure)
        var seen: Throwable? = null
        val session = session(bridge) { error ->
            seen = error
            "The radio rejected the request."
        }

        session.executeCommand("get radio.rxgain")

        assertSame(failure, seen)
        assertEquals("The radio rejected the request.", last(session, CLIOutputType.ERROR))
        assertEquals(listOf("get radio.rxgain"), bridge.radioCommands)
        assertFalse(session.isWaitingForResponse)
    }

    @Test
    fun gpsCommandsReachTheRadioWhenCliIsSupported() = runTest {
        val bridge = RxpsBridge(
            supported = true,
            replies = mapOf(
                "gps" to "> on",
                "gps fix" to "> 37.3349,-122.0090",
            ),
        )
        val session = session(bridge)

        session.executeCommand("gps")
        assertEquals("> on", last(session, CLIOutputType.RESPONSE))
        session.executeCommand("gps fix")
        assertEquals("> 37.3349,-122.0090", last(session, CLIOutputType.RESPONSE))

        assertEquals(listOf("gps", "gps fix"), bridge.radioCommands)
        assertFalse(session.isWaitingForResponse)
    }

    @Test
    fun allowlistFoldsCaseAndKeepsTheEscapeAndVerbLimits() {
        assertTrue(RadioCliPassthrough.shouldSend("gps"))
        assertTrue(RadioCliPassthrough.shouldSend("GPS"))
        assertTrue(RadioCliPassthrough.shouldSend("gps fix"))
        assertTrue(RadioCliPassthrough.shouldSend("GPS fix"))
        for (subcommand in listOf(
            "on",
            "off",
            "period",
            "firstfix",
            "fix",
            "sync",
            "once",
            "fix_stats",
            "diag",
            "guard",
            "fence",
            "ref",
        )) {
            assertTrue(RadioCliPassthrough.shouldSend("gps $subcommand"), "gps $subcommand")
        }
        assertTrue(RadioCliPassthrough.shouldSend("GET RADIO.RXGAIN"))
        assertTrue(RadioCliPassthrough.shouldSend("get  radio.rxgain"))
        assertTrue(RadioCliPassthrough.shouldSend("set radio.rxgain on"))
        assertFalse(RadioCliPassthrough.shouldSend("get radio.rxps"))
        assertFalse(RadioCliPassthrough.shouldSend("set radio.rxps balanced"))
        assertTrue(RadioCliPassthrough.shouldSend("get af"))
        assertTrue(RadioCliPassthrough.shouldSend("get wifi.status"))
        assertTrue(RadioCliPassthrough.shouldSend("set pin 1"))
        assertFalse(RadioCliPassthrough.shouldSend("get _radio.rxgain"))
        assertFalse(RadioCliPassthrough.shouldSend("set _radio.rxgain kept"))
        assertFalse(RadioCliPassthrough.shouldSend("get name"))
        assertFalse(RadioCliPassthrough.shouldSend("set wifi.status 1"))
        assertFalse(RadioCliPassthrough.shouldSend("get pin"))
        assertFalse(RadioCliPassthrough.shouldSend("blarg"))
        for (key in listOf(
            "ble.name",
            "adc.multiplier",
            "buzzer",
            "ui.show_clock",
            "ui.auto_off_delay",
            "ui.backlight_delay",
            "ui.backlight_on_keys",
            "ui.backlight_on_msgs",
            "ui.auto_off_blank",
            "ui.auto_off_keep_msgs",
            "ui.max_partial",
            "ui.nd_name",
            "ui.gps_action",
        )) {
            assertTrue(RadioCliPassthrough.shouldSend("get $key"), "get $key")
            assertTrue(RadioCliPassthrough.shouldSend("set $key 1"), "set $key")
        }
    }

    private fun session(bridge: RxpsBridge, deviceErrorText: (Throwable) -> String? = { null }) = ToolsCliSession(
        deviceName = "Radio",
        messages = toolsCliTestMessages().copy(deviceErrorText = deviceErrorText),
        fetchContacts = { emptyList() },
        fetchChannels = { emptyList() },
        options = ToolsCliSession.Options(local = bridge),
    )

    private fun last(session: ToolsCliSession, type: CLIOutputType) = session.outputLines.last { it.type == type }.text
}

private const val NODE_NAME = "Radio Node"

private class RxpsBridge(
    private val supported: Boolean,
    private val replies: Map<String, String> = emptyMap(),
    private val failure: Throwable? = null,
) : StubToolsCliLocalBridge() {
    val radioCommands = mutableListOf<String>()
    val customWrites = mutableListOf<Pair<String, String>>()
    var customReads = 0
    private val customVars = mutableMapOf<String, String>()

    override fun supportsRadioCli(): Boolean = supported

    override suspend fun runCliCommand(command: String): String {
        radioCommands += command
        failure?.let { throw it }
        return replies.getValue(command)
    }

    override suspend fun selfInfo(): SelfInfo = SelfInfo(
        advertisementType = 1,
        txPower = 22,
        maxTxPower = 30,
        publicKey = ByteArray(PUBLIC_KEY_BYTES).toImmutableBytes(),
        latitude = 0.0,
        longitude = 0.0,
        multiAcks = 0,
        advertisementLocationPolicy = 0,
        telemetryModeEnvironment = 0,
        telemetryModeLocation = 0,
        telemetryModeBase = 0,
        manualAddContacts = false,
        radioFrequency = 0.0,
        radioBandwidth = 0.0,
        radioSpreadingFactor = 7,
        radioCodingRate = 5,
        name = NODE_NAME,
    )

    override suspend fun getCustomVars(): Map<String, String> {
        customReads += 1
        return customVars.toMap()
    }

    override suspend fun setCustomVar(key: String, value: String): Boolean {
        customWrites += key to value
        customVars[key] = value
        return true
    }

    private companion object {
        const val PUBLIC_KEY_BYTES = 32
    }
}

class ToolsCliSessionCommandFixtureTest {
    @Test
    fun verPrintsTheBridgeVersionOnTheTerminal() = runTest {
        val bridge = RecordingLocalBridge()
        val session = session(bridge)

        session.executeCommand("ver")

        assertEquals(1, bridge.capabilityReads)
        assertEquals(VERSION_LINE, responseLines(session).last())
        assertEquals("Radio> ver", commandLines(session).single())
        assertTrue(errorLines(session).isEmpty())
    }

    @Test
    fun verWhileDisconnectedRefusesWithoutReadingTheBridge() = runTest {
        val messages = toolsCliTestMessages()
        val bridge = RecordingLocalBridge()
        val session = session(bridge = null)

        session.executeCommand("ver")

        assertEquals(0, bridge.capabilityReads)
        assertEquals(listOf(messages.notConnected), errorLines(session))
        assertEquals("${messages.disconnected}${messages.promptSuffix} ver", commandLines(session).single())
        assertTrue(responseLines(session).none { it == VERSION_LINE })
        assertEquals("${messages.disconnected}${messages.promptSuffix} ", session.promptText)
    }

    private fun session(bridge: ToolsCliLocalBridge?) = ToolsCliSession(
        deviceName = "Radio",
        messages = toolsCliTestMessages(),
        fetchContacts = { emptyList() },
        fetchChannels = { emptyList() },
        options = ToolsCliSession.Options(local = bridge),
    )

    private fun responseLines(session: ToolsCliSession) = lines(session, CLIOutputType.RESPONSE)

    private fun commandLines(session: ToolsCliSession) = lines(session, CLIOutputType.COMMAND)

    private fun errorLines(session: ToolsCliSession) = lines(session, CLIOutputType.ERROR)

    private fun lines(session: ToolsCliSession, type: CLIOutputType) =
        session.outputLines.filter { it.type == type }.map { it.text }

    private companion object {
        const val VERSION_LINE = "1.11.0 (Build: abc123)"
    }
}

private class RecordingLocalBridge : StubToolsCliLocalBridge() {
    var capabilityReads: Int = 0

    override suspend fun deviceCapabilities(): DeviceCapabilities {
        capabilityReads += 1
        return CAPABILITIES
    }

    private companion object {
        val CAPABILITIES = DeviceCapabilities(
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
    }
}
