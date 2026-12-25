package one.meshcore.remotenode.ui

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.ConnectionMethod
import one.meshcore.backup.ContactDto
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.contact.ContactService
import one.meshcore.model.ContactType
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.remotenode.NodeCliMessages
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.remotenode.NodeSnapshotService
import one.meshcore.remotenode.RemoteNodeService
import one.meshcore.remotenode.RepeaterAdminService
import one.meshcore.remotenode.testContact
import one.meshcore.remotenode.testPublicKey
import one.meshcore.remotenode.testSession
import one.meshcore.remotenode.testUuid
import one.meshcore.room.RoomAdminService
import one.meshcore.rust.ConnectedRadioIdentity
import one.meshcore.rust.ControllableRustClock
import one.meshcore.rust.ControllableWakefulScheduler
import one.meshcore.rust.HostServicesRuntime
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.persistence.seedDevice
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.PushEvent
import uniffi.mc1_ffi.FfiSessionAction
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertTrue

private const val DEFAULT_WAIT_TIMEOUT_MS = 5_000L
private const val POLL_INTERVAL_MS = 2L
private const val LOCAL_COMMAND_TIMEOUT_MS = 8_000L
private const val PRE_ADVANCE_SETTLE_NS = 500_000_000L
private const val DEFAULT_UNIX_SECS = 1_700_000_000u
private const val FLOOD_PATH_LENGTH = 0xFF
private val DEFAULT_RADIO_PUBLIC_KEY = ByteArray(32) { 0x01 }
private val DEFAULT_DEVICE_ID = Uuid.normalized("D0000000-0000-0000-0000-000000000099")

