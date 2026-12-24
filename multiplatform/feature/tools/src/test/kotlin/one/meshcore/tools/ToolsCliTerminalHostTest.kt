package one.meshcore.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.remotenode.NodeCliCoordinator
import one.meshcore.remotenode.RemoteNodeService
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testContactDto
import one.meshcore.tools.ui.ToolsCliViewModel
import one.meshcore.tools.ui.noiseFloorChartLabelStride
import one.meshcore.tools.ui.noiseFloorChartMinuteDomain
import one.meshcore.tools.ui.noiseFloorChartSeries
import one.meshcore.tools.ui.noiseFloorChartTimeAxis
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration

class NoiseFloorChartTest {
    @Test
    fun completeMinuteLabelsThinUsingLibrarySpacingIncludingHalfMinuteDomains() {
        listOf(0.0..5.0, 0.5..5.5).forEach { domain ->
            val axis = noiseFloorChartTimeAxis(domain)
            val ticks = axis.tickValues()
            assertEquals(2, noiseFloorChartLabelStride(axis, ticks, requiredWidth = 22f, plotWidth = 100))
            assertEquals(1, noiseFloorChartLabelStride(axis, ticks, requiredWidth = 22f, plotWidth = 200))
            assertEquals(ticks, axis.tickValues())
        }
    }

    @Test
    fun libraryAxisKeepsMinuteGridAcrossNarrowAndWideRollingWindows() {
        assertEquals(
            listOf(0.0, 1.0, 2.0, 3.0, 4.0, 5.0),
            noiseFloorChartTimeAxis(0.0..5.0).tickValues(),
        )
        assertEquals(
            listOf(1.0, 2.0, 3.0, 4.0, 5.0),
            noiseFloorChartTimeAxis(0.5..5.5).tickValues(),
        )
    }

    @Test
    fun initialLatencyAndHiddenGapsKeepTimestampSpacing() {
        val readings = listOf(reading(1000), reading(6000), reading(121_000))
        val points = noiseFloorChartSeries(readings, 1000)
        assertEquals(listOf(0.0, 5.0 / 60.0, 2.0), points.map { it.x })
        assertEquals(listOf(-100.0, -100.0, -100.0), points.map { it.y })
        assertEquals(0.0..5.0, noiseFloorChartMinuteDomain(readings, 1000))
    }

    @Test
    fun rollingWindowKeepsOutsideSamplesForLibraryClipping() {
        val readings = listOf(reading(0), reading(60_000), reading(360_000))
        assertEquals(60_000.0..360_000.0, noiseFloorChartDomain(readings, 0))
        assertEquals(1.0..6.0, noiseFloorChartMinuteDomain(readings, 0))
        assertEquals(listOf(0.0, 1.0, 6.0), noiseFloorChartSeries(readings, 0).map { it.x })
    }

    @Test
    fun rollingWindowKeepsItsAbsoluteElapsedMinuteOrigin() {
        val readings = listOf(reading(0), reading(330_000))
        assertEquals(0.5..5.5, noiseFloorChartMinuteDomain(readings, 0))
        assertEquals(listOf(0.0, 5.5), noiseFloorChartSeries(readings, 0).map { it.x })
    }

    @Test
    fun visibleClockRollbackRetainsArrivalOrderAndLastArrivalDomain() {
        val readings = listOf(reading(0), reading(420_000), reading(60_000), reading(180_000))
        assertEquals(listOf(0.0, 7.0, 1.0, 3.0), noiseFloorChartSeries(readings, 0).map { it.x })
        assertEquals(0.0..5.0, noiseFloorChartMinuteDomain(readings, 0))
    }

    @Test
    fun duplicateTimesAndOutOfRangeValuesRemainDistinctRawSamples() {
        val readings = listOf(reading(0, -140), reading(60_000, -110), reading(60_000, -50), reading(180_000, -100))
        val points = noiseFloorChartSeries(readings, 0)
        assertEquals(listOf(0.0, 1.0, 1.0, 3.0), points.map { it.x })
        assertEquals(listOf(-140.0, -110.0, -50.0, -100.0), points.map { it.y })
    }

