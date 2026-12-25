package one.meshcore.room.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import one.meshcore.backup.ConnectionMethod
import one.meshcore.backup.ContactDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.ConnectionIntentStore
import one.meshcore.connection.meshLinkFactory
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.remotenode.testPublicKey
import one.meshcore.remotenode.testUuid
import one.meshcore.room.RoomServerLogin
import one.meshcore.room.joinRoom
import one.meshcore.rust.HostServicesRuntime
import one.meshcore.rust.LoginWireReply
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.StatusWireReply
import one.meshcore.rust.TelemetryWireReply
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.bridge.RustBridgeClock
import one.meshcore.testing.persistence.seedDevice
import one.meshcore.testing.testContactDto
import one.meshcore.transport.WakefulScheduler
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlin.time.Duration

internal const val ROOM_RIG_UNIX_SECS: Long = 1_720_000_000L
internal const val ROOM_ACL_GUEST: Byte = 0x00
internal const val ROOM_ACL_READ_ONLY: Byte = 0x01
internal const val ROOM_ACL_READ_WRITE: Byte = 0x02
internal const val ROOM_ACL_ADMIN: Byte = 0x03
internal const val ROOM_FLOOD_PATH_LENGTH: Int = 0xFF
internal const val ROOM_DIRECT_PATH_LENGTH: Int = 0x00

internal class RoomVirtualTime(
    initialMonoMs: Long = 1_000L,
    private val unixSecs: UInt = ROOM_RIG_UNIX_SECS.toUInt(),
) : RustBridgeClock,
    WakefulScheduler {
    private data class Waiter(val wakeAtMs: Long, val signal: CompletableDeferred<Unit>)

    private val nowMs = AtomicLong(initialMonoMs)
    private val waiters = CopyOnWriteArrayList<Waiter>()

    val waitingCount: Int get() = waiters.size

    fun hasWaiterAtLeast(minDelay: Duration): Boolean {
        val threshold = nowMs.get() + minDelay.inWholeMilliseconds
        return waiters.any { it.wakeAtMs >= threshold }
    }

    override fun monotonicMs(): ULong = nowMs.get().toULong()

    override fun unixSeconds(): UInt = unixSecs

    override suspend fun awaitDelay(duration: Duration) {
        val target = nowMs.get() + duration.inWholeMilliseconds.coerceAtLeast(1L)
        val signal = CompletableDeferred<Unit>()
        val waiter = Waiter(target, signal)
        waiters.add(waiter)
        if (nowMs.get() >= target && waiters.remove(waiter)) {
            signal.complete(Unit)
        }
        try {
            signal.await()
        } finally {
            waiters.remove(waiter)
        }
    }

    fun advanceBy(duration: Duration) {
        val next = nowMs.addAndGet(duration.inWholeMilliseconds.coerceAtLeast(0L))
        for (waiter in waiters.toList()) {
            if (next >= waiter.wakeAtMs && waiters.remove(waiter)) {
                waiter.signal.complete(Unit)
            }
        }
    }
}

private const val REQ_TYPE_KEEP_ALIVE: Byte = 0x02

internal fun TestMeshLink.pushRoomMessage(
    roomPrefix6: ByteArray,
    timestampSecs: UInt,
    authorPrefix4: ByteArray,
    text: String,
) = pushQueuedMessage(TestMeshLink.roomMessageFrame(roomPrefix6, timestampSecs, authorPrefix4, text))

internal fun TestMeshLink.keepAliveCallCount(): Int = sentFrames.count { frame ->
    frame.size >= 38 &&
        (frame[0].toInt() and 0xFF) == TestMeshLink.CMD_BINARY_REQ &&
        frame[33] == REQ_TYPE_KEEP_ALIVE
}

