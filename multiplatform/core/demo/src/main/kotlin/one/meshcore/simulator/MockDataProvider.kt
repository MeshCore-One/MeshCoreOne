package one.meshcore.simulator

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import one.meshcore.backup.ContactDto
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

data class LinkPreviewSeed(val messageID: Uuid, val url: String, val title: String, val imageData: ByteArray)

data class ReactedMessageSeed(val messageID: Uuid, val summary: String)

@Serializable
private data class DemoCorpus(
    val contacts: List<DemoContactSpec>,
    val channels: List<DemoChannelSpec>,
    val messages: List<DemoMessageSpec>,
    val meshHQSessions: MeshHQTemplateSpec,
    val linkPreviews: List<DemoLinkPreviewSpec>,
    val reactedMessages: List<DemoReactedMessageSpec>,
    val reactions: List<DemoReactionSpec>,
    val messageRepeats: List<DemoRepeatSpec>,
    val rxLogEntries: List<DemoRxLogSpec>,
    val locationTrack: List<List<Double?>>,
)

@Serializable
private data class DemoContactSpec(
    val id: String,
    val seed: Int,
    val name: String,
    val type: String,
    val outPathHex: String,
    val lastAdvertAge: Long,
    val lat: Double,
    val lon: Double,
    val lastModifiedAge: Long = 0,
    val nickname: String? = null,
    val isBlocked: Boolean = false,
    val isFavorite: Boolean = false,
    val lastMessageAge: Long? = null,
    val unreadCount: Int = 0,
)

@Serializable
private data class DemoChannelSpec(
    val id: String,
    val index: Int,
    val name: String,
    val secretSeed: Int? = null,
    val hashName: String? = null,
    val unreadCount: Int = 0,
    val unreadMentionCount: Int = 0,
    val isPinned: Boolean = false,
    val notificationLevel: String? = null,
    val lastMessageAge: Long,
)

@Serializable
private data class DemoMessageSpec(
    val id: String,
    val ageSeconds: Double,
    val text: String,
    val direction: String,
    val status: String = "DELIVERED",
    val contactId: String? = null,
    val channelIndex: Int? = null,
    val textType: String = "PLAIN",
    val ackCode: Long? = null,
    val pathHashMode: Int,
    val hopCount: Int,
    val snr: Double? = null,
    val pathNodesHex: String? = null,
    val longRelay: Boolean = false,
    val senderKeySeed: Int? = null,
    val senderNodeName: String? = null,
    val isRead: Boolean = true,
    val replyToId: String? = null,
    val rtt: Long? = null,
    val heardRepeats: Int = 0,
    val retryAttempt: Int = 0,
    val containsSelfMention: Boolean = false,
    val timestampCorrected: Boolean = false,
    val senderTimestampAge: Double? = null,
    val routeType: String? = null,
    val regionScope: String? = null,
    val regionScopeMatches: List<String> = emptyList(),
)

@Serializable
private data class MeshHQTemplateSpec(val senders: List<String>, val lines: List<String>)

@Serializable
private data class DemoLinkPreviewSpec(val messageId: String, val url: String, val title: String)

@Serializable
private data class DemoReactedMessageSpec(val messageId: String, val summary: String)

@Serializable
private data class DemoReactionSpec(
    val id: String,
    val messageId: String,
    val emoji: String,
    val sender: String,
    val contactId: String? = null,
    val channelIndex: Int? = null,
)

@Serializable
private data class DemoRepeatSpec(
    val id: String,
    val messageId: String,
    val ageSeconds: Double,
    val pathHex: String,
    val pathHashMode: Int,
    val hopCount: Int,
    val snr: Double,
    val rssi: Int,
)

@Serializable
private data class DemoRxLogSpec(
    val id: String,
    val offsetSeconds: Long,
    val payloadHex: String,
    val regionScope: String? = null,
)

@Suppress("TooManyFunctions")
object MockDataProvider {
    val simulatorDeviceID: Uuid = Uuid.normalized("00000000-0000-0000-0000-000000000001")
    val aliceChenID: Uuid = Uuid.normalized("00000000-0000-0000-0000-000000000010")
    val bobMartinezID: Uuid = Uuid.normalized("00000000-0000-0000-0000-000000000020")
    val charlieNodeID: Uuid = Uuid.normalized("00000000-0000-0000-0000-000000000030")
    val dianasRoomID: Uuid = Uuid.normalized("00000000-0000-0000-0000-000000000040")
    val eveThompsonID: Uuid = Uuid.normalized("00000000-0000-0000-0000-000000000050")
    val frankWilsonID: Uuid = Uuid.normalized("00000000-0000-0000-0000-000000000060")
    val ghostNodeID: Uuid = Uuid.normalized("00000000-0000-0000-0000-000000000070")
    val hannahLeeID: Uuid = Uuid.normalized("00000000-0000-0000-0000-000000000080")