    @Test
    fun emptyAndPreOriginSamplesDoNotFabricateEndpointsOrAnInvalidDomain() {
        assertTrue(noiseFloorChartSeries(emptyList(), 1000).isEmpty())
        assertEquals(0.0..5.0, noiseFloorChartMinuteDomain(emptyList(), 1000))
        val readings = listOf(reading(500), reading(400))
        assertTrue(noiseFloorChartSeries(readings, 1000).all { it.x < 0 })
        assertEquals(0.0..5.0, noiseFloorChartMinuteDomain(readings, 1000))
        assertEquals(1, noiseFloorChartSeries(listOf(reading(6000)), 1000).size)
    }

    private fun reading(time: Long, noise: Int = -100) = NoiseFloorReading(Uuid.random(), time, noise, -70, 5.0)
}

@OptIn(ExperimentalCoroutinesApi::class)
class ToolsCliBusyFlagTest {
    @Test
    fun aSecondSubmitLeavesTheRunningCommandInPlace() = runTest {
        val alpha = CompletableDeferred<Unit>()
        val names = mutableListOf<String>()
        val vm = viewModel(this, names) { name ->
            if (name == "Alpha") alpha.await()
        }

        vm.setInput("set name Alpha")
        vm.submit()

        assertTrue(vm.state.value.isWaitingForResponse)
        vm.setInput("set name Beta")
        vm.submit()
        runCurrent()

        assertEquals(listOf("Alpha"), names)
        assertTrue(vm.state.value.isWaitingForResponse)
        alpha.complete(Unit)
        runCurrent()

        assertEquals(listOf("Alpha"), names)
        assertFalse(vm.state.value.isWaitingForResponse)
    }

    @Test
    fun aCancelledCommandDoesNotClearTheNextClaim() = runTest {
        val alpha = CompletableDeferred<Unit>()
        val beta = CompletableDeferred<Unit>()
        val names = mutableListOf<String>()
        val vm = viewModel(this, names) { name ->
            when (name) {
                "Alpha" -> alpha.await()
                "Beta" -> beta.await()
            }
        }

        vm.setInput("set name Alpha")
        vm.submit()
        runCurrent()
        assertEquals(listOf("Alpha"), names)
        assertTrue(vm.state.value.isWaitingForResponse)

        vm.cancelCurrentCommand()
        assertFalse(vm.state.value.isWaitingForResponse)
        assertTrue(vm.state.value.outputLines.any { it.text == "Command cancelled" })

        vm.setInput("set name Beta")
        vm.submit()
        assertTrue(vm.state.value.isWaitingForResponse)
        runCurrent()

        assertEquals(listOf("Alpha", "Beta"), names)
        assertTrue(vm.state.value.isWaitingForResponse)
        vm.setInput("set name Gamma")
        vm.submit()
        runCurrent()

        assertEquals(listOf("Alpha", "Beta"), names)
        assertTrue(vm.state.value.isWaitingForResponse)
        beta.complete(Unit)
        runCurrent()

        assertEquals(listOf("Alpha", "Beta"), names)
        assertFalse(vm.state.value.isWaitingForResponse)
    }

    @Test
    fun aBlankSubmitEchoesThePromptAndStaysReady() = runTest {
        val names = mutableListOf<String>()
        val vm = viewModel(this, names) { }
        val before = vm.state.value.outputLines.size

        vm.setInput("   ")
        vm.submit()
        vm.setInput(" ")
        vm.submit()

        assertFalse(vm.state.value.isWaitingForResponse)
        assertEquals(before + 2, vm.state.value.outputLines.size)
        assertTrue(names.isEmpty())
    }

    @Test
    fun aRejectedConfirmationDoesNotClaimTheRadio() = runTest {
        val names = mutableListOf<String>()
        val bridge = GatedLocalBridge(names) { }
        val vm = viewModel(this, bridge)

        vm.setInput("reboot")
        vm.submit()
        runCurrent()

        assertFalse(vm.state.value.isWaitingForResponse)
        assertTrue(vm.state.value.promptText.contains("confirm reboot?"))
        assertEquals(0, bridge.reboots)

        vm.setInput("no")
        vm.submit()

        assertFalse(vm.state.value.isWaitingForResponse)
        assertTrue(vm.state.value.outputLines.any { it.text == "Command cancelled" })
        assertEquals(0, bridge.reboots)

        vm.setInput("set name Alpha")
        vm.submit()
        runCurrent()

        assertEquals(listOf("Alpha"), names)
        assertFalse(vm.state.value.isWaitingForResponse)
    }

