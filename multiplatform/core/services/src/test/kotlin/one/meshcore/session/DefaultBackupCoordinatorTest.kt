package one.meshcore.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import one.meshcore.backup.BackupImportResult
import one.meshcore.backup.ConnectionMethod
import one.meshcore.backup.SavedBackupDocument
import one.meshcore.backup.backupUserDefaultsDto
import one.meshcore.chat.ChatDraftEditors
import one.meshcore.chat.DraftStore
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.lastConnectedDeviceHandle
import one.meshcore.connection.lastConnectedDeviceId
import one.meshcore.connection.lastConnectedDeviceName
import one.meshcore.connection.lastConnectedRadioId
import one.meshcore.connection.meshLinkFactory
import one.meshcore.connection.persistLastConnection
import one.meshcore.di.AppClock
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.ListInvalidationBus
import one.meshcore.model.Uuid
import one.meshcore.notification.ActiveConversationState
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.backup.RustBackupCoordinator
import one.meshcore.rust.toFixtureJsonObject
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.testing.backup.decodeCompressedBackupJsonForTest
import one.meshcore.testing.backup.writeCompressedBackupFixture
import one.meshcore.testing.testDeviceDto
import uniffi.mc1_store.BackupUserDefaultsDto
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DefaultBackupCoordinatorTest {
    private lateinit var tempRoot: File
    private lateinit var runtime: TestRustRuntime
    private lateinit var rustBackup: RustBackupCoordinator
    private lateinit var prefs: InMemoryPreferencesStore

    @BeforeTest
    fun setUp() {
        tempRoot = Files.createTempDirectory("default-backup-coord-").toFile()
        runtime = TestRustRuntime("default-backup-coord-rust-")
        rustBackup = RustBackupCoordinator(runtime.host, Dispatchers.IO)
        prefs = InMemoryPreferencesStore()
    }

    @AfterTest
    fun tearDown() {
        runtime.close()
        tempRoot.deleteRecursively()
    }

    @Test
    fun exportBackupWritesCompressedArchiveWithBuildMetadataAndPreview() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
            val deviceId = Uuid.normalized("D0000000-0000-0000-0000-000000000001")
            val seedFile = writeBackupArchive(
                devices = listOf(deviceEntity(deviceId, radio)),
                userDefaults = null,
            )
            val seeded = rustBackup.stageHandleFromPath(seedFile.absolutePath)
            rustBackup.commitHandle(seeded, null)

            val coordinator = createCoordinator(scope = scope)
            val exportFile = File(tempRoot, "exported.mc1backup")
            val summary = coordinator.exportBackup { exportToPath ->
                exportToPath(exportFile.absolutePath)
                SavedBackupDocument("mc1-backup.mc1backup", exportFile.length().toInt())
            }

            assertNotNull(summary)
            assertEquals("mc1-backup.mc1backup", summary.filename)
            assertEquals(1, summary.preview.deviceCount)
            assertEquals(exportFile.length().toInt(), summary.byteCount)

            val stagedExport = rustBackup.stageHandleFromPath(exportFile.absolutePath)
            try {
                assertEquals("2.4.0", stagedExport.preview.appVersion)
                assertEquals("420", stagedExport.preview.appBuild)
                assertEquals(1_700_000_000.0, stagedExport.preview.exportDateEpochSeconds)
                assertEquals(1, stagedExport.preview.deviceCount)
            } finally {
                stagedExport.cancel()
            }
            val decoded = decodeCompressedBackupJsonForTest(exportFile.readBytes())
            assertEquals("2.4.0", decoded["appVersion"]?.jsonPrimitive?.content)
            assertEquals("420", decoded["appBuild"]?.jsonPrimitive?.content)
            assertEquals(1_700_000_000.0, decoded["exportDate"]?.jsonPrimitive?.double)
            assertEquals(1, decoded["devices"]?.jsonArray?.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun exportBackupReturnsNullWhenSaveDocumentCancels() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = createCoordinator(scope = scope)
            val summary = coordinator.exportBackup { null }
            assertNull(summary)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun importStagedBackupRestoresUserDefaultsAndRunsHooks() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var unreadRefreshes = 0
            var shortcutRefreshes = 0
            val invalidated = CompletableDeferred<Unit>()
            val invalidations = ListInvalidationBus()
            val collector = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                invalidations.invalidations.first()
                invalidated.complete(Unit)
            }
            val coordinator = createCoordinator(
                scope = scope,
                listInvalidationBus = invalidations,
                onRefreshUnread = { unreadRefreshes += 1 },
                onRefreshSendMessageShortcuts = { shortcutRefreshes += 1 },
            )
            val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000002")
            val archive = writeBackupArchive(
                devices = listOf(deviceDto(Uuid.normalized("D0000000-0000-0000-0000-000000000002"), radio)),
                userDefaults = backupUserDefaultsDto(hasCompletedOnboarding = true),
            )
            val staged = rustBackup.stageHandleFromPath(archive.absolutePath)

            val result = coordinator.importStagedBackup(staged)
            assertNotNull(result)
            assertEquals(true, result.userDefaultsRestored)
            assertEquals(true, prefs.getBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING))
            assertEquals(1, unreadRefreshes)
            assertEquals(1, shortcutRefreshes)
            withContext(Dispatchers.Default) { withTimeout(2_000L) { invalidated.await() } }
            collector.cancel()
            assertNotNull(runtime.deviceStore.fetchDevices().firstOrNull { it.radioID == radio })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun importStagedBackupDispatchesPostCommitToIoDispatcher() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var ioDispatches = 0
        val countingIo = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                ioDispatches += 1
                Dispatchers.IO.dispatch(context, block)
            }
        }
        try {
            val coordinator = createCoordinator(
                scope = scope,
                ioDispatcher = countingIo,
            )
            val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000009")
            val archive = writeBackupArchive(
                devices = listOf(deviceDto(Uuid.normalized("D0000000-0000-0000-0000-000000000009"), radio)),
                userDefaults = backupUserDefaultsDto(hasCompletedOnboarding = true),
            )
            val staged = rustBackup.stageHandleFromPath(archive.absolutePath)
            coordinator.importStagedBackup(staged)
            assertTrue(ioDispatches >= 1)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun importStagedBackupReturnsCommittedResultWhenCancelledDuringPostCommit() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val enteredHook = CompletableDeferred<Unit>()
        val releaseHook = CompletableDeferred<Unit>()
        val invalidated = CompletableDeferred<Unit>()
        val invalidations = ListInvalidationBus()
        val collector = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            invalidations.invalidations.first()
            invalidated.complete(Unit)
        }
        try {
            val coordinator = createCoordinator(
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                listInvalidationBus = invalidations,
                onRefreshUnread = {
                    enteredHook.complete(Unit)
                    releaseHook.await()
                },
            )
            val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000010")
            val archive = writeBackupArchive(
                devices = listOf(deviceDto(Uuid.normalized("D0000000-0000-0000-0000-000000000010"), radio)),
                userDefaults = backupUserDefaultsDto(hasCompletedOnboarding = true),
            )
            val staged = rustBackup.stageHandleFromPath(archive.absolutePath)
            var outcome: Result<BackupImportResult?>? = null
            val callerJob = launch {
                outcome = runCatching { coordinator.importStagedBackup(staged) }
            }
            withContext(Dispatchers.Default) { withTimeout(2_000L) { enteredHook.await() } }
            callerJob.cancel()
            releaseHook.complete(Unit)
            withContext(Dispatchers.Default) { withTimeout(2_000L) { callerJob.join() } }

            val committed = assertNotNull(outcome).getOrThrow()
            assertNotNull(committed)
            assertEquals(1, committed.devicesInserted)
            withContext(Dispatchers.Default) { withTimeout(2_000L) { invalidated.await() } }
            collector.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun importStagedBackupOnFreshInstallAdoptsImportedRadioWithoutDeviceId() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val h = createHarness(scope = scope)
            val backupRadio = Uuid.normalized("C28B1B25-0000-4000-8000-000000000001")
            val backupDeviceId = Uuid.normalized("D28B1B25-0000-4000-8000-000000000001")
            val archive = writeBackupArchive(
                devices = listOf(
                    deviceDto(
                        id = backupDeviceId,
                        radio = backupRadio,
                        publicKey = ByteArray(32) { 0x33 },
                        nodeName = "RestoredRadio",
                    ),
                ),
                userDefaults = null,
            )
            val staged = rustBackup.stageHandleFromPath(archive.absolutePath)

            val result = h.coordinator.importStagedBackup(staged)
            assertNotNull(result)
            assertEquals(backupRadio, h.activePartition.currentRadioId())
            assertEquals(backupRadio, prefs.lastConnectedRadioId())
            assertEquals("RestoredRadio", prefs.lastConnectedDeviceName())
            assertNull(prefs.lastConnectedDeviceId())
            assertNull(prefs.lastConnectedDeviceHandle())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun importStagedBackupSwitchesFromDisconnectedFactoryResetRadioToOlderBackup() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val localRadio = Uuid.normalized("367644AA-0000-4000-8000-000000000001")
            val localDeviceId = Uuid.normalized("367644AA-0000-4000-8000-000000000002")
            val seedLocal = writeBackupArchive(
                devices = listOf(
                    deviceDto(
                        id = localDeviceId,
                        radio = localRadio,
                        publicKey = ByteArray(32) { 0x44 },
                        nodeName = "FactoryResetRadio",
                        lastConnected = 1_750_000_000.0,
                    ),
                ),
                userDefaults = null,
            )
            rustBackup.commitHandle(rustBackup.stageHandleFromPath(seedLocal.absolutePath), null)
            val seededLocal = checkNotNull(runtime.deviceStore.fetchDeviceByRadioId(localRadio))
            runtime.deviceStore.updateWifiEndpoint(seededLocal.id, "192.168.1.50", 5000)

            val h = createHarness(scope = scope)
            prefs.persistLastConnection(seededLocal.id, localRadio, "FactoryResetRadio", handle = "192.168.1.50:5000")
            h.activePartition.refresh()
            assertEquals(localRadio, h.activePartition.currentRadioId())

            val backupRadio = Uuid.normalized("C28B1B25-0000-4000-8000-000000000001")
            val backupDeviceId = Uuid.normalized("C28B1B25-0000-4000-8000-000000000002")
            val archive = writeBackupArchive(
                devices = listOf(
                    deviceDto(
                        id = backupDeviceId,
                        radio = backupRadio,
                        publicKey = ByteArray(32) { 0x55 },
                        nodeName = "OlderBackupRadio",
                        lastConnected = 1_700_000_000.0,
                    ),
                ),
                userDefaults = null,
            )
            val result = h.coordinator.importStagedBackup(rustBackup.stageHandleFromPath(archive.absolutePath))
            assertNotNull(result)

            assertEquals(backupRadio, h.activePartition.currentRadioId())
            assertEquals(backupRadio, prefs.lastConnectedRadioId())
            assertEquals("OlderBackupRadio", prefs.lastConnectedDeviceName())
            assertNull(prefs.lastConnectedDeviceId())
            assertNull(prefs.lastConnectedDeviceHandle())

            val devices = runtime.deviceStore.fetchDevices()
            val localRow = assertNotNull(devices.firstOrNull { it.radioID == localRadio })
            assertTrue(localRow.connectionMethods.any { it is ConnectionMethod.WiFi && it.host == "192.168.1.50" })
            val backupRow = assertNotNull(devices.firstOrNull { it.radioID == backupRadio })
            assertFalse(backupRow.isActive)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun importStagedBackupWithSamePublicKeyPreservesReconnectTarget() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val sharedPubKey = ByteArray(32) { 0x66 }
            val localRadio = Uuid.normalized("367644AA-0000-4000-8000-000000000010")
            val seedLocal = writeBackupArchive(
                devices = listOf(
                    deviceDto(
                        id = Uuid.normalized("367644AA-0000-4000-8000-000000000011"),
                        radio = localRadio,
                        publicKey = sharedPubKey,
                        nodeName = "LocalRadio",
                    ),
                ),
                userDefaults = null,
            )
            rustBackup.commitHandle(rustBackup.stageHandleFromPath(seedLocal.absolutePath), null)
            val seededLocal = checkNotNull(runtime.deviceStore.fetchDeviceByRadioId(localRadio))

            val h = createHarness(scope = scope)
            prefs.persistLastConnection(seededLocal.id, localRadio, "LocalRadio", handle = "AA:BB:CC:DD:EE:FF")
            h.activePartition.refresh()

            val foreignRadio = Uuid.normalized("F0000000-0000-4000-8000-000000000010")
            val archive = writeBackupArchive(
                devices = listOf(
                    deviceDto(
                        id = Uuid.normalized("F0000000-0000-4000-8000-000000000011"),
                        radio = foreignRadio,
                        publicKey = sharedPubKey,
                        nodeName = "BackupRenamedRadio",
                    ),
                ),
                userDefaults = null,
            )
            h.coordinator.importStagedBackup(rustBackup.stageHandleFromPath(archive.absolutePath))

            assertEquals(localRadio, h.activePartition.currentRadioId())
            assertEquals(localRadio, prefs.lastConnectedRadioId())
            assertEquals(seededLocal.id, prefs.lastConnectedDeviceId())
            assertEquals("AA:BB:CC:DD:EE:FF", prefs.lastConnectedDeviceHandle())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun importStagedMultiDeviceBackupPreservesCurrentWhenPresentAndPrioritizesOtherwise() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val currentRadio = Uuid.normalized("367644AA-0000-4000-8000-000000000020")
            val currentPubKey = ByteArray(32) { 0x71 }
            val seedLocal = writeBackupArchive(
                devices = listOf(
                    deviceDto(
                        id = Uuid.normalized("367644AA-0000-4000-8000-000000000021"),
                        radio = currentRadio,
                        publicKey = currentPubKey,
                        nodeName = "CurrentRadio",
                        lastConnected = 1_700_000_000.0,
                    ),
                ),
                userDefaults = null,
            )
            rustBackup.commitHandle(rustBackup.stageHandleFromPath(seedLocal.absolutePath), null)
            val seededLocal = checkNotNull(runtime.deviceStore.fetchDeviceByRadioId(currentRadio))

            val h = createHarness(scope = scope)
            prefs.persistLastConnection(seededLocal.id, currentRadio, "CurrentRadio", handle = "11:22:33:44:55:66")
            h.activePartition.refresh()

            val newerRadio = Uuid.normalized("C28B1B25-0000-4000-8000-000000000020")
            val matchingArchive = writeBackupArchive(
                devices = listOf(
                    deviceDto(
                        id = Uuid.normalized("C28B1B25-0000-4000-8000-000000000021"),
                        radio = newerRadio,
                        publicKey = ByteArray(32) { 0x72 },
                        nodeName = "NewerBackupRadio",
                        lastConnected = 1_800_000_000.0,
                        isActive = true,
                    ),
                    deviceDto(
                        id = Uuid.normalized("367644AA-0000-4000-8000-000000000029"),
                        radio = currentRadio,
                        publicKey = currentPubKey,
                        nodeName = "CurrentRadio",
                        lastConnected = 1_600_000_000.0,
                        isActive = false,
                    ),
                ),
                userDefaults = null,
            )
            h.coordinator.importStagedBackup(rustBackup.stageHandleFromPath(matchingArchive.absolutePath))

            assertEquals(currentRadio, h.activePartition.currentRadioId())
            assertEquals(seededLocal.id, prefs.lastConnectedDeviceId())
            assertEquals("11:22:33:44:55:66", prefs.lastConnectedDeviceHandle())

            val olderForeign = Uuid.normalized("E1000000-0000-4000-8000-000000000030")
            val activeForeign = Uuid.normalized("E2000000-0000-4000-8000-000000000030")
            val disjointArchive = writeBackupArchive(
                devices = listOf(
                    deviceDto(
                        id = Uuid.normalized("E1000000-0000-4000-8000-000000000031"),
                        radio = olderForeign,
                        publicKey = ByteArray(32) { 0x73 },
                        nodeName = "InactiveNewerRadio",
                        lastConnected = 1_900_000_000.0,
                        isActive = false,
                    ),
                    deviceDto(
                        id = Uuid.normalized("E2000000-0000-4000-8000-000000000031"),
                        radio = activeForeign,
                        publicKey = ByteArray(32) { 0x74 },
                        nodeName = "ActiveForeignRadio",
                        lastConnected = 1_750_000_000.0,
                        isActive = true,
                    ),
                ),
                userDefaults = null,
            )
            h.coordinator.importStagedBackup(rustBackup.stageHandleFromPath(disjointArchive.absolutePath))

            assertEquals(activeForeign, h.activePartition.currentRadioId())
            assertEquals(activeForeign, prefs.lastConnectedRadioId())
            assertEquals("ActiveForeignRadio", prefs.lastConnectedDeviceName())
            assertNull(prefs.lastConnectedDeviceId())
            assertNull(prefs.lastConnectedDeviceHandle())
        } finally {
            scope.cancel()
        }
    }

    private fun writeBackupArchive(
        devices: List<one.meshcore.backup.DeviceDto>,
        userDefaults: BackupUserDefaultsDto?,
    ): File = File.createTempFile("seed-", ".mc1backup", tempRoot).apply {
        writeCompressedBackupFixture(
            appVersion = "2.4.0",
            appBuild = "420",
            exportDate = 1_700_000_123.0,
            devices = devices,
            userDefaults = userDefaults?.toFixtureJsonObject(),
        )
    }

    private class Harness(val coordinator: DefaultBackupCoordinator, val activePartition: ActivePartitionTracker)

    private fun createCoordinator(
        scope: CoroutineScope,
        ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
        listInvalidationBus: ListInvalidationBus = ListInvalidationBus(),
        onRefreshUnread: suspend () -> Unit = {},
        onRefreshSendMessageShortcuts: suspend () -> Unit = {},
    ): DefaultBackupCoordinator = createHarness(
        scope = scope,
        ioDispatcher = ioDispatcher,
        listInvalidationBus = listInvalidationBus,
        onRefreshUnread = onRefreshUnread,
        onRefreshSendMessageShortcuts = onRefreshSendMessageShortcuts,
    ).coordinator

    private fun createHarness(
        scope: CoroutineScope,
        ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
        listInvalidationBus: ListInvalidationBus = ListInvalidationBus(),
        onRefreshUnread: suspend () -> Unit = {},
        onRefreshSendMessageShortcuts: suspend () -> Unit = {},
    ): Harness {
        val manager = AndroidRadioTransport(
            scope = scope,
            links = meshLinkFactory(ble = { TestMeshLink() }),
            nowEpochSeconds = { 1_700_000_000.0 },
            rustHostProvider = runtime.hostProvider,
            rustBridgeProvider = runtime.bridgeProvider,
        )
        val activePartition = ActivePartitionTracker(
            rustHostProvider = runtime.hostProvider,
            scope = scope,
            preferences = prefs,
            liveRadioId = { manager.radioId },
        )
        val drafts = DraftStore.loading(prefs, scope)
        val notificationCoordinator = NotificationCoordinator(
            poster = null,
            activeConversation = ActiveConversationState(),
            scope = scope,
            now = { 1_700_000_000.0 },
        )
        val coordinator = DefaultBackupCoordinator(
            appScope = scope,
            ioDispatcher = ioDispatcher,
            mainDispatcher = Dispatchers.Default,
            clock = object : AppClock {
                override fun nowEpochMillis(): Long = 1_700_000_000_000L
            },
            rustBackupProvider = { rustBackup },
            preferences = prefs,
            radioTransport = lazyOf(manager),
            activePartition = lazyOf(activePartition),
            draftEditors = ChatDraftEditors(drafts, scope),
            channels = AppRuntimeChannels(),
            notificationCoordinator = notificationCoordinator,
            listInvalidationBus = listInvalidationBus,
            buildInfo = BackupBuildInfo(versionName = "2.4.0", buildNumber = "420"),
            onRefreshUnread = onRefreshUnread,
            shortcuts = object : PlatformShortcutsBridge {
                override suspend fun refreshSendMessageShortcuts() = onRefreshSendMessageShortcuts()
            },
        )
        return Harness(coordinator, activePartition)
    }

    private fun deviceDto(
        id: Uuid,
        radio: Uuid,
        publicKey: ByteArray = ByteArray(32) { 0x22 },
        nodeName: String = "ImportedNode",
        lastConnected: Double = 1_700_000_000.0,
        isActive: Boolean = false,
    ) = testDeviceDto(
        id = id,
        radioID = radio,
        publicKey = publicKey,
        nodeName = nodeName,
        firmwareVersion = 1,
        firmwareVersionString = "v1",
        manufacturerName = "m",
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
        lastConnected = lastConnected,
        isActive = isActive,
    )

    private fun deviceEntity(id: Uuid, radio: Uuid) = testDeviceDto(
        id = id,
        radioID = radio,
        publicKey = ByteArray(32) { 0x11 },
        nodeName = "ExportNode",
        firmwareVersion = 1,
        firmwareVersionString = "v1",
        manufacturerName = "Heltec",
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
}