    val publicChannelID: Uuid = Uuid.normalized("000000C0-0000-0000-0000-000000000000")
    val bayAreaChannelID: Uuid = Uuid.normalized("000000C0-0000-0000-0000-000000000001")
    val trailCrewChannelID: Uuid = Uuid.normalized("000000C0-0000-0000-0000-000000000002")
    val meshHQChannelID: Uuid = Uuid.normalized("000000C0-0000-0000-0000-000000000003")
    val emergencyChannelID: Uuid = Uuid.normalized("000000C0-0000-0000-0000-000000000004")

    const val PUBLIC_CHANNEL_INDEX: Int = 0
    const val BAY_AREA_CHANNEL_INDEX: Int = 1
    const val TRAIL_CREW_CHANNEL_INDEX: Int = 2
    const val MESH_HQ_CHANNEL_INDEX: Int = 3
    const val EMERGENCY_CHANNEL_INDEX: Int = 4
    const val MESH_HQ_TOTAL_MESSAGES: Int = 80
    const val MESH_HQ_UNREAD_COUNT: Int = 60

    val aliceReactedMessageID: Uuid = Uuid.normalized("10000000-0000-0000-0000-000000000002")
    val aliceLinkPreviewMessageID: Uuid = Uuid.normalized("10000000-0000-0000-0000-00000000000A")
    val frankRepeatMessageID: Uuid = Uuid.normalized("60000000-0000-0000-0000-000000000002")
    val frankFloodUniqueMessageID: Uuid = Uuid.normalized("60000000-0000-0000-0000-000000000004")
    val frankFloodAmbiguousMessageID: Uuid = Uuid.normalized("60000000-0000-0000-0000-000000000005")
    val bayAreaReactedMessageID: Uuid = Uuid.normalized("C1000000-0000-0000-0000-000000000002")
    val bayAreaMentionMessageID: Uuid = Uuid.normalized("C1000000-0000-0000-0000-000000000003")
    val publicAmbiguousRegionMessageID: Uuid = Uuid.normalized("C0000000-0000-0000-0000-000000000005")
    val uniqueRxLogEntryID: Uuid = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
    val ambiguousRxLogEntryID: Uuid = Uuid.normalized("A0000000-0000-0000-0000-000000000002")

    const val UNIQUE_REGION_NAME: String = "US915"
    val ambiguousRegionNames: List<String> = listOf("de-by", "de-hh")

    const val INLINE_IMAGE_URL: String = "https://meshcoreone.com/summit.jpg"
    const val SIMULATOR_DEVICE_NAME: String = "MeshCore One Sim"

    val SIMULATOR_HANDLE: String = simulatorDeviceID.value

    private const val CORPUS_RESOURCE = "/one/meshcore/simulator/demo_corpus.json"
    private const val PUBLIC_KEY_SIZE: Int = 32
    private const val CHANNEL_SECRET_SIZE: Int = 16
    private const val SENDER_KEY_PREFIX_LENGTH = 6
    private const val MESSAGE_HASH_PREFIX_LENGTH = 8
    private const val BYTE_MASK: Int = 0xFF
    private const val MESH_HQ_SECONDS_BETWEEN_MESSAGES = 120
    private const val MESH_HQ_OUTGOING_EVERY = 8
    private const val MESH_HQ_OUTGOING_REMAINDER = 7
    private const val MESH_HQ_SNR_BUCKETS = 5
    private const val MESH_HQ_SNR_BASE = 6.5
    private const val MESH_HQ_SNR_STEP = 0.4
    private const val MESH_HQ_ACK_CODE_BASE = 52_000L
    private const val HEX_RADIX = 16
    private const val HEX_ID_PAD_WIDTH = 12
    private const val LOCATION_HISTORY_START_MILLIVOLTS = 4050
    private const val LOCATION_HISTORY_END_MILLIVOLTS = 3860
    private const val LONG_RELAY_PATH_SIZE = 75
    private const val HANNAH_KEY_SEED = 80
    private const val LONG_RELAY_STRIDE = 3
    private const val RX_PAYLOAD_TYPE_BITS = 5
    private val RX_RAW_PAYLOAD = byteArrayOf(0x15, 0x01, 0x02, 0x03)
    private val RX_PATH_NODE = byteArrayOf(0x42)
    private val RX_TRANSPORT_CODE = byteArrayOf(0x11, 0x22, 0x33, 0x44)