@Suppress("LongParameterList")
internal fun roomStatusPayload(
    batteryMv: Int = 3_850,
    txQueueLength: Int = 0,
    noiseFloor: Int = -115,
    lastRssi: Int = -80,
    packetsReceived: UInt = 10u,
    packetsSent: UInt = 12u,
    airtime: UInt = 100u,
    uptime: UInt = 3_600u,
    sentFlood: UInt = 5u,
    sentDirect: UInt = 7u,
    receivedFlood: UInt = 4u,
    receivedDirect: UInt = 6u,
    fullEvents: Int = 0,
    lastSnrQuarterDb: Int = 32,
    directDuplicates: Int = 0,
    floodDuplicates: Int = 0,
    posted: Int = 42,
    pushed: Int = 7,
): ByteArray = ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN)
    .putShort(batteryMv.toShort())
    .putShort(txQueueLength.toShort())
    .putShort(noiseFloor.toShort())
    .putShort(lastRssi.toShort())
    .putInt(packetsReceived.toInt())
    .putInt(packetsSent.toInt())
    .putInt(airtime.toInt())
    .putInt(uptime.toInt())
    .putInt(sentFlood.toInt())
    .putInt(sentDirect.toInt())
    .putInt(receivedFlood.toInt())
    .putInt(receivedDirect.toInt())
    .putShort(fullEvents.toShort())
    .putShort(lastSnrQuarterDb.toShort())
    .putShort(directDuplicates.toShort())
    .putShort(floodDuplicates.toShort())
    .putShort(posted.toShort())
    .putShort(pushed.toShort())
    .array()

internal fun lppVoltageBytes(channel: Int = 1, volts: Double = 3.99): ByteArray {
    val raw = (volts * 100.0).roundToInt().coerceIn(0, 0xFFFF)
    return byteArrayOf(
        channel.toByte(),
        116.toByte(),
        ((raw shr 8) and 0xFF).toByte(),
        (raw and 0xFF).toByte(),
    )
}

internal fun lppGpsBytes(channel: Int = 1, latitude: Double, longitude: Double, altitude: Double): ByteArray {
    fun be24(value: Int): ByteArray = byteArrayOf(
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )
    val lat = (latitude * 10_000.0).roundToInt()
    val lon = (longitude * 10_000.0).roundToInt()
    val alt = (altitude * 100.0).roundToInt()
    return byteArrayOf(channel.toByte(), 136.toByte()) + be24(lat) + be24(lon) + be24(alt)
}

internal class ConnectedRoomRustRig(
    val runtime: TestRustRuntime,
    val time: RoomVirtualTime,
    val link: TestMeshLink,
    val managerScope: CoroutineScope,
    val manager: AndroidRadioTransport,
    val services: RustHostServices,
) : AutoCloseable {
    suspend fun joinRoom(publicKey: ByteArray = testPublicKey(), password: String = "secret"): RemoteNodeSessionDto =
        withContext(Dispatchers.Default) {
            val contact = requireNotNull(services.contactStore.fetchContact(services.radioId, publicKey)) {
                "Room contact must be synced before joinRoom"
            }
            services.roomServerService.joinRoom(
                radioID = services.radioId,
                contact = contact,
                password = password,
                login = RoomServerLogin(rememberPassword = true),
            )
        }

    override fun close() {
        runBlocking {
            runCatching { manager.disconnect() }
            managerScope.coroutineContext.job.cancelAndJoin()
        }
        runtime.close()
    }
}

