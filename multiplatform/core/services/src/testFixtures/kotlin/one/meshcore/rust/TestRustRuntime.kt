package one.meshcore.rust

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import one.meshcore.backup.BackupImportPreview
import one.meshcore.backup.BackupImportResult
import one.meshcore.backup.BlockedChannelSenderDto
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessageRepeatDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.PairingState
import one.meshcore.backup.ReactionDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.backup.SavedTracePathDto
import one.meshcore.connection.RadioEndpoint
import one.meshcore.model.Uuid
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.rust.backup.RustBackupCoordinator
import one.meshcore.rust.backup.RustStagedBackup
import one.meshcore.rust.backup.toBackupImportResult
import one.meshcore.rust.backup.toImportPreview
import one.meshcore.rust.bridge.RustBridgeClock
import one.meshcore.rust.bridge.RustEngineBridge
import one.meshcore.rust.bridge.RustEngineBridgeProvider
import one.meshcore.rust.bridge.SystemRustBridgeClock
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.stores.RustContactStore
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.rust.stores.RustDiscoveredNodeStore
import one.meshcore.rust.stores.RustRemoteAdminTargetStore
import one.meshcore.rust.stores.RustRoomMembershipStore
import one.meshcore.rust.stores.toFfiEndpoint
import one.meshcore.rustffi.PublicKey
import one.meshcore.testing.backup.BACKUP_FORMAT_CURRENT_VERSION
import one.meshcore.testing.backup.DiscoveredNodeFixture
import one.meshcore.testing.backup.backupJson
import one.meshcore.testing.backup.inflateRawForTest
import one.meshcore.testing.backup.writeCompressedBackupFixture
import one.meshcore.testing.backup.writeCompressedBackupJson
import one.meshcore.transport.MeshLink
import one.meshcore.transport.WakefulScheduler
import uniffi.mc1_app.EngineClock
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.PairingOutcome
import uniffi.mc1_app.PushEvent
import uniffi.mc1_app.TransportDirective
import uniffi.mc1_app.WriteOutcome
import uniffi.mc1_ffi.FfiCancelToken
import uniffi.mc1_ffi.FfiEventBatch
import uniffi.mc1_ffi.FfiSecretLoadResult
import uniffi.mc1_ffi.FfiSecretStore
import uniffi.mc1_ffi.FfiSecretWriteResult
import uniffi.mc1_ffi.FfiSessionAction
import uniffi.mc1_ffi.Mc1EventObserver
import uniffi.mc1_ffi.Mc1Runtime
import uniffi.mc1_store.BackupUserDefaultsDto
import uniffi.mc1_store.BluetoothAddress
import uniffi.mc1_store.SecretScope
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import uniffi.mc1_app.LinkDropReason as FfiLinkDropReason

