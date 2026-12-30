package one.meshcore.tools.livemap

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.connection.BleAvailability
import one.meshcore.connection.BleScanController
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.MutableActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.ScannedDevice
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.ListInvalidationBus
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.model.Uuid
import one.meshcore.notification.PlatformNotificationPoster
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.ConnectedRadioIdentity
import one.meshcore.rust.HostServicesRuntime
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.generationOrNull
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.rust.stores.RustMeshNodeDirectoryStore
import one.meshcore.rust.stores.RustRxLogStore
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.RxLogStore
import one.meshcore.tools.livemap.ui.LiveMapScreenViewModel
import one.meshcore.transport.MeshLink
import one.meshcore.transport.WakeLockGuard
import one.meshcore.transport.WakefulScheduler
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LiveMapSubscriptionOrderingTest {
    private val mainDispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun syncSubscriptionAcquiresLeaseBeforeListAndDeduplicatesBufferedEntries() = runTest(mainDispatcher) {
        TestRustRuntime("mc1-livemap-order-").use { rt ->
            val linkKey = ByteArray(32) { 0x55 }
            val link = TestMeshLink(publicKey = linkKey, nodeName = "LiveMapNode")
            val radioId = rt.connectLink(link)
            val gen = checkNotNull(rt.host.connectionState.value.generationOrNull)
            val rxLogStore = RustRxLogStore(
                hostProvider = RustRuntimeHostProvider { rt.host },
                scope = backgroundScope,
                activeRadioId = MutableStateFlow<Uuid?>(radioId).asStateFlow(),
            )
            val services = RustHostServices(
                host = rt.host,
                runtime = HostServicesRuntime(
                    scope = backgroundScope,
                    nowEpochSeconds = { rt.host.nowUnixSecs().toDouble() },
                ),
            )
            try {
                services.activateSession(
                    ConnectedRadioIdentity(
                        radioId = radioId,
                        selfPublicKey = linkKey,
                        selfNodeName = "LiveMapNode",
                    ),
                )
                val activeSession = MutableActiveSessionProvider().apply {
                    mutableConnectionState.value = RadioConnectionState.Ready("LiveMapNode")
                    mutableServices.value = services
                    mutableActiveRadioId.value = radioId
                }
                val prefs = InMemoryPreferencesStore()
                val hostProvider = RustRuntimeHostProvider { rt.host }
                val activePartition = ActivePartitionTracker(
                    rustHostProvider = hostProvider,
                    scope = backgroundScope,
                    preferences = prefs,
                    liveRadioId = { radioId },
                    activeRadioIdFlow = activeSession.activeRadioId,
                )

                val listStarted = CompletableDeferred<Unit>()
                val listGate = CompletableDeferred<List<RxLogEntry>>()
                var streamingEnabledAtListStart = false
                val gatedStore = object : RxLogStore {
                    override val snapshot: StateFlow<List<RxLogEntry>> =
                        MutableStateFlow<List<RxLogEntry>>(emptyList()).asStateFlow()

                    override suspend fun list(radioID: Uuid): List<RxLogEntry> {
                        streamingEnabledAtListStart = rt.host.isRxLogStreamingEnabled.value
                        listStarted.complete(Unit)
                        return listGate.await()
                    }

                    override suspend fun clear(radioID: Uuid) = Unit
                }

                val vm = LiveMapScreenViewModel(
                    activeSession = activeSession,
                    activePartition = activePartition,
                    contactStore = rt.contactStore,
                    rxLogStore = gatedStore,
                    discoveredNodeStore = rt.discoveredNodeStore,
                    meshNodeDirectoryStore = RustMeshNodeDirectoryStore(hostProvider),
                    runtimeChannels = AppRuntimeChannels(),
                    activeDeviceSettings = ActiveDeviceSettings(
                        scope = backgroundScope,
                        deviceStore = RustDeviceStore(hostProvider),
                        activeSession = activeSession,
                        preferences = prefs,
                    ),
                    platformPorts = StubHostTransportCapabilities,
                    preferences = prefs,
                    mapDisplayPreferences = MapDisplayPreferencesStore(prefs, backgroundScope),
                    listInvalidationBus = ListInvalidationBus(),
                )

                rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x10), rt.host.currentClock()) }
                val seedEntry = awaitCondition {
                    rxLogStore.list(radioId).singleOrNull()
                }

                vm.activate()
                pollUntil { listStarted.isCompleted }

                assertTrue(streamingEnabledAtListStart, "streaming must be enabled before store.list runs")

                rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x20), rt.host.currentClock()) }
                val overlapEntry = awaitCondition {
                    rxLogStore.list(radioId).firstOrNull { it.id != seedEntry.id }
                }

                rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x25), rt.host.currentClock()) }
                val liveOnlyDuringLoadEntry = awaitCondition {
                    rxLogStore.list(radioId).firstOrNull { it.id != seedEntry.id && it.id != overlapEntry.id }
                }

                listGate.complete(listOf(overlapEntry, seedEntry))
                advanceTimeBy(LiveMapScreenViewModel.TIMELINE_COALESCE_WINDOW_MS)
                runCurrent()

                rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x30), rt.host.currentClock()) }
                val afterLoadEntry = awaitCondition {
                    rxLogStore.list(radioId).firstOrNull {
                        it.id != seedEntry.id &&
                            it.id != overlapEntry.id &&
                            it.id != liveOnlyDuringLoadEntry.id
                    }
                }
                pollUntil {
                    advanceTimeBy(LiveMapScreenViewModel.TIMELINE_COALESCE_WINDOW_MS)
                    vm.state.value.arrivals.any { it.id == afterLoadEntry.id }
                }

                val arrivals = vm.state.value.arrivals
                val arrivalIds = arrivals.map { it.id }
                assertEquals(
                    setOf(seedEntry.id, overlapEntry.id, liveOnlyDuringLoadEntry.id, afterLoadEntry.id),
                    arrivalIds.toSet(),
                )
                assertEquals(4, arrivals.size, "expected 0 dropped and 0 duplicated arrivals")

                vm.deactivate()
                runCurrent()
                assertFalse(rt.host.isRxLogStreamingEnabled.value)
            } finally {
                services.close()
            }
        }
    }

    private fun rxFrame(tag: Byte): ByteArray =
        byteArrayOf(0x88.toByte(), 24, (-70).toByte(), 0x15, 0, 0x11, 0x22, 0x33, tag)

    private fun TestScope.pollUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            runCurrent()
            if (condition()) return
            if (System.nanoTime() >= deadline) error("Timed out after ${timeoutMs}ms waiting for condition")
            Thread.sleep(2L)
        }
    }

    private suspend fun <T : Any> TestScope.awaitCondition(timeoutMs: Long = 5_000L, probe: suspend () -> T?): T {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            runCurrent()
            probe()?.let { return it }
            if (System.nanoTime() >= deadline) error("Timed out after ${timeoutMs}ms waiting for value")
            Thread.sleep(2L)
        }
    }
}

private object StubHostTransportCapabilities : HostTransportCapabilities {
    override val locationService: LocationService? = null
    override val isOfflineFlow: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
    override val bleScanController: BleScanController = object : BleScanController {
        override val availability: StateFlow<BleAvailability> =
            MutableStateFlow(BleAvailability.READY).asStateFlow()
        override val devices: StateFlow<List<ScannedDevice>> = MutableStateFlow<List<ScannedDevice>>(emptyList())
        override fun startScan() = Unit
        override fun stopScan() = Unit
    }
    override val notificationPoster: PlatformNotificationPoster? = null
    override val companionDeviceRegistry: CompanionDeviceRegistry? = null
    override val isBillingEnabled: Boolean = false
    override val wakefulScheduler: WakefulScheduler = WakefulScheduler.CoroutineDelay
    override val wakeLockGuard: WakeLockGuard? = null

    override fun createBleLink(deviceId: String, reconnect: Boolean): MeshLink = error("unused")
    override fun isDarkAppearancePreferred(): Boolean = false
    override fun isNetworkOffline(): Boolean = false
    override fun isNotificationsAuthorized(): Boolean = false
    override fun logNotificationDiagnostic(message: String) = Unit
}