internal fun roomWireContact(
    radioID: Uuid = testUuid(99),
    publicKey: ByteArray = testPublicKey(),
    name: String = "Test Room",
    outPathLength: Int = ROOM_DIRECT_PATH_LENGTH,
): ContactDto = testContactDto(
    id = testUuid(50),
    radioID = radioID,
    publicKey = publicKey,
    name = name,
    typeRawValue = ContactType.ROOM.raw,
    outPathLength = outPathLength,
)

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LongParameterList")
internal suspend fun TestScope.openConnectedRoomRig(
    radioId: Uuid = testUuid(99),
    deviceId: Uuid = testUuid(90),
    radioPublicKey: ByteArray = ByteArray(32) { 0x01 },
    contacts: List<ContactDto> = listOf(roomWireContact(radioID = radioId)),
    initialSessions: List<RemoteNodeSessionDto> = emptyList(),
    initialSnapshots: List<NodeStatusSnapshotDto> = emptyList(),
    loginPermissionRaw: Byte = ROOM_ACL_ADMIN,
    passwordStore: NodePasswordStore = InMemoryNodePasswordStore(),
    unixSecs: UInt = ROOM_RIG_UNIX_SECS.toUInt(),
): ConnectedRoomRustRig {
    val time = RoomVirtualTime(unixSecs = unixSecs)
    val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val link = TestMeshLink(
        publicKey = radioPublicKey,
        unixSecs = unixSecs,
        initialContacts = contacts,
    ).apply {
        onSendLogin = { _, _, _ ->
            LoginWireReply.Success(
                isAdmin = loginPermissionRaw == ROOM_ACL_ADMIN,
                permissions = loginPermissionRaw.toInt(),
                firmwareLevel = 1,
            )
        }
        onRequestStatus = { _, _ -> StatusWireReply.RawPayload(roomStatusPayload()) }
        onRequestTelemetry = { _, _ -> TelemetryWireReply.RawLpp(ByteArray(0)) }
        onPathDiscovery = { listOf(byteArrayOf(TestMeshLink.RESP_ERR, 0x01)) }
    }
    val seededDevice = seedDevice(
        id = deviceId,
        radioID = radioId,
        publicKey = radioPublicKey,
        methods = listOf(ConnectionMethod.WiFi("127.0.0.1", 4403, null)),
    )
    val useBackupSeed = initialSessions.isNotEmpty() || initialSnapshots.isNotEmpty()
    val runtime = TestRustRuntime(
        prefix = "mc1-room-ui-test-",
        ioDispatcher = Dispatchers.IO,
        passwordStore = passwordStore,
        clock = time,
        wakefulScheduler = time,
        initialDevices = if (useBackupSeed) emptyList() else listOf(seededDevice),
    )
    return try {
        if (useBackupSeed) {
            withContext(Dispatchers.Default) {
                runtime.seedBackup(
                    devices = listOf(seededDevice),
                    contacts = contacts,
                    remoteNodeSessions = initialSessions,
                    nodeStatusSnapshots = initialSnapshots,
                )
            }
        }
        val prefs = InMemoryPreferencesStore()
        val manager = AndroidRadioTransport(
            scope = managerScope,
            links = meshLinkFactory(
                ble = { link },
                wifi = { _, _, _ -> link },
            ),
            nowEpochSeconds = { unixSecs.toDouble() },
            preferences = prefs,
            intentStore = ConnectionIntentStore(prefs),
            hostServicesFactory = { host, isInForeground, shouldNotifySyncCompleted ->
                RustHostServices(
                    host = host,
                    runtime = HostServicesRuntime(
                        scope = managerScope,
                        nowEpochSeconds = { unixSecs.toDouble() },
                        isInForeground = isInForeground,
                    ),
                    preferences = prefs,
                    nodePasswordStore = passwordStore,
                    shouldNotifySyncCompleted = shouldNotifySyncCompleted,
                )
            },
            rustHostProvider = runtime.hostProvider,
            rustBridgeProvider = runtime.bridgeProvider,
        )
        withContext(Dispatchers.Default) {
            manager.connectWifi("127.0.0.1", 4403)
        }
        val services = requireNotNull(manager.services) { "AndroidRadioTransport.services was null after connectWifi" }
        ConnectedRoomRustRig(
            runtime = runtime,
            time = time,
            link = link,
            managerScope = managerScope,
            manager = manager,
            services = services,
        )
    } catch (error: Throwable) {
        runBlocking { managerScope.coroutineContext.job.cancelAndJoin() }
        runtime.close()
        throw error
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.awaitCondition(
    timeoutMs: Long = 5_000L,
    message: () -> String = { "Timed out waiting for condition" },
    condition: () -> Boolean,
) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (true) {
        runCurrent()
        if (condition()) return
        if (System.nanoTime() >= deadline) {
            error(message())
        }
        Thread.sleep(5)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.advanceRustUntil(
    rig: ConnectedRoomRustRig,
    step: Duration,
    timeoutMs: Long = 5_000L,
    message: () -> String = { "Timed out advancing Rust time waiting for condition" },
    condition: () -> Boolean,
) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (true) {
        runCurrent()
        if (condition()) return
        if (System.nanoTime() >= deadline) {
            error(message())
        }
        if (rig.time.waitingCount > 0) {
            rig.time.advanceBy(step)
        }
        Thread.sleep(5)
    }
}

internal inline fun <T> withIdleRustRuntime(block: (TestRustRuntime) -> T): T =
    TestRustRuntime(prefix = "mc1-room-idle-").use(block)
