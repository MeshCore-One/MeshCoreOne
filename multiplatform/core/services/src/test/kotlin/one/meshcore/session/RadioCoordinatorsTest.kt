package one.meshcore.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.RegionSelection
import one.meshcore.backup.RegionSource
import one.meshcore.channel.RegionDiscoverUiResult
import one.meshcore.chat.ChatDraftEditors
import one.meshcore.chat.DraftStore
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.BleMac
import one.meshcore.connection.CompanionAssociateResult
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.ConnectionIntentStore
import one.meshcore.connection.ConnectionUiState
import one.meshcore.connection.MutableActiveSessionProvider
import one.meshcore.connection.RadioEndpoint
import one.meshcore.connection.adoptOfflineScope
import one.meshcore.connection.lastConnectedReconnectRadioId
import one.meshcore.connection.meshLinkFactory
import one.meshcore.connection.persistLastConnection
import one.meshcore.contact.CONTACT_FLOOD_PATH_SENTINEL
import one.meshcore.contact.PrefsStaleNodeCleanupPreferences
import one.meshcore.contact.StaleNodeCleanupScheduler
import one.meshcore.contact.StaleNodeRemovalResult
import one.meshcore.di.AppClock
import one.meshcore.di.AppLoggers
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.CliTerminalReset
import one.meshcore.di.ListInvalidationBus
import one.meshcore.map.GeocodeResult
import one.meshcore.map.Geocoder
import one.meshcore.map.LatLng
import one.meshcore.map.LocationAuthorizationStatus
import one.meshcore.map.LocationService
import one.meshcore.map.LocationServiceError
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.SendAdvertShortcutOutcome
import one.meshcore.notification.ActiveConversationState
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.pathedit.RecentHopsStore
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.remotenode.NeighborSortOrder
import one.meshcore.remotenode.RepeaterAdminLogin
import one.meshcore.remotenode.login
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.bridge.RustBridgeClock
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.rust.stores.RustDebugLogStore
import one.meshcore.rust.stores.RustDiscoveredNodeStore
import one.meshcore.rust.stores.RustRoomMembershipStore
import one.meshcore.rust.stores.RustRxLogStore
import one.meshcore.rust.stores.RustUnreadCountsStore
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.DebugLogBuffer
import one.meshcore.settings.DeviceLocationPreferences
import one.meshcore.settings.PlatformDiagnostics
import one.meshcore.settings.RegionSelectionStore
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.tools.ServiceToolsCliRemoteBridge
import one.meshcore.transport.MeshLink
import one.meshcore.transport.WakefulScheduler
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration

class RadioCoordinatorsTest {
    private lateinit var runtime: TestRustRuntime
    private lateinit var prefs: InMemoryPreferencesStore

    @BeforeTest
    fun setUp() {
        runtime = TestRustRuntime("radio-coords-")
        prefs = InMemoryPreferencesStore()
    }

    @AfterTest
    fun tearDown() {
        runtime.close()
    }

    @Test
    fun observerLoadsInitialOfflineDataOnce() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000010")
            val handle = "AA:BB:CC:DD:EE:01"
            seedDevices(listOf(deviceEntity(radioId, manufacturerName = "RAK 4631")))
            checkNotNull(runtime.deviceStore.fetchDeviceByRadioId(radioId))
            prefs.persistLastConnection(radioId, "FieldNode", handle = handle)

            val h = createHarness(scope)
            h.appState.awaitInitialOfflineData()
            h.appState.awaitInitialOfflineData()
            assertEquals(0, h.channels.unreadCount.value)
            assertEquals(32, h.channels.selfPublicKeyBytes.value?.size ?: -1)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun refreshUnreadFallsBackToRadioIdForOfflineAdoptedBackupDevice() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000020")
            val pubKey = ByteArray(32) { 0x2A }
            seedDevices(
                listOf(
                    deviceEntity(radioId, manufacturerName = "Heltec V3").copy(
                        publicKey = pubKey,
                        maxContacts = 42,
                        maxChannels = 12,
                    ),
                ),
            )
            prefs.adoptOfflineScope(radioId, "BackupNode")
            assertEquals(null, prefs.lastConnectedReconnectRadioId())

            val h = createHarness(scope)
            h.appState.awaitInitialOfflineData()