class TestRustRuntime(
    prefix: String = "mc1-rust-test-",
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val writeDispatcher: CoroutineDispatcher = ioDispatcher,
    private val passwordStore: NodePasswordStore = InMemoryNodePasswordStore(),
    private val clock: RustBridgeClock = SystemRustBridgeClock(),
    private val wakefulScheduler: WakefulScheduler = WakefulScheduler.CoroutineDelay,
    initialDevices: List<DeviceDto> = emptyList(),
) : AutoCloseable {
    val rootDir: File = Files.createTempDirectory(prefix).toFile()
    private val dbDir: File = File(rootDir, "db").apply { mkdirs() }
    private val stagingDir: File = File(rootDir, "staging").apply { mkdirs() }

    init {
        if (initialDevices.isNotEmpty()) {
            seedInitialDevices(rootDir, dbDir, stagingDir, initialDevices)
        }
    }

    val host: RustRuntimeHost = RustRuntimeHost.open(
        dbDir = dbDir.absolutePath,
        stagingDir = stagingDir.absolutePath,
        ioDispatcher = ioDispatcher,
        writeDispatcher = writeDispatcher,
        clock = clock,
        passwordStore = passwordStore,
    )
    val hostProvider: RustRuntimeHostProvider = RustRuntimeHostProvider { host }
    val backupCoordinator: RustBackupCoordinator = RustBackupCoordinator(host = host, backupDispatcher = ioDispatcher)

    val removedPairings = CopyOnWriteArrayList<Pair<Uuid, BluetoothAddress?>>()
    val pairingRemovalOutcomes = ConcurrentHashMap<Uuid, PairingOutcome>()

    private val bridgeLock = Any()
    private var bridgeScope: CoroutineScope? = null
    private var createdBridge: RustEngineBridge? = null

    val bridgeProvider: RustEngineBridgeProvider = RustEngineBridgeProvider {
        synchronized(bridgeLock) {
            createdBridge ?: run {
                val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
                bridgeScope = scope
                RustEngineBridge(
                    host = host,
                    wakefulScheduler = wakefulScheduler,
                    clock = clock,
                    ioDispatcher = ioDispatcher,
                    scope = scope,
                    onRemovePairing = { rawRadioId, bluetoothAddress ->
                        val rId = rawRadioId.toMc1Uuid()
                        removedPairings += rId to bluetoothAddress
                        val outcome = pairingRemovalOutcomes[rId] ?: PairingOutcome.REMOVED
                        host.dispatch(FfiSessionAction.ReportPairingRemoved(radioId = rawRadioId, outcome = outcome))
                    },
                ).also { createdBridge = it }
            }
        }
    }

    val deviceStore: RustDeviceStore = RustDeviceStore(hostProvider)
    val contactStore: RustContactStore = RustContactStore(hostProvider)
    val discoveredNodeStore: RustDiscoveredNodeStore = RustDiscoveredNodeStore(hostProvider)
    val roomMembershipStore: RustRoomMembershipStore = RustRoomMembershipStore(hostProvider)
    val remoteAdminTargetStore: RustRemoteAdminTargetStore = RustRemoteAdminTargetStore(hostProvider)

    suspend fun connectLink(
        link: MeshLink,
        endpoint: RadioEndpoint? = RadioEndpoint.Wifi(
            rawHost = "127.0.0.1",
            port = 5000,
            displayName = "TestRadio",
        ),
        timeoutMs: Long = 10_000L,
    ): Uuid = withContext(ioDispatcher) {
        val bridge = bridgeProvider.awaitBridge()
        val generation = bridge.attachLink(link, endpoint)
        val ready = withTimeout(timeoutMs) {
            bridge.connectionState.first {
                it is EngineConnectionState.Ready && it.generation == generation
            } as EngineConnectionState.Ready
        }
        ready.radioId.toMc1Uuid()
    }

    @Suppress("LongParameterList")
    suspend fun seedBackup(
        devices: List<DeviceDto> = emptyList(),
        contacts: List<ContactDto> = emptyList(),
        channels: List<ChannelDto> = emptyList(),
        messages: List<MessageDto> = emptyList(),
        messageRepeats: List<MessageRepeatDto> = emptyList(),
        reactions: List<ReactionDto> = emptyList(),
        discoveredNodes: List<DiscoveredNodeFixture> = emptyList(),
        blockedChannelSenders: List<BlockedChannelSenderDto> = emptyList(),
        roomMessages: List<RoomMessageDto> = emptyList(),
        savedTracePaths: List<SavedTracePathDto> = emptyList(),
        nodeStatusSnapshots: List<NodeStatusSnapshotDto> = emptyList(),
        userDefaults: BackupUserDefaultsDto? = null,
        appVersion: String = "1.0.0",
        appBuild: String = "1",
        exportDate: Double = 1_700_000_000.0,
        version: Int = BACKUP_FORMAT_CURRENT_VERSION,
        localUserDefaults: BackupUserDefaultsDto? = null,
        roomMemberships: List<RoomMembershipDto> = emptyList(),
        remoteAdminTargets: List<RemoteAdminTargetDto> = emptyList(),
    ): BackupImportResult {
        val file = File.createTempFile("seed-", ".mc1backup", rootDir)
        try {
            file.writeCompressedBackupFixture(
                appVersion = appVersion,
                appBuild = appBuild,
                exportDate = exportDate,
                devices = devices,
                contacts = contacts,
                channels = channels,
                messages = messages,
                messageRepeats = messageRepeats,
                reactions = reactions,
                roomMessages = roomMessages,
                savedTracePaths = savedTracePaths,
                blockedChannelSenders = blockedChannelSenders,
                nodeStatusSnapshots = nodeStatusSnapshots,
                discoveredNodes = discoveredNodes,
                userDefaults = userDefaults?.toFixtureJsonObject(),
                version = version,
                roomMemberships = roomMemberships,
                remoteAdminTargets = remoteAdminTargets,
            )
            val staged = backupCoordinator.stageHandleFromPath(file.absolutePath)
            return backupCoordinator.commitHandle(staged, localUserDefaults = localUserDefaults).toBackupImportResult()
        } finally {
            file.delete()
        }
    }

    suspend fun stageBackupJson(json: String): RustStagedBackup {
        val file = File.createTempFile("stage-", ".mc1backup", rootDir)
        try {
            file.writeCompressedBackupJson(json)
            return backupCoordinator.stageHandleFromPath(file.absolutePath)
        } finally {
            file.delete()
        }
    }

    suspend fun previewBackupJson(json: String): BackupImportPreview {
        val staged = stageBackupJson(json)
        return try {
            staged.preview
        } finally {
            staged.cancel()
        }
    }

    suspend fun stageAndCommitBackupJson(
        json: String,
        localUserDefaults: BackupUserDefaultsDto? = null,
    ): RustBackupCommitOutput {
        val staged = stageBackupJson(json)
        val raw = backupCoordinator.commitHandle(staged, localUserDefaults = localUserDefaults)
        return RustBackupCommitOutput(
            result = raw.toBackupImportResult(),
            restoredUserDefaults = raw.userDefaults,
        )
    }

    suspend fun exportBackupToFile(
        outputFile: File = File.createTempFile("export-", ".mc1backup", rootDir),
        exportDateEpochSeconds: Double = 1_700_000_000.0,
        appVersion: String = "1.0.0",
        appBuild: String = "1",
        userDefaults: BackupUserDefaultsDto? = null,
    ): BackupImportPreview = backupCoordinator.exportToPath(
        outputPath = outputFile.absolutePath,
        exportDateEpochSeconds = exportDateEpochSeconds,
        appVersion = appVersion,
        appBuild = appBuild,
        userDefaults = userDefaults,
    ).toImportPreview()

    suspend fun exportBackupJson(
        exportDateEpochSeconds: Double = 1_700_000_000.0,
        appVersion: String = "1.0.0",
        appBuild: String = "1",
        userDefaults: BackupUserDefaultsDto? = null,
    ): String {
        val outputFile = File.createTempFile("export-", ".mc1backup", rootDir)
        return try {
            exportBackupToFile(
                outputFile = outputFile,
                exportDateEpochSeconds = exportDateEpochSeconds,
                appVersion = appVersion,
                appBuild = appBuild,
                userDefaults = userDefaults,
            )
            inflateRawForTest(outputFile.readBytes()).decodeToString()
        } finally {
            outputFile.delete()
        }
    }

    suspend fun exportBackupJsonObject(
        exportDateEpochSeconds: Double = 1_700_000_000.0,
        appVersion: String = "1.0.0",
        appBuild: String = "1",
        userDefaults: BackupUserDefaultsDto? = null,
    ): JsonObject = backupJson.parseToJsonElement(
        exportBackupJson(
            exportDateEpochSeconds = exportDateEpochSeconds,
            appVersion = appVersion,
            appBuild = appBuild,
            userDefaults = userDefaults,
        ),
    ).jsonObject

    override fun close() {
        val bridge = synchronized(bridgeLock) {
            val b = createdBridge
            createdBridge = null
            b
        }
        bridge?.close()
        synchronized(bridgeLock) {
            bridgeScope?.cancel()
            bridgeScope = null
        }
        host.close()
        rootDir.deleteRecursively()
    }
}