    @Test
    fun anEmptyPasswordCancelsLoginWithoutClaiming() = runTest {
        val remote = PasswordPromptBridge()
        val vm = ToolsCliViewModel(
            scope = this,
            deviceName = "Radio",
            messages = toolsCliTestMessages(),
            fetchContacts = { listOf(repeaterContact()) },
            fetchChannels = { emptyList() },
            options = ToolsCliSession.Options(remote = remote, local = GatedLocalBridge(mutableListOf()) { }),
        )

        vm.setInput("login R1")
        vm.submit()
        runCurrent()

        assertFalse(vm.state.value.isWaitingForResponse)
        assertTrue(vm.state.value.hasPendingPrompt)
        assertTrue(vm.state.value.promptText.contains("Password:"))
        assertEquals(0, remote.loginCalls)

        vm.setInput("")
        vm.submit()

        assertFalse(vm.state.value.isWaitingForResponse)
        assertFalse(vm.state.value.hasPendingPrompt)
        assertTrue(vm.state.value.outputLines.any { it.text == "Command cancelled" })
        assertEquals(0, remote.loginCalls)
        assertFalse(vm.state.value.promptText.contains("Password:"))
    }

    @Test
    fun cancelCurrentCommandDisarmsPendingPasswordPromptInViewModel() = runTest {
        val remote = PasswordPromptBridge()
        val names = mutableListOf<String>()
        val vm = ToolsCliViewModel(
            scope = this,
            deviceName = "Radio",
            messages = toolsCliTestMessages(),
            fetchContacts = { listOf(repeaterContact()) },
            fetchChannels = { emptyList() },
            options = ToolsCliSession.Options(remote = remote, local = GatedLocalBridge(names) { }),
        )

        vm.setInput("login R1")
        vm.submit()
        runCurrent()
        assertTrue(vm.state.value.hasPendingPrompt)
        assertTrue(vm.state.value.promptText.contains("Password:"))

        vm.cancelCurrentCommand()
        assertFalse(vm.state.value.hasPendingPrompt)
        assertFalse(vm.state.value.promptText.contains("Password:"))

        vm.setInput("set name Alpha")
        vm.submit()
        runCurrent()
        assertEquals(0, remote.loginCalls)
        assertEquals(listOf("Alpha"), names)
    }

    private fun viewModel(
        scope: CoroutineScope,
        names: MutableList<String>,
        onSetName: suspend (String) -> Unit,
    ): ToolsCliViewModel = viewModel(scope, GatedLocalBridge(names, onSetName))

    private fun viewModel(scope: CoroutineScope, local: ToolsCliLocalBridge) = ToolsCliViewModel(
        scope = scope,
        deviceName = "Radio",
        messages = toolsCliTestMessages(),
        fetchContacts = { emptyList() },
        fetchChannels = { emptyList() },
        options = ToolsCliSession.Options(local = local),
    )
}

private class GatedLocalBridge(
    private val names: MutableList<String>,
    private val onSetName: suspend (String) -> Unit,
) : StubToolsCliLocalBridge(onUnimplemented = null) {
    var reboots: Int = 0

    override suspend fun setName(name: String): String {
        names += name
        onSetName(name)
        return name
    }

    override suspend fun reboot() {
        reboots += 1
    }
}

private class PasswordPromptBridge : ToolsCliRemoteBridge {
    var loginCalls: Int = 0

    override suspend fun radioId(): Uuid = RADIO_ID

    override suspend fun retrievePassword(publicKey: ByteArray): String? = null

    override suspend fun deletePassword(publicKey: ByteArray) = Unit

    override suspend fun storePassword(password: String, publicKey: ByteArray) = Unit

    override suspend fun createSession(radioID: Uuid, contact: ContactDto): Uuid = SESSION_ID

    override suspend fun login(sessionID: Uuid, password: String): Boolean {
        loginCalls += 1
        return false
    }

    override suspend fun logout(sessionID: Uuid) = Unit

    override suspend fun sendRawCommand(sessionID: Uuid, command: String, timeout: Duration?): String = error("unused")
}