    private val corpus: DemoCorpus by lazy {
        val stream = checkNotNull(MockDataProvider::class.java.getResourceAsStream(CORPUS_RESOURCE)) {
            "Missing simulator resource $CORPUS_RESOURCE"
        }
        stream.bufferedReader().use { Json.decodeFromString<DemoCorpus>(it.readText()) }
    }

    fun mockPublicKey(seed: Int): ByteArray = ByteArray(PUBLIC_KEY_SIZE) { index -> wrappingByte(index + seed) }

    fun channelSecret(seed: Int): ByteArray = ByteArray(CHANNEL_SECRET_SIZE) { index -> wrappingByte(index + seed) }

    fun wrappingByte(value: Int): Byte = (value and BYTE_MASK).toByte()

    fun isSimulatorDeviceId(id: Uuid): Boolean = id == simulatorDeviceID

    fun simulatorDevice(nowEpochSeconds: Double): DeviceDto = DeviceDto(
        id = simulatorDeviceID,
        radioID = simulatorDeviceID,
        publicKey = mockPublicKey(seed = 1),
        nodeName = "Sim",
        firmwareVersion = 8,
        firmwareVersionString = "v1.11.0",
        manufacturerName = "Mock Device",
        buildDate = "2025-12-20",
        maxContacts = 100,
        maxChannels = 8,
        frequency = 915_000,
        bandwidth = 250_000,
        spreadingFactor = 10,
        codingRate = 5,
        txPower = 20,
        maxTxPower = 20,
        latitude = 37.7749,
        longitude = -122.4194,
        blePin = 0,
        clientRepeat = false,
        pathHashMode = 0,
        manualAddContacts = false,
        autoAddConfig = 0,
        autoAddMaxHops = 0,
        multiAcks = 2,
        telemetryModeBase = 2,
        telemetryModeLoc = 0,
        telemetryModeEnv = 0,
        advertLocationPolicy = 0,
        lastConnected = nowEpochSeconds,
        lastContactSync = 0,
        isActive = true,
    )

    fun contacts(now: Double): List<ContactDto> = corpus.contacts.map { spec ->
        val outPath = spec.outPathHex.hexToByteArray()
        ContactDto(
            id = Uuid.normalized(spec.id),
            radioID = simulatorDeviceID,
            publicKey = mockPublicKey(spec.seed),
            name = spec.name,
            typeRawValue = ContactType.valueOf(spec.type).raw,
            flags = 0,
            outPathLength = outPath.size,
            outPath = outPath,
            lastAdvertTimestamp = (now - spec.lastAdvertAge).toLong(),
            latitude = spec.lat,
            longitude = spec.lon,
            lastModified = (now - spec.lastModifiedAge).toLong(),
            nickname = spec.nickname,
            isBlocked = spec.isBlocked,
            isMuted = false,
            isFavorite = spec.isFavorite,
            unreadCount = spec.unreadCount,
            lastMessageDate = spec.lastMessageAge?.let { now - it },
        )
    }

    internal fun locationHistoryNodePublicKey(): ByteArray = mockPublicKey(seed = HANNAH_KEY_SEED)

    fun nodeStatusSnapshots(now: Double): List<NodeStatusSnapshotDto> {
        val key = locationHistoryNodePublicKey()
        val track = corpus.locationTrack
        return track.mapIndexed { index, row ->
            val minutesAgo = row[0]!!
            val progress = index.toDouble() / maxOf(track.lastIndex, 1)
            val millivolts = LOCATION_HISTORY_START_MILLIVOLTS -
                ((LOCATION_HISTORY_START_MILLIVOLTS - LOCATION_HISTORY_END_MILLIVOLTS) * progress).toInt()
            val hex = index.toString(HEX_RADIX).uppercase().padStart(HEX_ID_PAD_WIDTH, '0')
            NodeStatusSnapshotDto(
                id = Uuid.normalized("D0800000-0000-0000-0000-$hex"),
                timestamp = now - minutesAgo * SECONDS_PER_MINUTE,
                nodePublicKey = key,
                batteryMillivolts = millivolts,
                lastSNR = 8.5 - progress * 3,
                lastRSSI = -72,
                noiseFloor = -108,
                uptimeSeconds = (6 * 3600 + index * 1800).toLong(),
                latitude = row[1]!!,
                longitude = row[2]!!,
                altitude = row[3],
            )
        }
    }

    private const val MILLIS_PER_SECOND = 1_000L
    private const val SECONDS_PER_MINUTE = 60.0