private const val SEED_TIMEOUT_MS = 5_000L
private const val SEED_EPOCH_SECONDS = 1_700_000_000u

private fun seedInitialDevices(rootDir: File, dbDir: File, stagingDir: File, initialDevices: List<DeviceDto>) {
    val events = LinkedBlockingQueue<Any>()
    val observer = object : Mc1EventObserver {
        override fun onEvents(batch: FfiEventBatch) {
            events.addAll(batch.transportControl)
            events.addAll(batch.events)
        }
    }
    val cancel = FfiCancelToken()
    val seedFile = File.createTempFile("seed-devices-", ".mc1backup", rootDir).apply {
        writeCompressedBackupFixture(
            exportDate = SEED_EPOCH_SECONDS.toDouble(),
            devices = initialDevices,
        )
    }
    val noopSecrets = object : FfiSecretStore {
        override fun loadSecret(scope: SecretScope, publicKey: PublicKey): FfiSecretLoadResult =
            FfiSecretLoadResult.NotFound
        override fun saveSecret(
            scope: SecretScope,
            publicKey: PublicKey,
            secretUtf8: ByteArray,
        ): FfiSecretWriteResult = FfiSecretWriteResult.Ok
        override fun deleteSecret(scope: SecretScope, publicKey: PublicKey): FfiSecretWriteResult =
            FfiSecretWriteResult.Ok
    }
    val runtime = Mc1Runtime.open(dbDir.absolutePath, stagingDir.absolutePath, observer, noopSecrets)
    try {
        val staged = runtime.stageBackupFromPath(seedFile.absolutePath, cancel)
        runtime.commitStagedBackup(staged, SEED_EPOCH_SECONDS, null, cancel)
        events.clear()

        var mono = 1_000UL
        for (dev in initialDevices.sortedBy { it.pairingState == PairingState.PAIRED }) {
            if (dev.endpoints.isEmpty() && dev.pairingState != PairingState.PAIRED) continue
            if (dev.publicKey.size != 32) continue
            mono = registerSeededDeviceIdentity(runtime, events, dev, mono)
        }
    } finally {
        runtime.shutdown()
        runtime.close()
        cancel.close()
        seedFile.delete()
    }
}

