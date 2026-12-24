package one.meshcore.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.ConnectionMethod
import one.meshcore.backup.RegionSelection
import one.meshcore.backup.RegionSource
import one.meshcore.billing.BillingClient
import one.meshcore.billing.EntitlementReconciler
import one.meshcore.billing.EntitlementStore
import one.meshcore.billing.OwnedPurchase
import one.meshcore.billing.ProductDetails
import one.meshcore.billing.PurchaseQueryResult
import one.meshcore.billing.PurchaseResult
import one.meshcore.billing.PurchaseState
import one.meshcore.billing.StoreCatalog
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.CompanionAssociateResult
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.ConnectionIntentStore
import one.meshcore.connection.ConnectionUiState
import one.meshcore.connection.MeshLinkFactory
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.RadioEndpoint
import one.meshcore.connection.TransportType
import one.meshcore.connection.meshLinkFactory
import one.meshcore.connection.persistLastConnection
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.RegionSelectionStore
import one.meshcore.testing.persistence.seedDevice
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultConnectionCoordinatorTest {
    private lateinit var runtime: TestRustRuntime
    private lateinit var prefs: InMemoryPreferencesStore
    private val extraRuntimes = mutableListOf<TestRustRuntime>()

    @BeforeTest
    fun setUp() {
        runtime = TestRustRuntime("default-conn-coord-")
        prefs = InMemoryPreferencesStore()
    }

    @AfterTest
    fun tearDown() {
        extraRuntimes.forEach { it.close() }
        extraRuntimes.clear()
        runtime.close()
    }

    @Test
    fun onboardingStateChecksReflectRegionAndCompletion() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = createCoordinator(scope = scope)
            assertFalse(coordinator.regionAlreadySet())
            assertFalse(coordinator.hasCompletedOnboarding())

            RegionSelectionStore.save(prefs, RegionSelection(countryCode = "US", source = RegionSource.MANUAL))
            prefs.putBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING, true)
            assertTrue(coordinator.regionAlreadySet())
            assertTrue(coordinator.hasCompletedOnboarding())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun companionSyncAndPresenceBootFallbackInvokeHooks() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val syncedHandles = mutableListOf<Collection<String>>()
            var reconnectPrompts = 0
            val registry = object : CompanionDeviceRegistry {
                override val isAvailable = true
                override fun associations() = listOf(CompanionAssociation(handle = "AA:BB:CC", name = "MyRadio"))
                override suspend fun associate() = CompanionAssociateResult.Unavailable
                override fun disassociate(handle: String) = Unit
                override fun syncObservedPresence(handles: Collection<String>) {
                    syncedHandles += handles
                }
            }
            val coordinator = createCoordinator(
                scope = scope,
                companionDevices = registry,
                startAfterBoot = { false },
                onPostReconnectPrompt = { reconnectPrompts += 1 },
            )
            val id = Uuid.normalized("D0000000-0000-0000-0000-000000000050")
            val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000050")
            prefs.persistLastConnection(id, radio, "MyRadio", handle = "AA:BB:CC")

            coordinator.syncCompanionPresence()
            assertEquals(listOf(setOf("AA:BB:CC")), syncedHandles.map { it.toSet() })

            coordinator.onCompanionDeviceAppeared("AA:BB:CC")
            withContext(Dispatchers.Default) {
                withTimeout(2_000L) {
                    while (reconnectPrompts == 0) delay(10L)
                }
            }
            assertEquals(1, reconnectPrompts)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun startPurchaseUpdatesCollectorStartsOnceAndResetsOnFailure() = runTest(UnconfinedTestDispatcher()) {
        val updates = MutableSharedFlow<List<OwnedPurchase>>(extraBufferCapacity = 4)
        val client = object : BillingClient {
            override val purchaseUpdates: Flow<List<OwnedPurchase>> = updates
            override suspend fun queryProductDetails(productIds: List<String>) = emptyList<ProductDetails>()
            override suspend fun launchPurchase(productId: String) = PurchaseResult.Cancelled(productId)
            override suspend fun queryOwnedPurchases() = PurchaseQueryResult.Available(emptyList())
            override suspend fun acknowledge(purchaseToken: String) = true
            override suspend fun consume(purchaseToken: String) = true
        }
        val entitlements = EntitlementStore()
        val reconciler = EntitlementReconciler(entitlements, client)

        val coordinator = BillingStartupCoordinator(
            appScope = backgroundScope,
            billingClient = lazyOf(client),
            entitlementReconciler = lazyOf(reconciler),
            isBillingEnabled = true,
            onWarning = { error(it) },
        )
        coordinator.ensurePurchaseUpdatesCollectorStarted()
        coordinator.ensurePurchaseUpdatesCollectorStarted()
        assertEquals(1, updates.subscriptionCount.value)
        updates.emit(
            listOf(
                OwnedPurchase(
                    productIds = listOf(StoreCatalog.THEME_BUNDLE),
                    purchaseToken = "tok-kmp",
                    state = PurchaseState.PURCHASED,
                    isAcknowledged = true,
                ),
            ),
        )
        runCurrent()
        advanceUntilIdle()
        assertTrue(entitlements.isOwned(StoreCatalog.THEME_BUNDLE))
    }

    @Test
    fun removePairingForRetryClearsUnsavedSavedAndRowUuidHandlesWithoutTouchingRemovals() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val disassociated = mutableListOf<String>()
            val removalsFlow = MutableSharedFlow<List<CompanionAssociation>>(replay = 1)
            lateinit var exposedManager: AndroidRadioTransport
            val coordinator = createCoordinator(
                scope = scope,
                companionDevices = object : CompanionDeviceRegistry {
                    override val isAvailable = true
                    override fun associations() = listOf(CompanionAssociation("AA:BB:CC:DD:EE:FF", "Radio"))
                    override suspend fun associate() = CompanionAssociateResult.Unavailable
                    override fun disassociate(handle: String) {
                        disassociated += handle
                    }

                    override val associationRemovals: Flow<List<CompanionAssociation>> = removalsFlow
                },
                onManagerCreated = { exposedManager = it },
            )

            exposedManager.noteWantsConnection()
            coordinator.removePairingForRetry("aa:bb:cc:dd:ee:ff")
            assertEquals(listOf("aa:bb:cc:dd:ee:ff"), disassociated)
            assertEquals(RadioConnectionState.Disconnected.Idle, exposedManager.state.value)
            assertFalse(exposedManager.wantsConnection)
            assertFalse(exposedManager.pairingInProgress)
            assertTrue(removalsFlow.replayCache.isEmpty())

            disassociated.clear()
            val rowId1 = Uuid.normalized("00000000-0000-0000-0000-000000000011")
            val runtime1 = TestRustRuntime(
                prefix = "default-conn-coord-1-",
                initialDevices = listOf(
                    seedDevice(
                        rowId1,
                        rowId1,
                        ByteArray(32) { 0x11 },
                        listOf(ConnectionMethod.Bluetooth(rowId1, "AA:BB:CC:DD:EE:FF")),
                    ),
                ),
            ).also { extraRuntimes += it }
            val coordinator1 = createCoordinator(
                scope = scope,
                testRuntime = runtime1,
                companionDevices = object : CompanionDeviceRegistry {
                    override val isAvailable = true
                    override fun associations() = listOf(CompanionAssociation("AA:BB:CC:DD:EE:FF", "Radio"))
                    override suspend fun associate() = CompanionAssociateResult.Unavailable
                    override fun disassociate(handle: String) {
                        disassociated += handle
                    }

                    override val associationRemovals: Flow<List<CompanionAssociation>> = removalsFlow
                },
            )
            coordinator1.removePairingForRetry("aa:bb:cc:dd:ee:ff")
            assertEquals(listOf("AA:BB:CC:DD:EE:FF"), disassociated)
            assertTrue(coordinator1.listSavedDevices().isEmpty())

            disassociated.clear()
            val rowId2 = Uuid.normalized("00000000-0000-0000-0000-000000000022")
            val runtime2 = TestRustRuntime(
                prefix = "default-conn-coord-2-",
                initialDevices = listOf(
                    seedDevice(
                        rowId2,
                        rowId2,
                        ByteArray(32) { 0x22 },
                        listOf(ConnectionMethod.Bluetooth(rowId2, "11:22:33:44:55:66")),
                    ),
                ),
            ).also { extraRuntimes += it }
            val coordinator2 = createCoordinator(
                scope = scope,
                testRuntime = runtime2,
                companionDevices = object : CompanionDeviceRegistry {
                    override val isAvailable = true
                    override fun associations() = listOf(CompanionAssociation("11:22:33:44:55:66", "Radio"))
                    override suspend fun associate() = CompanionAssociateResult.Unavailable
                    override fun disassociate(handle: String) {
                        disassociated += handle
                    }

                    override val associationRemovals: Flow<List<CompanionAssociation>> = removalsFlow
                },
            )
            coordinator2.removePairingForRetry(rowId2.value)
            assertEquals(listOf("11:22:33:44:55:66"), disassociated)
            assertFalse(rowId2.value in disassociated)
            assertTrue(coordinator2.listSavedDevices().isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedWifiConnectRetainsServiceForReconnectWhileDisconnectAndIdleReconnectStopIt() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val starts = AtomicInteger()
            val stops = AtomicInteger()
            val wifiError = IllegalStateException("refused")
            val failingWifiLink = TestMeshLink().apply { failConnectWith = wifiError }
            lateinit var exposedManager: AndroidRadioTransport
            val coordinator = createCoordinator(
                scope = scope,
                links = meshLinkFactory(
                    ble = { TestMeshLink() },
                    wifi = { _, _, _ -> failingWifiLink },
                ),
                onStartService = { starts.incrementAndGet() },
                onStopService = { stops.incrementAndGet() },
                onManagerCreated = { exposedManager = it },
            )

            assertFailsWith<IllegalStateException> { coordinator.connectViaWiFi("10.0.0.5", 4403) }
            assertEquals(1, starts.get())
            assertEquals(0, stops.get())
            assertTrue(exposedManager.wantsConnection)
            assertEquals(RadioEndpoint.Wifi("10.0.0.5", 4403), exposedManager.currentEndpoint)
            assertEquals(TransportType.WIFI, exposedManager.currentTransportType)
            assertTrue(exposedManager.shouldMaintainConnectionService)

            coordinator.disconnect()
            assertEquals(1, stops.get())
            assertFalse(exposedManager.shouldMaintainConnectionService)

            prefs.persistLastConnection(
                Uuid.normalized("D1000000-0000-0000-0000-000000000009"),
                Uuid.normalized("D1000000-0000-0000-0000-000000000010"),
                "Missing Radio",
                "AA:BB:CC:DD:EE:09",
            )
            assertFalse(coordinator.reconnectLastDevice())
            assertEquals(2, starts.get())
            assertEquals(2, stops.get())
            assertFalse(exposedManager.shouldMaintainConnectionService)
        } finally {
            scope.cancel()
        }
    }

    private fun createCoordinator(
        scope: CoroutineScope,
        testRuntime: TestRustRuntime = runtime,
        companionDevices: CompanionDeviceRegistry = object : CompanionDeviceRegistry {
            override val isAvailable = false
            override fun associations() = emptyList<CompanionAssociation>()
            override suspend fun associate() = CompanionAssociateResult.Unavailable
            override fun disassociate(handle: String) = Unit
        },
        startAfterBoot: () -> Boolean = { true },
        onPostReconnectPrompt: () -> Unit = {},
        links: MeshLinkFactory = meshLinkFactory(ble = { TestMeshLink() }),
        onStartService: () -> Unit = {},
        onStopService: () -> Unit = {},
        onManagerCreated: (AndroidRadioTransport) -> Unit = {},
    ): AppSessionCoordinator {
        val intentStore = ConnectionIntentStore(prefs)
        val connectionUi = ConnectionUiState(scope)
        val navigation = NavigationCoordinator(scope, prefs)
        val manager = AndroidRadioTransport(
            scope = scope,
            links = links,
            nowEpochSeconds = { 1_700_000_000.0 },
            preferences = prefs,
            rustHostProvider = testRuntime.hostProvider,
            rustBridgeProvider = testRuntime.bridgeProvider,
        )
        onManagerCreated(manager)
        val activePartition = ActivePartitionTracker(
            rustHostProvider = testRuntime.hostProvider,
            scope = scope,
            preferences = prefs,
            liveRadioId = { manager.radioId },
        )
        return AppSessionCoordinator(
            radioTransport = manager,
            intentStore = intentStore,
            prefs = prefs,
            scope = scope,
            connectionUi = connectionUi,
            navigation = navigation,
            deviceStore = testRuntime.deviceStore,
            contactStore = testRuntime.contactStore,
            companionDevices = companionDevices,
            activePartition = lazyOf(activePartition),
            serviceBridge = object : ConnectionServiceBridge {
                override fun startConnectionService() = onStartService()
                override fun stopConnectionService() = onStopService()
                override fun startConnectionServiceAfterBoot(): Boolean = startAfterBoot()
                override fun postReconnectPromptNotification() = onPostReconnectPrompt()
            },
        )
    }
}