// Waits in real time without suspending so runTest never auto-advances virtual time
// while the Rust engine thread and ViewModel coroutines settle.
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.awaitRust(timeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS, condition: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (true) {
        runCurrent()
        if (condition()) return
        if (System.nanoTime() >= deadline) {
            error("Timed out after ${timeoutMs}ms waiting for Rust condition")
        }
        Thread.sleep(POLL_INTERVAL_MS)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.awaitCliResponseTimer(harness: RemoteAdminTestHarness) {
    awaitRust {
        !harness.link.hasPendingImmediatePushes &&
            harness.scheduler.waitingCount.get() > 0 &&
            harness.scheduler.latestDelayMs.get() != LOCAL_COMMAND_TIMEOUT_MS
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.expireRustTimeouts(
    harness: RemoteAdminTestHarness,
    maxSteps: Int = 6,
    stepMs: Long = 45_000L,
    settled: () -> Boolean,
) {
    repeat(maxSteps) {
        runCurrent()
        if (settled()) return
        val preDeadline = System.nanoTime() + PRE_ADVANCE_SETTLE_NS
        while (
            System.nanoTime() < preDeadline &&
            (
                harness.link.hasPendingImmediatePushes ||
                    harness.scheduler.latestDelayMs.get() == LOCAL_COMMAND_TIMEOUT_MS
                )
        ) {
            runCurrent()
            if (settled()) return
            Thread.sleep(POLL_INTERVAL_MS)
        }
        runCurrent()
        if (settled()) return
        harness.advanceRustClock(stepMs)
        val deadline = System.nanoTime() + 150_000_000L
        while (System.nanoTime() < deadline || harness.link.hasPendingImmediatePushes) {
            runCurrent()
            if (settled()) return
            if (System.nanoTime() >= deadline + PRE_ADVANCE_SETTLE_NS) break
            Thread.sleep(POLL_INTERVAL_MS)
        }
    }
    awaitRust(condition = settled)
}

@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.answerCli(link: TestMeshLink, publicKey: ByteArray, commandSuffix: String, body: String) {
    awaitRust { link.sendCommandCalls.lastOrNull()?.second?.endsWith(commandSuffix) == true }
    val command = link.sendCommandCalls.last().second
    assertTrue(command.endsWith(commandSuffix))
    val wirePrefix = command.removeSuffix(commandSuffix)
    val beforeCount = link.getMessageCalls.size
    link.emitCliResponse("$wirePrefix$body", publicKey.copyOf(6))
    awaitRust { link.getMessageCalls.size >= beforeCount + 2 }
    runCurrent()
}

class RemoteAdminTestHarness private constructor(
    val runtime: TestRustRuntime,
    val clock: ControllableRustClock,
    val scheduler: ControllableWakefulScheduler,
    val link: TestMeshLink,
    val container: RustHostServices,
    val passwords: NodePasswordStore,
    val sessions: List<RemoteNodeSessionDto>,
    scope: CoroutineScope,
    initialRadioId: Uuid,
) : AutoCloseable {
    val inboundCliCount = AtomicInteger(0)
    private val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        observerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            runtime.host.events.collect { event ->
                if (event is PushEvent.InboundCliResponse) {
                    inboundCliCount.incrementAndGet()
                }
            }
        }
    }
    val repeater: RepeaterAdminService = container.repeaterAdminService
    val room: RoomAdminService = container.roomAdminService
    val remote: RemoteNodeService = container.remoteNodeService
    val defaultSession: RemoteNodeSessionDto get() = sessions.first()

    var currentRepeater: RepeaterAdminService? = repeater
    var currentRoom: RoomAdminService? = room
    var radioId: Uuid? = initialRadioId
    var currentContacts: ContactService? = null
    var currentSnapshots: NodeSnapshotService? = null

    val workspaces = RemoteAdminWorkspaces(
        scope,
        RemoteAdminWorkspaces.Dependencies(
            repeaterAdminService = { currentRepeater },
            roomAdminService = { currentRoom },
            contactService = { currentContacts },
            nodeSnapshotService = { currentSnapshots },
            radioId = { radioId },
            isRadioConnected = { true },
        ),
    )

    fun advanceRustClock(deltaMs: Long) {
        clock.advanceMs(deltaMs)
        runCatching { runBlocking { runtime.host.runBlockingWrite { it.tick(runtime.host.currentClock()) } } }
    }

    suspend fun setRemoteFloodFallbackEnabled(enabled: Boolean) {
        runtime.host.dispatch(FfiSessionAction.SetRemoteFloodFallbackEnabled(enabled))
    }

    suspend fun closeAsync() {
        observerScope.cancel()
        withContext(Dispatchers.IO) {
            runCatching { container.deactivateSession() }
            runCatching { runtime.bridgeProvider.awaitBridge().close() }
            runtime.close()
        }
    }

    override fun close() {
        runBlocking { closeAsync() }
    }

    companion object {
        @Suppress("LongParameterList")
        suspend fun create(
            scope: CoroutineScope,
            radioId: Uuid = testUuid(99),
            deviceId: Uuid = DEFAULT_DEVICE_ID,
            sessions: List<RemoteNodeSessionDto> = listOf(
                testSession(
                    radioID = radioId,
                    isConnected = true,
                    permissionLevel = RoomPermissionLevel.ADMIN,
                ),
            ),
            contacts: List<ContactDto>? = null,
            nodeStatusSnapshots: List<NodeStatusSnapshotDto> = emptyList(),
            floodRouted: Boolean = true,
            passwords: NodePasswordStore = InMemoryNodePasswordStore(),
            linkConfigurator: TestMeshLink.() -> Unit = {},
            remoteFloodFallbackEnabled: Boolean = false,
            nowEpochSeconds: () -> Double = { DEFAULT_UNIX_SECS.toDouble() },
        ): RemoteAdminTestHarness {
            val resolvedContacts = contacts ?: sessions.mapIndexed { index, session ->
                testContact(
                    radioID = radioId,
                    publicKey = session.publicKey,
                    type = when (session.role) {
                        one.meshcore.model.RemoteNodeRole.REPEATER -> ContactType.REPEATER
                        one.meshcore.model.RemoteNodeRole.ROOM_SERVER -> ContactType.ROOM
                        one.meshcore.model.RemoteNodeRole.SENSOR -> ContactType.SENSOR
                    },
                    name = session.name,
                ).copy(
                    id = testUuid(50 + index),
                    outPathLength = if (floodRouted) FLOOD_PATH_LENGTH else 1,
                    outPath = if (floodRouted) ByteArray(0) else byteArrayOf(0xA1.toByte()),
                )
            }
            val clock = ControllableRustClock(initialUnixSecs = DEFAULT_UNIX_SECS)
            val scheduler = ControllableWakefulScheduler(clock)
            val device: DeviceDto = seedDevice(
                id = deviceId,
                radioID = radioId,
                publicKey = DEFAULT_RADIO_PUBLIC_KEY,
                methods = listOf(ConnectionMethod.Bluetooth(deviceId, "TestRadio")),
            ).copy(nodeName = "TestRadio")
            val runtime = TestRustRuntime(
                prefix = "mc1-ui-remote-",
                passwordStore = passwords,
                clock = clock,
                wakefulScheduler = scheduler,
            )
            try {
                runtime.seedBackup(
                    devices = listOf(device),
                    contacts = resolvedContacts,
                    remoteNodeSessions = sessions,
                    nodeStatusSnapshots = nodeStatusSnapshots,
                )
                val link = TestMeshLink(
                    publicKey = DEFAULT_RADIO_PUBLIC_KEY,
                    nodeName = "TestRadio",
                    unixSecs = DEFAULT_UNIX_SECS,
                    initialContacts = resolvedContacts,
                    defaultRemoteKey = sessions.firstOrNull()?.publicKey ?: testPublicKey(),
                ).apply(linkConfigurator)

                withContext(Dispatchers.IO) {
                    val bridge = runtime.bridgeProvider.awaitBridge()
                    val syncComplete = kotlinx.coroutines.CompletableDeferred<Unit>()
                    val syncWatcherScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                    val watcher = syncWatcherScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        runtime.host.events.collect { event ->
                            if (event is PushEvent.SyncCompleted) {
                                syncComplete.complete(Unit)
                            }
                        }
                    }
                    try {
                        bridge.attachLink(link, deviceId, ConnectionMethod.Bluetooth(deviceId, "TestRadio"))
                        withTimeout(DEFAULT_WAIT_TIMEOUT_MS) {
                            bridge.connectionState.first { it is EngineConnectionState.Ready }
                            syncComplete.await()
                        }
                    } finally {
                        watcher.cancel()
                        syncWatcherScope.cancel()
                    }
                }
                runtime.host.dispatch(FfiSessionAction.SetRemoteFloodFallbackEnabled(remoteFloodFallbackEnabled))
                val container = RustHostServices(
                    host = runtime.host,
                    runtime = HostServicesRuntime(
                        scope = scope,
                        nowEpochSeconds = nowEpochSeconds,
                    ),
                    nodePasswordStore = passwords,
                )
                container.activateSession(
                    ConnectedRadioIdentity(
                        radioId = radioId,
                        selfPublicKey = DEFAULT_RADIO_PUBLIC_KEY,
                        selfNodeName = "TestRadio",
                        maxContacts = 50,
                        maxChannels = 4,
                        firmwareVersion = 10,
                    ),
                )
                return RemoteAdminTestHarness(
                    runtime = runtime,
                    clock = clock,
                    scheduler = scheduler,
                    link = link,
                    container = container,
                    passwords = passwords,
                    sessions = sessions,
                    scope = scope,
                    initialRadioId = radioId,
                )
            } catch (error: Throwable) {
                runCatching { runtime.close() }
                throw error
            }
        }
    }
}

suspend fun <T> withRustHost(block: suspend (RustRuntimeHost) -> T): T {
    val runtime = TestRustRuntime(prefix = "mc1-ui-host-")
    return try {
        block(runtime.host)
    } finally {
        runtime.close()
    }
}

val remoteCliMessages = NodeCliMessages(
    bannerConnected = { "Connected to $it" },
    bannerHint = "Help available",
    cancelled = "Cancelled",
    rebootSent = "Reboot sent",
    powerOffSent = "Power off command sent",
    promptSuffix = "> ",
    help = listOf("Help"),
)

suspend fun TestScope.repeaterStatusHarness(thrown: MutableList<Throwable>): RemoteAdminTestHarness {
    val scope = CoroutineScope(
        SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, error ->
            thrown += error
        },
    )
    return RemoteAdminTestHarness.create(scope = scope)
}

fun repeaterStatusViewModel(harness: RemoteAdminTestHarness): NodeStatusViewModel = NodeStatusViewModel(
    scope = harness.container.scope,
    session = harness.defaultSession,
    dependencies = NodeStatusViewModel.Dependencies(repeaterAdminService = { harness.repeater }),
)