            assertTrue(h.channels.selfPublicKeyBytes.value?.contentEquals(pubKey) == true)
            assertEquals(42, h.channels.maxContactsCap.value)
            assertEquals(12, h.channels.maxChannelsCap.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun settingsCommandsSaveRegionAndReturnNotConnectedWhenOffline() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val h = createHarness(scope)
            val region = RegionSelection(
                countryCode = "US",
                administrativeAreaCode = "CA",
                source = RegionSource.MANUAL,
            )
            RegionSelectionStore.save(prefs, region)

            val observedRegion = withContext(Dispatchers.Default) {
                withTimeout(5_000L) {
                    h.activeDeviceSettings.state.first { it.region == region }.region
                }
            }
            assertEquals(region, observedRegion)
            assertEquals(region, RegionSelectionStore.load(prefs))
            assertEquals(
                SendAdvertShortcutOutcome.NotConnected,
                h.settings.sendSelfAdvert(flood = true, allowLocationPrompt = false),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun lifecycleControllerClearsLogsAndFormatsDiagnosticsExport() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var crashDeletedCount = 0
            val h = createHarness(scope, onDeleteCrash = { crashDeletedCount += 1 })

            val exported = h.diagnostics.exportDebugLogsText()
            assertTrue(exported.contains("1.2.3"))
            assertTrue(exported.contains("PixelTest"))
            assertEquals(0, h.lifecycle.unfavoritedCount())

            h.diagnostics.clearDebugLogs()
            assertEquals(1, crashDeletedCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun removeDeviceDisassociatesCompanionOnIoDispatcher() = runTest {
        val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "test-cdm-io") }
        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "test-cdm-main") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000030")
        val handle = "AA:BB:CC:DD:EE:30"
        val pairedRuntime = TestRustRuntime(
            prefix = "radio-coords-remove-",
            initialDevices = listOf(
                deviceEntity(radioId, manufacturerName = "RAK 4631").copy(
                    endpoints = listOf(RadioEndpoint.Ble(BleMac.parse(handle))),
                ),
            ),
        )
        try {
            checkNotNull(pairedRuntime.deviceStore.fetchDeviceByRadioId(radioId))
            prefs.persistLastConnection(radioId, "FieldNode", handle = handle)

            val disassociatedThreads = mutableListOf<Pair<String, String>>()
            val h = createHarness(
                scope = scope,
                testRuntime = pairedRuntime,
                ioDispatcher = ioDispatcher,
                mainDispatcher = mainDispatcher,
                onDisassociate = { disassociatedHandle ->
                    disassociatedThreads += disassociatedHandle to Thread.currentThread().name
                },
            )
            h.lifecycle.removeDevice(targetRadioId = radioId, deleteData = false)

            assertEquals(listOf(handle to "test-cdm-io"), disassociatedThreads)
        } finally {
            scope.cancel()
            pairedRuntime.close()
            ioExecutor.shutdownNow()
            mainExecutor.shutdownNow()
        }
    }

