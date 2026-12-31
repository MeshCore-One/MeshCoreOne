package one.meshcore.remotenode

import one.meshcore.backup.ContactDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.meshcore.Neighbour
import one.meshcore.meshcore.NeighboursResponse
import one.meshcore.meshcore.OwnerInfoResponse
import one.meshcore.meshcore.StatusResponse
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testRemoteAdminTargetDto
import kotlin.time.Duration

fun locationSnapshot(timestamp: Double, lat: Double?, lon: Double?, alt: Double? = null): NodeStatusSnapshotDto =
    NodeStatusSnapshotDto(
        id = Uuid.normalized("A0000000-0000-0000-0000-${timestamp.toLong().toString().padStart(12, '0')}"),
        timestamp = timestamp,
        nodePublicKey = ByteArray(32) { 0x01 },
        latitude = lat,
        longitude = lon,
        altitude = alt,
    )

fun testUuid(n: Int): Uuid = Uuid.normalized("A0000000-0000-0000-0000-${n.toString().padStart(12, '0')}")

fun testPublicKey(seed: Int = 0x42): ByteArray = ByteArray(32) { seed.toByte() }

@Suppress("LongParameterList")
fun testSession(
    id: Uuid = testUuid(1),
    radioID: Uuid = testUuid(99),
    publicKey: ByteArray = testPublicKey(),
    role: RemoteNodeRole = RemoteNodeRole.REPEATER,
    isConnected: Boolean = false,
    permissionLevel: RoomPermissionLevel = RoomPermissionLevel.GUEST,
): RemoteAdminTargetDto = testRemoteAdminTargetDto(
    id = id,
    radioID = radioID,
    publicKey = publicKey,
    name = "Test Node",
    role = role,
    isConnected = isConnected,
    permissionLevel = permissionLevel,
)

@Suppress("LongParameterList")
fun testContact(
    radioID: Uuid = testUuid(99),
    publicKey: ByteArray = testPublicKey(),
    type: one.meshcore.model.ContactType = one.meshcore.model.ContactType.REPEATER,
    name: String = "Test Node",
    latitude: Double = 0.0,
    longitude: Double = 0.0,
    isFavorite: Boolean = false,
): ContactDto = testContactDto(
    id = testUuid(50),
    radioID = radioID,
    publicKey = publicKey,
    name = name,
    typeRawValue = type.raw,
    latitude = latitude,
    longitude = longitude,
    isFavorite = isFavorite,
)

@Suppress("LongParameterList")
fun testStatusResponse(
    publicKey: ByteArray = testPublicKey(),
    battery: Int = 3850,
    lastSNR: Double = 8.5,
    lastRSSI: Int = -87,
    noiseFloor: Int = -120,
    uptime: Long = 3600,
): StatusResponse = StatusResponse(
    layout = "repeater",
    publicKeyPrefix = publicKey.copyOf(6).toImmutableBytes(),
    battery = battery,
    txQueueLength = 1,
    noiseFloor = noiseFloor,
    lastRSSI = lastRSSI,
    packetsReceived = 1000,
    packetsSent = 500,
    airtime = 500,
    uptime = uptime,
    sentFlood = 200,
    sentDirect = 100,
    receivedFlood = 400,
    receivedDirect = 300,
    fullEvents = 7,
    lastSNR = lastSNR,
    directDuplicates = 11,
    floodDuplicates = 22,
    rxAirtime = 100,
    receiveErrors = 3,
)

fun testTelemetryResponse(
    publicKey: ByteArray = testPublicKey(),
    rawData: ByteArray = ByteArray(0),
    points: List<LPPDataPoint> = emptyList(),
): TelemetryResponse = TelemetryResponse(
    publicKeyPrefix = publicKey.copyOf(6).toImmutableBytes(),
    tag = null,
    rawData = rawData.toImmutableBytes(),
    points = points,
)

fun voltagePoint(): LPPDataPoint = LPPDataPoint(1, LPPSensorType.VOLTAGE, LPPValue.FloatValue(3.99))

fun testOwnerInfoResponse(
    firmwareVersion: String = "v1.11.0",
    nodeName: String = "Test Node",
    ownerInfo: String = "owner",
): OwnerInfoResponse = OwnerInfoResponse(firmwareVersion = firmwareVersion, nodeName = nodeName, ownerInfo = ownerInfo)

fun testNeighbour(prefix: Int = 0x01, snr: Double = 5.0, secondsAgo: Long = 60): Neighbour =
    Neighbour(publicKeyPrefix = ByteArray(6) { prefix.toByte() }.toImmutableBytes(), secondsAgo = secondsAgo, snr = snr)

fun testNeighboursResponse(
    publicKey: ByteArray = testPublicKey(),
    totalCount: Int = 0,
    neighbours: List<Neighbour> = emptyList(),
): NeighboursResponse = NeighboursResponse(
    publicKeyPrefix = publicKey.copyOf(6).toImmutableBytes(),
    tag = ByteArray(0).toImmutableBytes(),
    totalCount = totalCount,
    neighbours = neighbours,
)

class ScriptedCliSender {
    val sent = mutableListOf<String>()

    val timeouts = mutableListOf<Duration>()
    var respond: (command: String) -> String = { "OK" }
    var onSend: ((String) -> Unit)? = null

    val send: suspend (command: String, timeout: Duration) -> String = { command, timeout ->
        sent += command
        timeouts += timeout
        onSend?.invoke(command)
        respond(command)
    }

    val lastTimeout: Duration? get() = timeouts.lastOrNull()

    val setCommands: List<String> get() = sent.filter { it.startsWith("set ") }
}