private val RADIO_ID = Uuid.normalized("A0000000-0000-0000-0000-0000000000A1")
private val SESSION_ID = Uuid.normalized("B0000000-0000-0000-0000-0000000000B1")

private fun repeaterContact(): ContactDto = testContactDto(
    id = Uuid.normalized("C0000000-0000-0000-0000-0000000000C1"),
    radioID = RADIO_ID,
    publicKey = ByteArray(PUBLIC_KEY_LENGTH) { ContactType.REPEATER.raw.toByte() },
    name = "R1",
    typeRawValue = ContactType.REPEATER.raw,
)

private const val PUBLIC_KEY_LENGTH = 32

class ToolsCliTerminalHostTest {
    private val local: ToolsCliLocalBridge = StubToolsCliLocalBridge(onUnimplemented = null)

    private val terminalHost = ToolsCliTerminalHost()

    @AfterTest
    fun tearDown() = terminalHost.reset()

    private fun create(scope: CoroutineScope, name: String = "Radio", bridge: ToolsCliLocalBridge = local) =
        ToolsCliViewModel(
            scope = scope,
            deviceName = name,
            messages = toolsCliTestMessages(),
            fetchContacts = { emptyList() },
            fetchChannels = { emptyList() },
            options = ToolsCliSession.Options(remote = null, local = bridge),
        )