    @Test
    fun regionDiscoveryQueriesRepeaterViaRustAndPersistsNewRegions() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = AdvancingTestClock()
        val scheduler = FastAdvancingScheduler(clock)
        val rustRuntime = TestRustRuntime(
            prefix = "radio-coords-region-",
            clock = clock,
            wakefulScheduler = scheduler,
        )
        val selfKey = ByteArray(32) { 0x11 }
        val repeaterKey = ByteArray(32) { 0x44 }
        val link = regionDiscoveryLink(
            selfPublicKey = selfKey,
            repeaterPublicKey = repeaterKey,
            repeaterRegionsPayload = "*,Existing,Cascades,Alps",
        )
        try {
            val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000020")
            rustRuntime.seedBackup(
                devices = listOf(
                    deviceEntity(radioId, manufacturerName = "RAK 4631")
                        .copy(publicKey = selfKey, knownRegions = listOf("Existing")),
                ),
                contacts = listOf(
                    testContactDto(
                        id = Uuid.normalized("B0000000-0000-0000-0000-000000000020"),
                        radioID = radioId,
                        publicKey = repeaterKey,
                        name = "RidgeRep",
                        typeRawValue = ContactType.REPEATER.raw,
                        outPathLength = CONTACT_FLOOD_PATH_SENTINEL,
                        outPath = ByteArray(0),
                    ),
                ),
            )
            val h = createHarness(scope, testRuntime = rustRuntime, linkFactory = { link })
            h.appState.startRadioSessionObservers()
            withTimeout(10_000L) {
                h.manager.connectBle(BleMac.parse("AA:BB:CC:DD:EE:20"))
                h.channels.connectedKnownRegions.first { it == listOf("Existing") }
            }
            assertEquals(radioId, h.manager.radioId)
            scheduler.allowAdvance()

            val channelInfoResult = withTimeout(10_000L) {
                h.settings.runRegionDiscoveryForChannelInfo()
            }
            assertEquals(
                RegionDiscoverUiResult.Completed(newRegions = listOf("Alps", "Cascades"), allTableFull = false),
                channelInfoResult,
            )
            assertEquals(
                listOf("Existing"),
                rustRuntime.deviceStore.fetchDeviceByRadioId(radioId)?.knownRegions,
            )
            val sentCmds = link.sentFrames.mapNotNull { it.firstOrNull()?.toInt()?.and(0xFF) }
            assertTrue(sentCmds.contains(0x37))
            assertTrue(sentCmds.contains(0x1E))
            assertTrue(sentCmds.contains(0x09))
            assertTrue(sentCmds.contains(0x39))
            assertTrue(sentCmds.contains(0x0D))

            val advancedResult = withTimeout(10_000L) {
                h.settings.runRegionDiscoveryForAdvanced()
            }
            assertEquals(
                RegionDiscoverUiResult.Completed(newRegions = listOf("Alps", "Cascades"), allTableFull = false),
                advancedResult,
            )
            val expectedRegions = listOf("Existing", "Alps", "Cascades")
            assertEquals(expectedRegions, rustRuntime.deviceStore.fetchDeviceByRadioId(radioId)?.knownRegions)
            withTimeout(10_000L) {
                h.channels.connectedKnownRegions.first { it == expectedRegions }
            }
            assertEquals(expectedRegions, h.channels.connectedKnownRegions.value)

            h.manager.disconnect()
        } finally {
            scope.cancel()
            rustRuntime.close()
        }
    }

    @Test
    fun cancelledRegionDiscoveryCancelsRustEngineSoNextRunSucceeds() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = AdvancingTestClock()
        val firstProbeSent = CompletableDeferred<Unit>()
        val listenScheduled = CompletableDeferred<Unit>()
        val listenCancelled = CompletableDeferred<Unit>()
        val scheduler = FastAdvancingScheduler(
            clock = clock,
            onDelayScheduled = { duration ->
                if (firstProbeSent.isCompleted && duration.inWholeMilliseconds >= 14_000L) {
                    listenScheduled.complete(Unit)
                }
            },
            onDelayCancelled = { duration ->
                if (listenScheduled.isCompleted && duration.inWholeMilliseconds >= 14_000L) {
                    listenCancelled.complete(Unit)
                }
            },
        )
        val rustRuntime = TestRustRuntime(
            prefix = "radio-coords-region-cancel-",
            clock = clock,
            wakefulScheduler = scheduler,
        )
        val selfKey = ByteArray(32) { 0x12 }
        val repeaterKey = ByteArray(32) { 0x55 }
        val link = regionDiscoveryLink(
            selfPublicKey = selfKey,
            repeaterPublicKey = repeaterKey,
            repeaterRegionsPayload = "Sierras",
            onDiscoverProbeSent = { firstProbeSent.complete(Unit) },
        )
        try {
            val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000021")
            rustRuntime.seedBackup(
                devices = listOf(
                    deviceEntity(radioId, manufacturerName = "RAK 4631").copy(publicKey = selfKey),
                ),
                contacts = listOf(
                    testContactDto(
                        id = Uuid.normalized("B0000000-0000-0000-0000-000000000021"),
                        radioID = radioId,
                        publicKey = repeaterKey,
                        name = "PeakRep",
                        typeRawValue = ContactType.REPEATER.raw,
                        outPathLength = 0,
                        outPath = ByteArray(0),
                    ),
                ),
            )
            val h = createHarness(scope, testRuntime = rustRuntime, linkFactory = { link })
            withTimeout(10_000L) {
                h.manager.connectBle(BleMac.parse("AA:BB:CC:DD:EE:21"))
            }

            val firstRun = scope.launch { h.settings.runRegionDiscoveryForChannelInfo() }
            withTimeout(10_000L) {
                firstProbeSent.await()
                listenScheduled.await()
            }
            firstRun.cancelAndJoin()
            withTimeout(10_000L) {
                listenCancelled.await()
            }
            scheduler.allowAdvance()

            val secondResult = withTimeout(10_000L) {
                h.settings.runRegionDiscoveryForChannelInfo()
            }
            assertEquals(
                RegionDiscoverUiResult.Completed(newRegions = listOf("Sierras"), allTableFull = false),
                secondResult,
            )
            assertEquals(2, link.sentFrames.count { it.firstOrNull()?.toInt()?.and(0xFF) == 0x37 })

            h.manager.disconnect()
        } finally {
            scope.cancel()
            rustRuntime.close()
        }
    }

    @Test
    fun toolsCliRemoteBridgeLogsInViaRustWithoutKotlinSessionSave() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = AdvancingTestClock()
        val scheduler = FastAdvancingScheduler(clock)
        val rustRuntime = TestRustRuntime(
            prefix = "radio-coords-tools-cli-login-",
            clock = clock,
            wakefulScheduler = scheduler,
        )
        val selfKey = ByteArray(32) { 0x13 }
        val repeaterKey = ByteArray(32) { 0x66 }
        val link = regionDiscoveryLink(
            selfPublicKey = selfKey,
            repeaterPublicKey = repeaterKey,
            repeaterRegionsPayload = "Cascades",
        )
        try {
            val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000022")
            val repeaterContact = testContactDto(
                id = Uuid.normalized("B0000000-0000-0000-0000-000000000022"),
                radioID = radioId,
                publicKey = repeaterKey,
                name = "RidgeRep",
                typeRawValue = ContactType.REPEATER.raw,
                outPathLength = 0,
                outPath = ByteArray(0),
            )
            rustRuntime.seedBackup(
                devices = listOf(
                    deviceEntity(radioId, manufacturerName = "RAK 4631").copy(publicKey = selfKey),
                ),
                contacts = listOf(repeaterContact),
            )
            val h = createHarness(scope, testRuntime = rustRuntime, linkFactory = { link })
            withTimeout(10_000L) {
                h.manager.connectBle(BleMac.parse("AA:BB:CC:DD:EE:22"))
            }
            val services = checkNotNull(h.manager.services)
            val bridge = ServiceToolsCliRemoteBridge(
                radioIdProvider = { checkNotNull(services.activeRadioId) },
                remoteNodeService = services.remoteNodeService,
                nodeCliCoordinator = services.nodeCliCoordinator,
                passwordStore = InMemoryNodePasswordStore(),
            )
            val sessionId = withTimeout(10_000L) {
                bridge.loginContact(radioId, repeaterContact, "secret")
            }
            assertNotNull(sessionId)
            assertTrue(link.sentFrames.any { it.firstOrNull()?.toInt()?.and(0xFF) == 0x1A })
            val storedSession = services.remoteNodeService.store.fetchTargetById(sessionId)
            assertNotNull(storedSession)
            assertTrue(storedSession.isConnected)

            h.manager.disconnect()
        } finally {
            scope.cancel()
            rustRuntime.close()
        }
    }

    @Test
    fun rustSessionPreservesLoginSecretSelfTelemetryPrefixAndNeighborSnapshots() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = AdvancingTestClock()
        val scheduler = FastAdvancingScheduler(clock)
        val backingPasswords = InMemoryNodePasswordStore()
        val passwordDeleted = CompletableDeferred<Unit>()
        val passwords = object : one.meshcore.remotenode.NodePasswordStore by backingPasswords {
            override suspend fun deletePassword(publicKey: ByteArray) {
                backingPasswords.deletePassword(publicKey)
                passwordDeleted.complete(Unit)
            }

            override suspend fun deletePassword(
                scope: one.meshcore.remotenode.NodePasswordScope,
                publicKey: ByteArray,
            ) {
                backingPasswords.deletePassword(scope, publicKey)
                passwordDeleted.complete(Unit)
            }
        }
        val rustRuntime = TestRustRuntime(
            prefix = "radio-coords-p0-fixes-",
            passwordStore = passwords,
            clock = clock,
            wakefulScheduler = scheduler,
        )
        val selfKey = ByteArray(32) { 0x15 }
        val repeaterKey = ByteArray(32) { 0x77 }
        val neighborPrefix = byteArrayOf(0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte(), 0xD4.toByte())
        val link = regionDiscoveryLink(
            selfPublicKey = selfKey,
            repeaterPublicKey = repeaterKey,
            repeaterRegionsPayload = "Cascades",
            neighborPrefix = neighborPrefix,
        )
        try {
            val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000023")
            val repeaterContact = testContactDto(
                id = Uuid.normalized("B0000000-0000-0000-0000-000000000023"),
                radioID = radioId,
                publicKey = repeaterKey,
                name = "RidgeRep",
                typeRawValue = ContactType.REPEATER.raw,
                outPathLength = 0,
                outPath = ByteArray(0),
            )
            passwords.storePassword(repeaterKey, "keep-secret")
            rustRuntime.seedBackup(
                devices = listOf(
                    deviceEntity(radioId, manufacturerName = "RAK 4631").copy(publicKey = selfKey),
                ),
                contacts = listOf(repeaterContact),
            )
            val h = createHarness(scope, testRuntime = rustRuntime, linkFactory = { link })
            withTimeout(10_000L) {
                h.manager.connectBle(BleMac.parse("AA:BB:CC:DD:EE:23"))
            }
            val services = checkNotNull(h.manager.services)

            val selfTelemetry = withTimeout(10_000L) { services.getSelfTelemetry() }
            assertTrue(selfTelemetry.publicKeyPrefix.contentEquals(selfKey.copyOf(6)))
            assertEquals(1, selfTelemetry.points.size)

            val session = withTimeout(10_000L) {
                services.repeaterAdminService.connectAsAdmin(
                    radioID = radioId,
                    contact = repeaterContact,
                    password = "keep-secret",
                    login = RepeaterAdminLogin(rememberPassword = true),
                )
            }
            withTimeout(10_000L) {
                services.remoteNodeService.login(sessionID = session.id, password = null)
            }
            assertEquals("keep-secret", passwords.retrievePassword(repeaterKey))

            val neighbours = withTimeout(10_000L) {
                services.repeaterAdminService.fetchAllNeighbors(
                    sessionID = session.id,
                    orderBy = NeighborSortOrder.NEWEST_FIRST,
                    pubkeyPrefixLength = 4,
                    priority = MeshRequestPriority.INTERACTIVE,
                )
            }
            assertEquals(1, neighbours.neighbours.size)
            val savedSnapshot = h.manager.nodeSnapshotStore.fetchLatestSnapshot(repeaterKey)
            assertNotNull(savedSnapshot)
            assertEquals(1, savedSnapshot.neighborSnapshots?.size)
            assertTrue(savedSnapshot.neighborSnapshots!!.first().publicKeyPrefix.contentEquals(neighborPrefix))

            withTimeout(10_000L) {
                services.repeaterAdminService.connectAsAdmin(
                    radioID = radioId,
                    contact = repeaterContact,
                    password = "keep-secret",
                    login = RepeaterAdminLogin(rememberPassword = false),
                )
            }
            withTimeout(5_000L) {
                passwordDeleted.await()
            }
            assertEquals(
                null,
                passwords.retrievePassword(one.meshcore.remotenode.NodePasswordScope.REMOTE_ADMIN, repeaterKey),
            )
            assertEquals(
                "keep-secret",
                passwords.retrievePassword(one.meshcore.remotenode.NodePasswordScope.ROOM_MEMBER, repeaterKey),
            )

            h.manager.disconnect()
        } finally {
            scope.cancel()
            rustRuntime.close()
        }
    }

    private class Harness(
        val appState: AppSessionCoordinator,
        val settings: RadioSettingsCommandController,
        val lifecycle: DeviceLifecycleAndDiagnosticsController,
        val diagnostics: DiagnosticsLogController,
        val manager: AndroidRadioTransport,
        val channels: AppRuntimeChannels,
        val activeDeviceSettings: ActiveDeviceSettings,
    )

    private fun createHarness(
        scope: CoroutineScope,
        onDeleteCrash: () -> Unit = {},
        testRuntime: TestRustRuntime = runtime,
        linkFactory: (String) -> MeshLink = { TestMeshLink() },
        ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
        mainDispatcher: CoroutineDispatcher = Dispatchers.Default,
        onDisassociate: (String) -> Unit = {},
    ): Harness {
        val clock = object : AppClock {
            override fun nowEpochMillis(): Long = 1_700_000_000_000L
        }
        val channels = AppRuntimeChannels()
        val loggers = AppLoggers(scope)
        val rustProvider = testRuntime.hostProvider
        val deviceStore = testRuntime.deviceStore
        val contactStore = testRuntime.contactStore
        val conversationListStore = RustConversationListStore(rustProvider)
        val roomMembershipStore = RustRoomMembershipStore(rustProvider)
        val activeSession = MutableActiveSessionProvider()
        val activeDeviceSettings = ActiveDeviceSettings(
            scope = scope,
            deviceStore = deviceStore,
            activeSession = activeSession,
            preferences = prefs,
        )
        val manager = AndroidRadioTransport(
            scope = scope,
            links = meshLinkFactory(ble = linkFactory),
            nowEpochSeconds = { 1_700_000_000.0 },
            activeSession = activeSession,
            rustHostProvider = rustProvider,
            rustBridgeProvider = testRuntime.bridgeProvider,
        )
        val activePartition = ActivePartitionTracker(
            rustHostProvider = rustProvider,
            scope = scope,
            preferences = prefs,
            liveRadioId = { manager.radioId },
        )
        val navigation = NavigationCoordinator(scope, prefs)
        val notificationCoordinator = NotificationCoordinator(
            poster = null,
            activeConversation = ActiveConversationState(),
            scope = scope,
            now = { 1_700_000_000.0 },
        )
        val appState = AppSessionCoordinator(
            radioTransport = manager,
            intentStore = ConnectionIntentStore(prefs),
            prefs = prefs,
            scope = scope,
            connectionUi = ConnectionUiState(scope),
            navigation = navigation,
            deviceStore = deviceStore,
            contactStore = contactStore,
            roomMembershipStore = roomMembershipStore,
            activePartition = lazyOf(activePartition),
            unreadCountsStore = RustUnreadCountsStore(rustProvider),
            channels = channels,
            activeDeviceSettings = activeDeviceSettings,
            notificationCoordinator = lazyOf(notificationCoordinator),
            cliTerminalReset = CliTerminalReset {},
        )
        val rxLogStore = RustRxLogStore(rustProvider, scope)
        val discoveredStore = RustDiscoveredNodeStore(rustProvider)
        val debugLogStore = RustDebugLogStore(rustProvider)
        val drafts = DraftStore.loading(prefs, scope)

        val settings = RadioSettingsCommandController(
            clock = clock,
            deviceStore = deviceStore,
            preferences = prefs,
            locationService = object : LocationService {
                override val authorizationStatus = MutableStateFlow(LocationAuthorizationStatus.NOT_DETERMINED)
                override val currentLocation = MutableStateFlow<LatLng?>(null)
                override val currentAltitudeMeters = MutableStateFlow<Double?>(null)
                override val isRequestingLocation = MutableStateFlow(false)
                override fun requestPermissionIfNeeded() = Unit
                override fun requestLocation() = Unit
                override suspend fun requestCurrentLocation(timeout: Duration): LatLng =
                    throw LocationServiceError.NotAuthorized(LocationAuthorizationStatus.NOT_DETERMINED)
            },
            locationPreferences = DeviceLocationPreferences(prefs),
            geocoder = object : Geocoder {
                override suspend fun reverseGeocode(location: LatLng, preferredLocale: String?): GeocodeResult? = null
                override fun cancelGeocode() = Unit
            },
            channels = channels,
            radioTransport = lazyOf(manager),
            appLoggers = loggers,
        )
        val diagnostics = DiagnosticsLogController(
            ioDispatcher = Dispatchers.Default,
            clock = clock,
            rustHostProvider = rustProvider,
            deviceStore = deviceStore,
            preferences = prefs,
            debugLogStore = debugLogStore,
            debugLogBuffer = DebugLogBuffer(debugLogStore, scope),
            radioTransport = lazyOf(manager),
            appState = lazyOf(appState),
            platformDiagnostics = {
                PlatformDiagnostics(
                    appVersion = "1.2.3",
                    buildNumber = "123",
                    deviceModel = "PixelTest",
                    osName = "Android",
                    osVersion = "16",
                    exportedAtEpochMillis = 1_700_000_000_000L,
                )
            },
            crashLogs = object : CrashLogBridge {
                override fun deletePendingCrashFile() = onDeleteCrash()
            },
            readRustLogSnapshot = { emptyList() },
        )
        val stalePrefs = PrefsStaleNodeCleanupPreferences(prefs)
        val lifecycle = DeviceLifecycleAndDiagnosticsController(
            appScope = scope,
            ioDispatcher = ioDispatcher,
            mainDispatcher = mainDispatcher,
            rustHostProvider = rustProvider,
            deviceStore = deviceStore,
            contactStore = contactStore,
            conversationListStore = conversationListStore,
            roomMembershipStore = roomMembershipStore,
            preferences = prefs,
            locationPreferences = DeviceLocationPreferences(prefs),
            recentHopsStore = RecentHopsStore(prefs),
            staleCleanupPreferences = stalePrefs,
            discoveredNodeStore = discoveredStore,
            rxLogStore = rxLogStore,
            draftEditors = ChatDraftEditors(drafts, scope),
            cliTerminalReset = CliTerminalReset {},
            listInvalidationBus = ListInvalidationBus(),
            channels = channels,
            activePartition = lazyOf(activePartition),
            radioTransport = lazyOf(manager),
            appState = lazyOf(appState),
            notificationCoordinator = lazyOf(notificationCoordinator),
            staleNodeCleanupScheduler = lazy {
                StaleNodeCleanupScheduler(
                    stalePrefs,
                    { _ -> StaleNodeRemovalResult(removed = 0, total = 0, finished = true) },
                    { 0L },
                )
            },
            companionDevices = object : CompanionDeviceRegistry {
                override val isAvailable: Boolean = false
                override fun associations(): List<CompanionAssociation> = emptyList()
                override suspend fun associate() = CompanionAssociateResult.Unavailable
                override fun disassociate(handle: String) = onDisassociate(handle)
            },
            navigationCoordinator = navigation,
            settingsCommands = settings,
            diagnosticsLogs = diagnostics,
            appLoggers = loggers,
        )
        return Harness(appState, settings, lifecycle, diagnostics, manager, channels, activeDeviceSettings)
    }

    private suspend fun seedDevices(devices: List<DeviceDto>) {
        runtime.seedBackup(devices = devices)
    }

    private fun deviceEntity(radio: Uuid, manufacturerName: String) = testDeviceDto(
        radioID = radio,
        publicKey = ByteArray(32) { 0x11 },
        nodeName = "FieldNode",
        firmwareVersion = 1,
        firmwareVersionString = "v1",
        manufacturerName = manufacturerName,
        buildDate = "d",
        maxContacts = 10,
        maxChannels = 8,
        frequency = 915_000,
        bandwidth = 250_000,
        spreadingFactor = 10,
        codingRate = 5,
        txPower = 20,
        maxTxPower = 20,
        manualAddContacts = true,
        lastConnected = 1_700_000_000.0,
    )

    private class AdvancingTestClock(initialMono: Long = 1_000L, private val unixSecs: UInt = 1_700_000_000u) :
        RustBridgeClock {
        private val mono = AtomicLong(initialMono)

        override fun monotonicMs(): ULong = mono.addAndGet(5L).toULong()

        fun advanceMs(deltaMs: Long) {
            mono.addAndGet(deltaMs.coerceAtLeast(0L))
        }

        override fun unixSeconds(): UInt = unixSecs
    }

    private class FastAdvancingScheduler(
        private val clock: AdvancingTestClock,
        private val onDelayScheduled: (Duration) -> Unit = {},
        private val onDelayCancelled: (Duration) -> Unit = {},
    ) : WakefulScheduler {
        private val advanceGate = CompletableDeferred<Unit>()

        fun allowAdvance() {
            advanceGate.complete(Unit)
        }

        override suspend fun awaitDelay(duration: Duration) {
            onDelayScheduled(duration)
            try {
                if (duration.inWholeMilliseconds !in 14_000L..16_000L) {
                    suspendCancellableCoroutine<Unit> {}
                }
                advanceGate.await()
            } catch (cancelled: CancellationException) {
                onDelayCancelled(duration)
                throw cancelled
            }
            clock.advanceMs(duration.inWholeMilliseconds)
        }
    }

    private fun regionDiscoveryLink(
        selfPublicKey: ByteArray,
        repeaterPublicKey: ByteArray,
        repeaterRegionsPayload: String,
        unixSecs: UInt = 1_700_000_000u,
        neighborPrefix: ByteArray = byteArrayOf(0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte(), 0xD4.toByte()),
        onDiscoverProbeSent: () -> Unit = {},
    ): TestMeshLink {
        var repeaterPathLength = CONTACT_FLOOD_PATH_SENTINEL
        fun repeaterFrame(): ByteArray = TestMeshLink.contactFrame(
            publicKey = repeaterPublicKey,
            name = "RidgeRep",
            typeRawValue = ContactType.REPEATER.raw,
            outPathLength = repeaterPathLength,
            lastAdvertTimestamp = unixSecs,
            lastModified = unixSecs,
        )
        return TestMeshLink(
            publicKey = selfPublicKey,
            nodeName = "FieldNode",
            firmwareVersion = 13,
            firmwareVersionString = "1.16.0",
            manufacturerName = "RAK 4631",
            maxContacts = 100,
            maxChannels = 4,
            unixSecs = unixSecs,
        ).apply {
            commandInterceptor = { cmd, frame ->
                when (cmd) {
                    TestMeshLink.CMD_GET_CONTACTS -> listOf(
                        byteArrayOf(TestMeshLink.RESP_CONTACTS_START, 1, 0, 0, 0),
                        repeaterFrame(),
                        byteArrayOf(TestMeshLink.RESP_END_OF_CONTACTS) + TestMeshLink.u32Le(unixSecs),
                    )
                    TestMeshLink.CMD_GET_CONTACT_BY_KEY -> listOf(repeaterFrame())
                    0x09 -> {
                        if (frame.size > 35) repeaterPathLength = frame[35].toInt() and 0xFF
                        listOf(byteArrayOf(TestMeshLink.RESP_OK))
                    }
                    TestMeshLink.CMD_RESET_PATH -> {
                        repeaterPathLength = CONTACT_FLOOD_PATH_SENTINEL
                        listOf(byteArrayOf(TestMeshLink.RESP_OK))
                    }
                    TestMeshLink.CMD_SEND_CONTROL_DATA -> {
                        onDiscoverProbeSent()
                        val tag = frame.copyOfRange(3, 7)
                        val discoverPush = byteArrayOf(
                            TestMeshLink.PUSH_CONTROL_DATA,
                            24,
                            (-70).toByte(),
                            0,
                            0x92.toByte(),
                            20,
                        ) + tag + repeaterPublicKey
                        listOf(discoverPush, byteArrayOf(TestMeshLink.RESP_OK))
                    }
                    TestMeshLink.CMD_GET_TELEMETRY -> {
                        val lpp = byteArrayOf(0x01, 0x02, 0x01, 0x81.toByte())
                        listOf(
                            byteArrayOf(TestMeshLink.PUSH_TELEMETRY_RESPONSE, 0x00) +
                                selfPublicKey.copyOf(TestMeshLink.PREFIX_LENGTH) +
                                lpp,
                        )
                    }
                    TestMeshLink.CMD_BINARY_REQ -> {
                        val tag = byteArrayOf(0x51, 0x52, 0x53, 0x54)
                        val binarySubtype = frame.getOrElse(33) { 0 }.toInt() and 0xFF
                        if (binarySubtype == TestMeshLink.BINARY_REQ_NEIGHBOURS) {
                            val nbPayload = byteArrayOf(1, 0, 1, 0) +
                                neighborPrefix +
                                TestMeshLink.u32Le(5u) +
                                byteArrayOf(24)
                            listOf(
                                TestMeshLink.sentFrame(tag, 10_000u),
                                TestMeshLink.binaryResponseFrame(tag, nbPayload),
                            )
                        } else {
                            listOf(byteArrayOf(TestMeshLink.RESP_ERR, TestMeshLink.ERR_UNSUPPORTED_CMD))
                        }
                    }
                    0x39 -> {
                        val tag = byteArrayOf(0x31, 0x32, 0x33, 0x34)
                        val payload = TestMeshLink.u32Le(unixSecs) + repeaterRegionsPayload.toByteArray(Charsets.UTF_8)
                        listOf(
                            TestMeshLink.sentFrame(tag, 10_000u),
                            TestMeshLink.binaryResponseFrame(tag, payload),
                        )
                    }
                    else -> null
                }
            }
        }
    }
}