private fun registerSeededDeviceIdentity(
    runtime: Mc1Runtime,
    events: LinkedBlockingQueue<Any>,
    dev: DeviceDto,
    startMono: ULong,
): ULong {
    var mono = startMono
    val unix = dev.lastConnected.toLong().coerceAtLeast(1L).toUInt()
    val btEndpoint = dev.endpoints
        .firstOrNull { it is RadioEndpoint.Ble || it is RadioEndpoint.CoreBluetooth }
        ?.toFfiEndpoint()
    runtime.transportConnected(btEndpoint, null, mono, unix)

    var readyGen: ULong? = null
    while (readyGen == null) {
        val ev = events.poll(SEED_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            ?: error("Timed out seeding device ${dev.nodeName}")
        when (ev) {
            is TransportDirective.SendFrame -> {
                mono += 10UL
                runtime.writeCompleted(ev.generation, ev.writeId, WriteOutcome.ACKED, EngineClock(mono, unix))
                val cmd = ev.bytes.firstOrNull()?.toInt()?.and(0xFF)
                val reply = when (cmd) {
                    TestMeshLink.CMD_APP_START -> TestMeshLink.selfInfoFrame(dev)
                    TestMeshLink.CMD_DEVICE_QUERY -> TestMeshLink.deviceInfoFrame(dev)
                    else -> byteArrayOf(TestMeshLink.RESP_OK)
                }
                mono += 10UL
                runtime.inboundFrame(ev.generation, reply, EngineClock(mono, unix))
            }
            is PushEvent.ConnectionStateChanged -> {
                when (val state = ev.v1) {
                    is EngineConnectionState.Syncing -> readyGen = state.generation
                    is EngineConnectionState.Ready -> readyGen = state.generation
                    else -> Unit
                }
            }
            else -> Unit
        }
    }

    mono += 10UL
    runtime.transportDisconnected(readyGen, FfiLinkDropReason.LOCAL_DISCONNECT, EngineClock(mono, unix))
    while (true) {
        val ev = events.poll(SEED_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            ?: error("Timed out disconnecting seeded device ${dev.nodeName}")
        if (ev is PushEvent.ConnectionStateChanged &&
            ev.v1 is EngineConnectionState.Disconnected &&
            (ev.v1 as EngineConnectionState.Disconnected).generation == readyGen
        ) {
            break
        }
    }
    events.clear()
    return mono + 100UL
}