    @OptIn(ExperimentalEncodingApi::class)
    val demoImageData: ByteArray = Base64.decode(DEMO_IMAGE_BASE64)

    private const val DEMO_IMAGE_BASE64 =
        "iVBORw0KGgoAAAANSUhEUgAAAHgAAABQCAIAAABd+SbeAAAE00lEQVR42u3Q1Y4dVBiA0f0gXHDFo0AIIYQQAiGkIaS0pVBK" +
            "KW0ppUNl9Iy7u7u7u7u7u7tVaGbSyekc+78bQshO1hMsdRLwodwp8YJ4SbwiXv83qEP/j84dEcfEidgp8YJ4SbwiXsuofb+P" +
            "jR0Qh8QRcUyciJ0SL4iXtqhd309M7RH7xAFxSBwRx8SJ2KllatvnUyt2xHaJPWKfOCAOiSPi2ITa9P7Mpi1im9gR2yX2iH3i" +
            "gDg0ota9PhfaIDaJLWKb2BHbJfaI/TNqxfOLVWKNWCc2iE1ii9gmdsTUkseXF5aJFbFVYo1YJzaITWJLQC14fHXJIrFELBMr" +
            "YqvEGrFObFil5ty/NmueWCAWiSVimVgRWyXWLFAzbt9YMUvMEfPEArFILBHLxMq71JTrtxLTxIzYLDFHzBMLxCKx9JaaMFyR" +
            "mySmiGliRmyWmCPmiQXDFTXq8t0bY8Q4MUFMElPENDFDzMqoYefvjY0Qo2JjxDgxQUwSU8S0LWrQ6aqpIWKYGCFGxcaIcWKC" +
            "mLRM9Ttes2SAGCSGiGFihBgVGyPGzVG9jjes6yP6iQFikBgihokRYtSI6na4KdRD9Ir1Ef3EADFIDBHDZ1SH/Y+dRBfRTfQQ" +
            "vWJ9RD8xQKi257fOtRMdRCfRRXQTPUSvWJ+Manl2+5JWsTaineggOokuopvosUo1Pb1jVjPRQrSKtRHtRAfRSXRZoBqe3LWi" +
            "kWgimokWolWsjWgnOkyour/v2VRPNBCNRBPRTLQQrWJtRlSN3QO5WrE6op5oIBqJJqKZaLF7oCrtHr5RRVQTNUQtUSdWTzQQ" +
            "jWKq/PGjCxVEJVFFVBM1RC1RJ1YvoEr/emyqTKycqCAqiSqimqghai1TxY/sLCkhSokysXKigqgkqohqc1Thn0+sKyKKiRKi" +
            "lCgTKycqiMp3qfyHzyQKiEKiiCgmSohSokys/C2V84d9LpEnlk8UEIVEEVFMlBAq64HjuWwih8gl8sTyiQKikCiSURn3nY1l" +
            "EllENpFD5BJ5YvlEgS0q7b7BVDqRQWQSWUQ2kUPkEnkWqJR7blakEmli6UQGkUlkEdlEjgmV9LuHTclECpFKpImlExlEJpFl" +
            "RCXc9RJKJJKIZCKFSCXSxNKJjDMq9jfvN+KIeLEEIpFIIpKJFCLVTEXf8b0QQ8QScUS8WAKRSCQRyQIq8lf/S6KIaCKGiCXi" +
            "iHixBCLRKhV+O9CsCCKSiCKiiRgilogj4s1RobeDrQsjwsUiiEgiiogmYojYd6ngX0IlQohQIowIF4sgIokoIvotFXgrXC6I" +
            "CCZCiFAijAgXiyAib4Urv58jz/mLBRCBRBARTIQQoUSYjPL5KdqYL+FH+IsFEIFEEBFMhNiivG7GmvImfAhfwo/wFwsgAokg" +
            "y5THj3GWeBJehDfhQ/gSfoS/WIA5yu1Ggk3uYh6EJ+FFeBM+hC/hZ0QZricJuRJuhLuYB+FJeBHehM8Z5XQ9xZlwIQyEK+FG" +
            "uBMeYp6EcriWdsFRzIlwJlwIA+FKuBHuAur5DxmX2BMOhKOYE+FMuBAGwtUq9fRqllnPiOeEPeFAOIo5Ec6EiwXqvQ/e1/4F" +
            "OlpH62hNR+toHa0LdLSO1nS0jtbRekFH62hNR+toHa0XdLSO1nS0jtbRmo7+//gHeCggAUg2kXEAAAAASUVORK5CYII="
}