    @Test
    fun reopeningTheToolKeepsTheSameTerminal() = runTest {
        val key = ToolsCliTerminalKey("Radio", remote = null, local = local)
        val first = terminalHost.terminal(key) { create(it) }
        first.setInput("get name")
        val second = terminalHost.terminal(ToolsCliTerminalKey("Radio", null, local)) { create(it) }

        assertSame(first, second, "navigating away and back must not wipe the session")
        assertEquals("get name", second.state.value.currentInput)
        assertTrue(second.state.value.outputLines.isNotEmpty(), "the welcome banner and scrollback survive")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun refreshingLocalizedCopyKeepsTerminalStateAndUpdatesFutureOutput() = runTest {
        val vm = create(this)
        vm.setInput("draft")
        val originalLines = vm.state.value.outputLines
        val localized = toolsCliTestMessages().copy(
            promptSuffix = "#",
            helpCommonLines = listOf("Localized commands:"),
            helpLocalLines = listOf("localized local help"),
        )

        vm.refreshLocalizedCopy(deviceName = "Funkgerät", messages = localized)
        runCurrent()

        assertEquals("draft", vm.state.value.currentInput)
        assertEquals(originalLines, vm.state.value.outputLines)
        assertEquals("Funkgerät# ", vm.state.value.promptText)

        vm.setInput("help")
        vm.submit()
        runCurrent()
        assertEquals("localized local help", vm.state.value.outputLines.last().text)
    }

    @Test
    fun reconnectAndRadioSwitchStartAFreshTerminal() = runTest {
        val first = terminalHost.terminal(ToolsCliTerminalKey("Radio", null, local)) { create(it) }
        val afterReconnect = terminalHost.terminal(ToolsCliTerminalKey("Radio", null, local = null)) {
            create(it)
        }
        assertNotSame(first, afterReconnect)

        val afterSwitch = terminalHost.terminal(ToolsCliTerminalKey("Other", null, local = null)) {
            create(it, name = "Other")
        }
        assertNotSame(afterReconnect, afterSwitch, "a radio switch starts a fresh terminal")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun reconnectDropsLearnedCustomVarKeys() = runTest {
        val connected = object : ToolsCliLocalBridge by local {
            override suspend fun getCustomVars(): Map<String, String> = mapOf("gps" to "0", "wifi_ssid" to "off")
        }
        val first = terminalHost.terminal(ToolsCliTerminalKey("Radio", null, connected)) {
            create(this@runTest, bridge = connected)
        }
        first.refreshCompletionCatalog()
        runCurrent()
        first.setInput("get ")
        first.tabComplete()
        val learned = first.state.value.tabSuggestions.orEmpty()
        assertTrue(learned.contains("gps"))
        assertTrue(learned.contains("wifi_ssid"))

        val nextRadio = object : ToolsCliLocalBridge by local {
            override suspend fun getCustomVars(): Map<String, String> = emptyMap()
        }
        val second = terminalHost.terminal(ToolsCliTerminalKey("Radio", null, nextRadio)) {
            create(this@runTest, bridge = nextRadio)
        }
        assertNotSame(first, second)
        second.setInput("get ")
        second.tabComplete()
        val after = second.state.value.tabSuggestions.orEmpty()
        assertFalse(after.contains("gps"))
        assertFalse(after.contains("wifi_ssid"))
    }

    @Test
    fun resetDropsTheRetainedTerminal() = runTest {
        val key = ToolsCliTerminalKey("Radio", null, local)
        val first = terminalHost.terminal(key) { create(it) }
        terminalHost.reset()

        assertNotSame(first, terminalHost.terminal(key) { create(it) })
    }

    @Test
    fun replacingTheTerminalCancelsItsScope() {
        var oldScope: CoroutineScope? = null
        var newScope: CoroutineScope? = null

        terminalHost.terminal(ToolsCliTerminalKey("Radio", null, local)) {
            oldScope = it
            create(it)
        }
        terminalHost.terminal(ToolsCliTerminalKey("Other", null, local)) {
            newScope = it
            create(it, name = "Other")
        }

        val oldJob = assertNotNull(oldScope?.coroutineContext?.get(Job))
        val newJob = assertNotNull(newScope?.coroutineContext?.get(Job))
        assertFalse(oldJob.isActive)
        assertTrue(newJob.isActive)
    }

    @Test
    fun resetCancelsTheTerminalScope() {
        var retainedScope: CoroutineScope? = null
        terminalHost.terminal(ToolsCliTerminalKey("Radio", null, local)) {
            retainedScope = it
            create(it)
        }

        terminalHost.reset()

        val retainedJob = assertNotNull(retainedScope?.coroutineContext?.get(Job))
        assertFalse(retainedJob.isActive)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun helpAndEmptyHistoryRecallKeepRadioQuiet() = runTest {
        var radioTouches = 0
        val bridge = StubToolsCliLocalBridge { name ->
            radioTouches += 1
            error("$name unused")
        }
        val vm = create(this, bridge = bridge)
        vm.setInput("help")
        vm.submit()
        runCurrent()
        vm.historyUp()
        assertEquals("help", vm.state.value.currentInput)
        assertEquals(0, radioTouches)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun injectedDispatcherHostCancelsScopeOnReset() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = ToolsCliTerminalHost(dispatcher)
        val key = ToolsCliTerminalKey("Radio", remote = null, local = local)
        var capturedScope: CoroutineScope? = null

        val first = host.terminal(key) { retainedScope ->
            capturedScope = retainedScope
            create(retainedScope)
        }
        assertSame(first, host.terminal(key) { create(it) })
        assertTrue(assertNotNull(capturedScope).isActive)

        host.reset()
        assertFalse(assertNotNull(capturedScope).isActive)

        val second = host.terminal(key) { create(it) }
        assertNotSame(first, second)
        host.reset()
    }
}

@OptIn(kotlin.time.ExperimentalTime::class)
class ToolsCliTerminalIdentityTest {
    private val terminalHost = ToolsCliTerminalHost()
    private val runtimes = mutableListOf<TestRustRuntime>()

    @AfterTest
    fun tearDown() {
        terminalHost.reset()
        runtimes.forEach(TestRustRuntime::close)
        runtimes.clear()
    }

    private fun newRuntime(): TestRustRuntime = TestRustRuntime(prefix = "mc1-tools-cli-id-").also(runtimes::add)

    private fun create(scope: CoroutineScope, local: ToolsCliLocalBridge?) = ToolsCliViewModel(
        scope = scope,
        deviceName = "Radio",
        messages = toolsCliTestMessages(),
        fetchContacts = { emptyList() },
        fetchChannels = { emptyList() },
        options = ToolsCliSession.Options(remote = null, local = local),
    )

    @Test
    fun localBridgesOverOneConnectionAreTheSameTerminalIdentity() {
        val runtime = newRuntime()
        val first = cliBridge(runtime.host)
        val second = cliBridge(runtime.host)

        assertEquals(
            ToolsCliTerminalKey("Radio", remote = null, local = first),
            ToolsCliTerminalKey("Radio", remote = null, local = second),
            "two reads of the same connection's provider must not look like two terminals",
        )
    }

    @Test
    fun localBridgesOverDifferentConnectionsAreDifferentTerminalIdentities() {
        val first = cliBridge(newRuntime().host)
        val second = cliBridge(newRuntime().host)

        assertNotEquals(
            ToolsCliTerminalKey("Radio", remote = null, local = first),
            ToolsCliTerminalKey("Radio", remote = null, local = second),
            "a reconnect rebuilds the session, which iOS answers with reset()",
        )
    }

    @Test
    fun returningToTheCliKeepsTheScrollbackAndInput() = runTest {
        val runtime = newRuntime()
        val opened = terminalHost.terminal(
            ToolsCliTerminalKey("Radio", remote = null, local = cliBridge(runtime.host)),
        ) { create(it, cliBridge(runtime.host)) }
        opened.setInput("get name")

        val reopened = terminalHost.terminal(
            ToolsCliTerminalKey("Radio", remote = null, local = cliBridge(runtime.host)),
        ) { create(it, cliBridge(runtime.host)) }

        assertSame(opened, reopened, "leaving and returning to the CLI must not wipe the terminal")
        assertEquals("get name", reopened.state.value.currentInput)
        assertTrue(reopened.state.value.outputLines.isNotEmpty())
    }

    @Test
    fun aReconnectStartsAFreshTerminal() = runTest {
        val opened = terminalHost.terminal(
            ToolsCliTerminalKey(
                "Radio",
                remote = null,
                local = cliBridge(newRuntime().host),
            ),
        ) { create(it, null) }

        val afterReconnect = terminalHost.terminal(
            ToolsCliTerminalKey(
                "Radio",
                remote = null,
                local = cliBridge(newRuntime().host),
            ),
        ) { create(it, null) }

        assertNotSame(opened, afterReconnect)
    }

    @Test
    fun resetCancelsChildTerminalScopeWithoutCancellingParentAppScope() = runTest {
        val parentScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + StandardTestDispatcher(testScheduler))
        val host = ToolsCliTerminalHost(
            dispatcher = StandardTestDispatcher(testScheduler),
            appScope = parentScope,
        )
        var capturedScope: CoroutineScope? = null
        host.terminal(ToolsCliTerminalKey("Radio", remote = null, local = null)) { scope ->
            capturedScope = scope
            create(scope, null)
        }
        assertTrue(requireNotNull(capturedScope).isActive)

        host.reset()
        assertFalse(requireNotNull(capturedScope).isActive)
        assertTrue(parentScope.isActive)

        val secondKey = ToolsCliTerminalKey("Radio2", remote = null, local = null)
        var secondScope: CoroutineScope? = null
        host.terminal(secondKey) { scope ->
            secondScope = scope
            create(scope, null)
        }
        assertTrue(requireNotNull(secondScope).isActive)
        parentScope.coroutineContext[Job]?.cancel()
        assertFalse(requireNotNull(secondScope).isActive)
    }

    @Test
    fun remoteBridgesOverOneConnectionAreTheSameTerminalIdentity() = runTest {
        val runtime = newRuntime()
        val store = runtime.remoteNodeStore { RADIO_ID }
        val passwords = InMemoryNodePasswordStore()
        val service = RemoteNodeService(store, passwords, backgroundScope, runtime.host)
        val coordinator = NodeCliCoordinator(store, runtime.host)
        fun bridge() = ServiceToolsCliRemoteBridge(
            radioIdProvider = { null },
            remoteNodeService = service,
            nodeCliCoordinator = coordinator,
            passwordStore = passwords,
        )

        assertEquals(
            ToolsCliTerminalKey("Radio", remote = bridge(), local = null),
            ToolsCliTerminalKey("Radio", remote = bridge(), local = null),
        )
        assertNotEquals(
            ToolsCliTerminalKey("Radio", remote = bridge(), local = null),
            ToolsCliTerminalKey(
                "Radio",
                remote = ServiceToolsCliRemoteBridge(
                    radioIdProvider = { null },
                    remoteNodeService = RemoteNodeService(store, passwords, backgroundScope, runtime.host),
                    nodeCliCoordinator = coordinator,
                    passwordStore = passwords,
                ),
                local = null,
            ),
            "a rebuilt service graph is a new connection",
        )
    }

    private fun cliBridge(engine: RustRuntimeHost) = ServiceToolsCliLocalBridge(
        engine,
        advertSend = {},
    )
}
