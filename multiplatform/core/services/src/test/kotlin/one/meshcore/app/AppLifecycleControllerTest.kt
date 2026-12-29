package one.meshcore.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.BLE_DEFAULT_RETRY_DELAYS
import one.meshcore.connection.BleMac
import one.meshcore.connection.ConnectionIntentStore
import one.meshcore.connection.ConnectionUiState
import one.meshcore.connection.DeviceSelectionFilter
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.RadioEndpoint
import one.meshcore.connection.meshLinkFactory
import one.meshcore.connection.persistLastConnection
import one.meshcore.connection.wifiForegroundReconnectFailedLine
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.navigation.MeshCoreDeepLink
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.navigateToChat
import one.meshcore.navigation.stageContactLink
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.settings.DebugLogEntryDto
import one.meshcore.settings.DebugLogLevel
import one.meshcore.settings.PersistentLogger
import one.meshcore.testing.fixtures.cancelAndJoinBlocking
import one.meshcore.testing.persistence.seedDevice
import one.meshcore.transport.LinkDropReason
import one.meshcore.transport.MeshLink
import one.meshcore.transport.TcpProbeResult
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class AppLifecycleControllerTest {
    @Test
    fun `the first foreground activates, marks ready, and reconciles`() = runTest(UnconfinedTestDispatcher()) {
        val events = mutableListOf<String>()
        val controller = AppLifecycleController(
            scope = backgroundScope,
            onActivate = {
                events += "activate"
                AutoReconnectDecision.NOTHING_TO_RECONNECT
            },
            onForeground = { events += "foreground" },
            onBackground = { events += "background" },
            onReady = { events += "ready" },
        )

        controller.onEnterForeground()
        controller.onEnterBackground()
        controller.onEnterForeground()
        controller.onEnterBackground()

        assertEquals(
            listOf("activate", "ready", "foreground", "background", "foreground", "background"),
            events,
        )
    }

    @Test
    fun `every edge reports the on-screen state ahead of its hook`() = runTest(UnconfinedTestDispatcher()) {
        val events = mutableListOf<String>()
        val controller = AppLifecycleController(
            scope = backgroundScope,
            onActivate = {
                events += "activate"
                AutoReconnectDecision.NOTHING_TO_RECONNECT
            },
            onForeground = { events += "foreground" },
            onBackground = { events += "background" },
            onForegroundChanged = { events += "onScreen=$it" },
        )

        controller.onEnterForeground()
        controller.onEnterBackground()
        controller.onEnterForeground()

        assertEquals(
            listOf(
                "onScreen=true",
                "activate",
                "foreground",
                "onScreen=false",
                "background",
                "onScreen=true",
                "foreground",
            ),
            events,
        )
    }

    @Test
    fun `only the live foreground edge continues after activation`() = runTest {
        val activationStarted = CompletableDeferred<Unit>()
        val finishActivation = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val controller = AppLifecycleController(
            scope = backgroundScope,
            onActivate = {
                events += "activate"
                activationStarted.complete(Unit)
                finishActivation.await()
                AutoReconnectDecision.NOTHING_TO_RECONNECT
            },
            onForeground = { events += "foreground" },
            onBackground = { events += "background" },
            onReady = { events += "ready" },
        )

        controller.onEnterForeground()
        runCurrent()
        activationStarted.await()
        controller.onEnterBackground()
        controller.onEnterForeground()
        finishActivation.complete(Unit)
        runCurrent()

        assertEquals(listOf("activate", "background", "ready", "foreground"), events)
    }

    @Test
    fun `activation finishing in the background does not run the foreground hook`() = runTest {
        val finishActivation = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val controller = AppLifecycleController(
            scope = backgroundScope,
            onActivate = {
                events += "activate"
                finishActivation.await()
                AutoReconnectDecision.NOTHING_TO_RECONNECT
            },
            onForeground = { events += "foreground" },
            onBackground = { events += "background" },
            onReady = { events += "ready" },
        )

        controller.onEnterForeground()
        runCurrent()
        controller.onEnterBackground()
        finishActivation.complete(Unit)
        runCurrent()

        assertEquals(listOf("activate", "background", "ready"), events)
    }

    @Test
    fun `failed activation clears latch so next foreground retries`() = runTest(UnconfinedTestDispatcher()) {
        val events = mutableListOf<String>()
        val errors = mutableListOf<Throwable>()
        var attempts = 0
        val controllerScope = CoroutineScope(
            SupervisorJob() +
                UnconfinedTestDispatcher(testScheduler) +
                CoroutineExceptionHandler { _, error -> errors += error },
        )
        try {
            val controller = AppLifecycleController(
                scope = controllerScope,
                onActivate = {
                    attempts++
                    events += "activate-$attempts"
                    if (attempts == 1) error("transient init failure")
                    AutoReconnectDecision.NOTHING_TO_RECONNECT
                },
                onForeground = { events += "foreground" },
                onBackground = { events += "background" },
                onReady = { events += "ready" },
            )

            controller.onEnterForeground()
            assertEquals(listOf("transient init failure"), errors.map { it.message })

            controller.onEnterBackground()
            controller.onEnterForeground()

            assertEquals(
                listOf("activate-1", "background", "activate-2", "ready", "foreground"),
                events,
            )
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun `headless activation shares deferred without entering foreground`() = runTest(UnconfinedTestDispatcher()) {
        val events = mutableListOf<String>()
        var activateCalls = 0
        val controller = AppLifecycleController(
            scope = backgroundScope,
            onActivate = {
                activateCalls += 1
                events += "activate"
                AutoReconnectDecision.RECONNECT_BLE
            },
            onForeground = { events += "foreground" },
            onBackground = { events += "background" },
            onReady = { events += "ready" },
            onForegroundChanged = { events += "onScreen=$it" },
        )

        val decision = controller.activateHeadless().await()
        assertEquals(AutoReconnectDecision.RECONNECT_BLE, decision)
        assertEquals(listOf("activate", "ready"), events)
        assertTrue(controller.hasCompletedActivation)

        controller.onEnterForeground()
        assertEquals(1, activateCalls)
        assertEquals(listOf("activate", "ready", "onScreen=true", "foreground"), events)
    }

    @Test
    fun `hasCompletedActivation stays false until activation completes`() = runTest {
        val finishActivation = CompletableDeferred<Unit>()
        val controller = AppLifecycleController(
            scope = backgroundScope,
            onActivate = {
                finishActivation.await()
                AutoReconnectDecision.NOTHING_TO_RECONNECT
            },
            onForeground = {},
            onBackground = {},
        )

        assertFalse(controller.hasCompletedActivation)
        val pending = controller.activateHeadless()
        runCurrent()
        assertFalse(controller.hasCompletedActivation)
        finishActivation.complete(Unit)
        pending.await()
        assertTrue(controller.hasCompletedActivation)
    }
}

class AppStateStagedNavigationTest {
    private lateinit var runtime: TestRustRuntime
    private lateinit var scope: CoroutineScope
    private lateinit var prefs: InMemoryPreferencesStore

    private var selfKeyByte: Byte = RADIO_A_KEY_BYTE

    private val fastBleRetryDelays = listOf(20.milliseconds)

    @BeforeTest
    fun setUp() {
        runtime = TestRustRuntime("mesh-stagednav-")
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        prefs = InMemoryPreferencesStore()
        selfKeyByte = RADIO_A_KEY_BYTE
    }

    @AfterTest
    fun tearDown() {
        scope.cancelAndJoinBlocking()
        runtime.close()
    }

    @Test
    fun disconnectClearsAStagedDeepLinkAndTheOpenChatRoute() = runBlocking {
        val nav = NavigationCoordinator(scope)
        val manager = manager()
        viewModel(manager, nav)

        manager.connectBle(DEVICE_A_MAC)
        nav.stageContactLink(contactLink())
        nav.navigateToChat(CONTACT_ID)
        assertNotNull(nav.chatsSelectedRoute.value)

        manager.disconnect()

        awaitCondition { nav.modalStack.value.isEmpty() && nav.chatsSelectedRoute.value == null }
    }

    @Test
    fun connectingADifferentRadioClearsTheChatRouteStagedOnThePreviousOne() = runBlocking {
        val nav = NavigationCoordinator(scope)
        val manager = manager()
        viewModel(manager, nav)

        manager.connectBle(DEVICE_A_MAC)
        nav.navigateToChat(CONTACT_ID)
        assertNotNull(nav.chatsSelectedRoute.value)

        selfKeyByte = RADIO_B_KEY_BYTE
        manager.connectBle(DEVICE_B_MAC)

        awaitCondition { nav.chatsSelectedRoute.value == null }
    }

    @Test
    fun anAutoReconnectToTheSameRadioKeepsTheOpenConversation() = runBlocking {
        val nav = NavigationCoordinator(scope)
        val links = CopyOnWriteArrayList<TestMeshLink>()
        val manager = manager(
            bleRetryDelays = fastBleRetryDelays,
            link = {
                TestMeshLink(publicKey = ByteArray(SELF_KEY_BYTES) { selfKeyByte }).also { links += it }
            },
        )
        viewModel(manager, nav)

        manager.connectBle(DEVICE_A_MAC)
        nav.navigateToChat(CONTACT_ID)

        links.first().drop(LinkDropReason.CONNECTION_LOST)
        awaitCondition { manager.state.value == RadioConnectionState.Ready(DEVICE_A_MAC.formatted) && links.size >= 2 }

        assertTrue(nav.chatsSelectedRoute.value != null, "an auto-reconnect must not eject an open chat")
    }

    private fun manager(
        bleRetryDelays: List<Duration> = BLE_DEFAULT_RETRY_DELAYS,
        link: (String) -> TestMeshLink = {
            TestMeshLink(publicKey = ByteArray(SELF_KEY_BYTES) { selfKeyByte })
        },
    ): AndroidRadioTransport = AndroidRadioTransport(
        scope = scope,
        links = meshLinkFactory(ble = link),
        nowEpochSeconds = { FIXED_CLOCK_SECONDS },
        bleRetryDelays = bleRetryDelays,
        preferences = prefs,
        intentStore = ConnectionIntentStore(prefs),
        rustHostProvider = runtime.hostProvider,
        rustBridgeProvider = runtime.bridgeProvider,
    )

    private fun viewModel(manager: AndroidRadioTransport, nav: NavigationCoordinator) = AppSessionCoordinator(
        radioTransport = manager,
        intentStore = ConnectionIntentStore(prefs),
        prefs = prefs,
        scope = scope,
        connectionUi = ConnectionUiState(scope),
        navigation = nav,
        deviceStore = runtime.deviceStore,
        contactStore = runtime.contactStore,
    )

    private fun contactLink(): MeshCoreDeepLink.Contact =
        MeshCoreDeepLink.Contact(name = "Bob", publicKey = ByteArray(32) { 0x0B }, type = ContactType.CHAT)

    private suspend fun awaitCondition(condition: suspend () -> Boolean) {
        withTimeout(TIMEOUT_MS) {
            while (!condition()) delay(POLL_MS.milliseconds)
        }
    }

    private companion object {
        val DEVICE_A_MAC = BleMac.parse("AA:BB:CC:DD:EE:01")
        val DEVICE_B_MAC = BleMac.parse("AA:BB:CC:DD:EE:02")
        val CONTACT_ID = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
        const val TIMEOUT_MS = 10_000L
        const val POLL_MS = 10L
        const val FIXED_CLOCK_SECONDS = 1_000.0
        const val SELF_KEY_BYTES = 32
        const val RADIO_A_KEY_BYTE: Byte = 1
        const val RADIO_B_KEY_BYTE: Byte = 2
    }
}

class WifiForegroundReconnectTest {
    private lateinit var runtime: TestRustRuntime
    private lateinit var prefs: InMemoryPreferencesStore

    private val publicKey = ByteArray(PUBLIC_KEY_LENGTH) { 0x01 }
    private val radioId = Uuid.normalized("B0000000-0000-0000-0000-000000000002")

    @BeforeTest
    fun setUp() {
        runtime = TestRustRuntime(
            prefix = "mesh-wifi-foreground-",
            initialDevices = listOf(deviceEntity(listOf(RadioEndpoint.Wifi(HOST, PORT)))),
        )
        prefs = InMemoryPreferencesStore()
    }

    @AfterTest
    fun tearDown() {
        runtime.close()
    }

    @Test
    fun aConnectFaultIsLoggedAndReconcileReturns() = runBlocking {
        val calls = AtomicInteger()
        val harness = harness { _, _, _ ->
            calls.incrementAndGet()
            error("link down")
        }
        try {
            harness.viewModel.reconcileForeground()
            assertEquals(listOf(wifiForegroundReconnectFailedLine("link down")), harness.warnings)
            assertEquals(1, calls.get())
        } finally {
            harness.close()
        }
    }

    @Test
    fun cancellationPropagatesWithoutAFailureLog() = runBlocking {
        val calls = AtomicInteger()
        val harness = harness { _, _, _ ->
            calls.incrementAndGet()
            throw CancellationException("stopped")
        }
        try {
            val thrown = assertFailsWith<CancellationException> {
                harness.viewModel.reconcileForeground()
            }
            assertEquals("stopped", thrown.message)
            assertEquals(emptyList(), harness.warnings)
            assertEquals(1, calls.get())
        } finally {
            harness.close()
        }
    }

    @Test
    fun anErrorPropagatesWithoutAFailureLog() = runBlocking {
        val calls = AtomicInteger()
        val harness = harness { _, _, _ ->
            calls.incrementAndGet()
            throw WifiForegroundProbeError()
        }
        try {
            assertFailsWith<WifiForegroundProbeError> {
                harness.viewModel.reconcileForeground()
            }
            assertEquals(emptyList(), harness.warnings)
            assertEquals(1, calls.get())
        } finally {
            harness.close()
        }
    }

    @Test
    fun repeatedForegroundWifiReconnectsRespectPolicyCooldown() = runBlocking {
        val calls = AtomicInteger()
        var nowSeconds = EPOCH_SECONDS
        val harness = harness(
            clock = { nowSeconds },
            bluetoothAdapterEnabled = { false },
        ) { _, _, _ ->
            calls.incrementAndGet()
            error("link down")
        }
        try {
            harness.viewModel.reconcileForeground()
            assertEquals(1, calls.get(), "Pre-condition witness: first foreground reconnect dials")

            nowSeconds += 10.0
            harness.viewModel.reconcileForeground()
            assertEquals(1, calls.get(), "Second foreground reconnect inside 35s cooldown must be suppressed")

            nowSeconds += 30.0
            harness.viewModel.reconcileForeground()
            assertEquals(2, calls.get(), "Foreground reconnect after 35s cooldown must dial again")
        } finally {
            harness.close()
        }
    }

    private suspend fun harness(
        clock: () -> Double = { EPOCH_SECONDS },
        bluetoothAdapterEnabled: () -> Boolean = { true },
        connect: (String, Int, suspend () -> TcpProbeResult) -> MeshLink,
    ): Harness {
        val handle = DeviceSelectionFilter.wifiTransportHandle(HOST, PORT)
        prefs.persistLastConnection(radioId, "Radio", handle = handle)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val logScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val warnings = mutableListOf<String>()
        val logger = PersistentLogger(
            scope = logScope,
            category = "AppState",
            record = { entry -> recordWarning(warnings, entry) },
        )
        val manager = AndroidRadioTransport(
            scope = scope,
            links = meshLinkFactory(
                ble = { TestMeshLink(publicKey = publicKey) },
                wifi = connect,
                bluetoothAdapterEnabled = bluetoothAdapterEnabled,
            ),
            nowEpochSeconds = clock,
            preferences = prefs,
            intentStore = ConnectionIntentStore(prefs),
            rustHostProvider = runtime.hostProvider,
            rustBridgeProvider = runtime.bridgeProvider,
        )
        val viewModel = AppSessionCoordinator(
            radioTransport = manager,
            intentStore = ConnectionIntentStore(prefs),
            prefs = prefs,
            scope = scope,
            connectionUi = ConnectionUiState(scope),
            navigation = NavigationCoordinator(scope),
            logger = logger,
            deviceStore = runtime.deviceStore,
            contactStore = runtime.contactStore,
        )
        return Harness(scope, logScope, viewModel, warnings)
    }

    private fun recordWarning(warnings: MutableList<String>, entry: DebugLogEntryDto) {
        if (entry.level == DebugLogLevel.WARNING) warnings += entry.message
    }

    private fun deviceEntity(endpoints: List<RadioEndpoint>) = seedDevice(radioId, publicKey, endpoints)

    private class Harness(
        private val scope: CoroutineScope,
        private val logScope: CoroutineScope,
        val viewModel: AppSessionCoordinator,
        val warnings: List<String>,
    ) {
        suspend fun close() {
            scope.cancel()
            logScope.cancel()
            withTimeout(AWAIT_TIMEOUT_MS) {
                scope.coroutineContext.job.join()
                logScope.coroutineContext.job.join()
            }
        }
    }

    private companion object {
        const val HOST = "10.0.0.5"
        const val PORT = 4403
        const val PUBLIC_KEY_LENGTH = 32
        const val EPOCH_SECONDS = 1_000.0
        const val AWAIT_TIMEOUT_MS = 5_000L
    }
}

private class WifiForegroundProbeError : Error("probe")
