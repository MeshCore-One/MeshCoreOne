package one.meshcore.testing.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import one.meshcore.backup.BlockedChannelSenderDto
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessageRepeatDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.ReactionDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.backup.RoomPostAuthor
import one.meshcore.backup.SavedTracePathDto
import one.meshcore.connection.RadioEndpoint
import one.meshcore.model.BroadcastDeliveryStatus
import one.meshcore.model.DmDeliveryStatus
import one.meshcore.model.FloodScope
import one.meshcore.model.MessageStatus
import one.meshcore.model.RoomMessageStatus
import one.meshcore.model.Uuid
import one.meshcore.trace.TraceHashWidth
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.Deflater
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

const val BACKUP_FORMAT_LEGACY_VERSION: Int = 1
const val BACKUP_FORMAT_CURRENT_VERSION: Int = 3

val backupJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

@OptIn(ExperimentalEncodingApi::class)
private fun encodeValue(value: Any?): JsonElement? = when (value) {
    null -> null
    is JsonElement -> value
    is ByteArray -> JsonPrimitive(Base64.encode(value))
    is Uuid -> JsonPrimitive(value.value)
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is List<*> -> JsonArray(value.mapNotNull(::encodeValue))
    else -> error("Unsupported backup fixture value: ${value::class.simpleName}")
}

fun backupJsonObject(vararg entries: Pair<String, Any?>): JsonObject = buildJsonObject {
    for ((k, v) in entries) encodeValue(v)?.let { put(k, it) }
}

private fun RadioEndpoint.toJson(): JsonObject = when (this) {
    is RadioEndpoint.Wifi -> backupJsonObject(
        "wifi" to backupJsonObject("host" to host, "port" to port, "displayName" to displayName),
    )
    is RadioEndpoint.Ble -> backupJsonObject(
        "bluetooth" to backupJsonObject(
            "address" to backupJsonObject("bleMac" to mac.formatted),
            "displayName" to displayName,
        ),
    )
    is RadioEndpoint.CoreBluetooth -> backupJsonObject(
        "bluetooth" to backupJsonObject(
            "address" to backupJsonObject("coreBluetoothUuid" to peripheralUuid),
            "displayName" to displayName,
        ),
    )
}

private fun DeviceDto.toJson(): JsonObject = backupJsonObject(
    "radioID" to radioID, "publicKey" to publicKey, "nodeName" to nodeName,
    "firmwareVersion" to firmwareVersion, "firmwareVersionString" to firmwareVersionString,
    "manufacturerName" to manufacturerName, "buildDate" to buildDate, "maxContacts" to maxContacts,
    "maxChannels" to maxChannels, "frequency" to frequency, "bandwidth" to bandwidth,
    "spreadingFactor" to spreadingFactor, "codingRate" to codingRate, "txPower" to txPower,
    "maxTxPower" to maxTxPower, "latitude" to latitude, "longitude" to longitude, "blePin" to blePin,
    "clientRepeat" to clientRepeat, "pathHashMode" to pathHashMode, "manualAddContacts" to manualAddContacts,
    "autoAddConfig" to autoAddConfig, "autoAddMaxHops" to autoAddMaxHops, "multiAcks" to multiAcks,
    "telemetryModeBase" to telemetryModeBase, "telemetryModeLoc" to telemetryModeLoc,
    "telemetryModeEnv" to telemetryModeEnv, "advertLocationPolicy" to advertLocationPolicy,
    "lastConnected" to lastConnected, "lastContactSync" to lastContactSync,
    "pairingState" to pairingState.wireName,
    "endpoints" to endpoints.map { it.toJson() }, "knownRegions" to knownRegions,
    "defaultFloodScopeName" to defaultFloodScopeName, "preRepeatFrequency" to preRepeatFrequency,
    "preRepeatBandwidth" to preRepeatBandwidth, "preRepeatSpreadingFactor" to preRepeatSpreadingFactor,
    "preRepeatCodingRate" to preRepeatCodingRate, "ocvPreset" to ocvPreset,
    "customOCVArrayString" to customOCVArrayString, "appliedRadioPresetID" to appliedRadioPresetID,
)

private fun DmDeliveryStatus.toBackupWireName(): String = when (this) {
    DmDeliveryStatus.PENDING -> "pending"
    DmDeliveryStatus.SENT -> "sent"
    DmDeliveryStatus.DELIVERED -> "delivered"
    DmDeliveryStatus.FAILED -> "failed"
}

private fun BroadcastDeliveryStatus.toBackupWireName(): String = when (this) {
    BroadcastDeliveryStatus.PENDING -> "pending"
    BroadcastDeliveryStatus.SENT -> "sent"
    BroadcastDeliveryStatus.FAILED -> "failed"
}

private fun MessageStatus.toBackupJson(): JsonElement = when (this) {
    MessageStatus.Received -> JsonPrimitive("received")
    is MessageStatus.DmOutgoing -> buildJsonObject { put("dmOutgoing", delivery.toBackupWireName()) }
    is MessageStatus.ChannelOutgoing -> buildJsonObject { put("channelOutgoing", delivery.toBackupWireName()) }
}

private fun RoomMessageStatus.toBackupJson(): JsonElement = when (this) {
    RoomMessageStatus.Received -> JsonPrimitive("received")
    is RoomMessageStatus.Outgoing -> buildJsonObject { put("outgoing", delivery.toBackupWireName()) }
}

fun ContactDto.toBackupJsonObject(): JsonObject = backupJsonObject(
    "id" to id, "radioID" to radioID, "publicKey" to publicKey, "name" to name,
    "typeRawValue" to typeRawValue, "flags" to flags, "outPathLength" to outPathLength, "outPath" to outPath,
    "lastAdvertTimestamp" to lastAdvertTimestamp, "latitude" to latitude, "longitude" to longitude,
    "lastModified" to lastModified, "lastHeardTimestamp" to lastHeardTimestamp, "isBlocked" to isBlocked,
    "isMuted" to isMuted, "isFavorite" to isFavorite, "isPinned" to isPinned, "unreadCount" to unreadCount,
    "unreadMentionCount" to unreadMentionCount, "lastReadWatermark" to lastReadWatermark,
    "hasUnreadReminder" to hasUnreadReminder, "nickname" to nickname, "lastMessageDate" to lastMessageDate,
    "ocvPreset" to ocvPreset, "customOCVArrayString" to customOCVArrayString,
    "avatarImageData" to avatarImageData, "isMyNode" to isMyNode,
    "myNodeFirmwareVersion" to myNodeFirmwareVersion,
)

private fun FloodScope.toBackupJson(): JsonElement = buildJsonObject {
    when (this@toBackupJson) {
        FloodScope.Inherit -> put("mode", "inherit")
        FloodScope.Unscoped -> put("mode", "unscoped")
        is FloodScope.Named -> {
            put("mode", "named")
            put("name", name)
        }
    }
}

private fun TraceHashWidth.toBackupWireName(): String = when (this) {
    TraceHashWidth.ONE_BYTE -> "oneByte"
    TraceHashWidth.TWO_BYTE -> "twoByte"
    TraceHashWidth.FOUR_BYTE -> "fourByte"
    TraceHashWidth.EIGHT_BYTE -> "eightByte"
}

private fun ChannelDto.toJson(version: Int): JsonObject = if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
    backupJsonObject(
        "id" to id, "radioID" to radioID, "kind" to kind.wireName, "name" to name, "secret" to secret,
        "isEnabled" to isEnabled, "unreadCount" to unreadCount, "unreadMentionCount" to unreadMentionCount,
        "lastReadWatermark" to lastReadWatermark, "hasUnreadReminder" to hasUnreadReminder,
        "notificationLevel" to notificationLevel.raw, "isPinned" to isPinned,
        "floodScope" to resolvedFloodScope.toBackupJson(),
        "lastMessageDate" to lastMessageDate,
    )
} else {
    backupJsonObject(
        "id" to id, "radioID" to radioID, "kind" to kind.wireName, "name" to name, "secret" to secret,
        "isEnabled" to isEnabled, "unreadCount" to unreadCount, "unreadMentionCount" to unreadMentionCount,
        "lastReadWatermark" to lastReadWatermark, "hasUnreadReminder" to hasUnreadReminder,
        "notificationLevel" to notificationLevel.raw, "isPinned" to isPinned,
        "floodScopeModeRawValue" to floodScopeModeRawValue, "regionScope" to regionScope,
        "lastMessageDate" to lastMessageDate,
    )
}

private fun MessageDto.toJson(): JsonObject = backupJsonObject(
    "id" to id, "radioID" to radioID, "text" to text, "timestamp" to timestamp, "createdAt" to createdAt,
    "direction" to direction.raw, "status" to status.toBackupJson(), "textType" to textType.raw,
    "pathLength" to pathLength, "heardRepeats" to heardRepeats, "sendCount" to sendCount,
    "retryAttempt" to retryAttempt, "maxRetryAttempts" to maxRetryAttempts,
    "linkPreviewFetched" to linkPreviewFetched, "containsSelfMention" to containsSelfMention,
    "mentionSeen" to mentionSeen, "failureSeen" to failureSeen, "timestampCorrected" to timestampCorrected,
    "contactID" to contactID, "channelID" to channelID, "sortDate" to sortDateRaw,
    "ackCode" to ackCode, "snr" to snr, "pathNodes" to pathNodes, "senderKeyPrefix" to senderKeyPrefix,
    "senderNodeName" to senderNodeName, "replyToID" to replyToID, "roundTripTime" to roundTripTime,
    "deduplicationKey" to deduplicationKey, "linkPreviewURL" to linkPreviewURL,
    "linkPreviewTitle" to linkPreviewTitle, "linkPreviewImageData" to linkPreviewImageData,
    "linkPreviewIconData" to linkPreviewIconData, "senderTimestamp" to senderTimestamp,
    "reactionSummary" to reactionSummary, "routeType" to routeType?.raw, "regionScope" to regionScope,
    "regionScopeMatches" to regionScopeMatches, "rssi" to rssi,
)

private fun MessageRepeatDto.toJson(): JsonObject = backupJsonObject(
    "id" to id,
    "messageID" to messageID,
    "receivedAt" to receivedAt,
    "pathNodes" to pathNodes,
    "pathLength" to pathLength,
    "snr" to snr,
    "rssi" to rssi,
    "rxLogEntryID" to rxLogEntryID,
)

private fun ReactionDto.toJson(): JsonObject = backupJsonObject(
    "id" to id, "messageID" to messageID, "emoji" to emoji, "senderName" to senderName,
    "messageHash" to messageHash, "rawText" to rawText, "receivedAt" to receivedAt, "radioID" to radioID,
    "contactID" to contactID,
)

private fun RoomPostAuthor.toBackupJson(): JsonElement = when (this) {
    RoomPostAuthor.SelfLocal -> JsonPrimitive("selfLocal")
    is RoomPostAuthor.Remote -> buildJsonObject {
        put("remote", backupJsonObject("prefix" to prefix))
    }
}

private fun RoomMessageDto.toJson(version: Int): JsonObject = if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
    backupJsonObject(
        "id" to id, "roomMembershipID" to roomMembershipID, "author" to author.toBackupJson(), "text" to text,
        "timestamp" to timestamp, "createdAt" to createdAt,
        "deduplicationKey" to deduplicationKey, "status" to status.toBackupJson(),
        "retryAttempt" to retryAttempt, "maxRetryAttempts" to maxRetryAttempts, "failureSeen" to failureSeen,
        "authorName" to if (author.isFromSelf) null else authorName, "ackCode" to ackCode,
        "roundTripTime" to roundTripTime,
    )
} else {
    backupJsonObject(
        "id" to id, "sessionID" to roomMembershipID,
        "authorKeyPrefix" to (author.remotePrefix ?: ByteArray(0)), "text" to text,
        "timestamp" to timestamp, "createdAt" to createdAt, "isFromSelf" to isFromSelf,
        "deduplicationKey" to deduplicationKey, "status" to status.toBackupJson(),
        "retryAttempt" to retryAttempt, "maxRetryAttempts" to maxRetryAttempts, "failureSeen" to failureSeen,
        "authorName" to authorName, "ackCode" to ackCode, "roundTripTime" to roundTripTime,
    )
}

private fun RoomMembershipDto.toJson(): JsonObject = backupJsonObject(
    "id" to id, "radioID" to radioID, "publicKey" to publicKey, "name" to name,
    "latitude" to latitude, "longitude" to longitude,
    "permissionLevel" to permissionLevel.raw, "unreadCount" to unreadCount,
    "notificationLevel" to notificationLevel.raw, "isPinned" to isPinned,
    "lastConnectedDate" to lastConnectedDate, "lastMessageDate" to lastMessageDate,
)

private fun RemoteAdminTargetDto.toJson(): JsonObject = backupJsonObject(
    "id" to id, "radioID" to radioID, "publicKey" to publicKey, "name" to name, "role" to role.raw,
    "latitude" to latitude, "longitude" to longitude,
    "permissionLevel" to permissionLevel.raw, "lastConnectedDate" to lastConnectedDate,
)

private fun SavedTracePathDto.toJson(version: Int): JsonObject {
    val encodedRuns = runs.map {
        backupJsonObject(
            "id" to it.id,
            "date" to it.date,
            "success" to it.success,
            "roundTripMs" to it.roundTripMs,
            "hopsSNR" to it.hopsSNR,
            "endSNR" to it.endSnr,
        )
    }
    return if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
        val width = traceHashWidth ?: TraceHashWidth.ONE_BYTE
        backupJsonObject(
            "id" to id,
            "radioID" to radioID,
            "name" to name,
            "pathBytes" to pathBytes,
            "hashWidth" to width.toBackupWireName(),
            "isAutoReturn" to isAutoReturn,
            "createdDate" to createdDate,
            "runs" to encodedRuns,
        )
    } else {
        backupJsonObject(
            "id" to id,
            "radioID" to radioID,
            "name" to name,
            "pathBytes" to pathBytes,
            "hashSize" to hashSize,
            "createdDate" to createdDate,
            "runs" to encodedRuns,
        )
    }
}

private fun BlockedChannelSenderDto.toJson(): JsonObject =
    backupJsonObject("id" to id, "name" to name, "radioID" to radioID, "dateBlocked" to dateBlocked)

private fun NodeStatusSnapshotDto.toJson(version: Int): JsonObject = backupJsonObject(
    "id" to id, "timestamp" to timestamp, "nodePublicKey" to nodePublicKey,
    "batteryMillivolts" to batteryMillivolts, "lastSNR" to lastSNR, "lastRSSI" to lastRSSI,
    "noiseFloor" to noiseFloor, "uptimeSeconds" to uptimeSeconds, "rxAirtimeSeconds" to rxAirtimeSeconds,
    "packetsSent" to packetsSent, "packetsReceived" to packetsReceived, "receiveErrors" to receiveErrors,
    "sentDirect" to sentDirect, "sentFlood" to sentFlood, "receivedDirect" to receivedDirect,
    "receivedFlood" to receivedFlood, "directDuplicates" to directDuplicates,
    "floodDuplicates" to floodDuplicates, "postedCount" to postedCount, "postPushCount" to postPushCount,
    "neighborSnapshots" to neighborSnapshots?.map {
        backupJsonObject("publicKeyPrefix" to it.publicKeyPrefix, "snr" to it.snr, "secondsAgo" to it.secondsAgo)
    },
    "telemetryEntries" to telemetryEntries?.map { entry ->
        if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
            backupJsonObject(
                "channel" to entry.channel,
                "sensorType" to entry.sensorType.jsonWireName,
                "isMcuTemperature" to entry.isMcuTemperature,
                "value" to entry.value,
            )
        } else {
            backupJsonObject("channel" to entry.channel, "type" to entry.type, "value" to entry.value)
        }
    },
    "latitude" to latitude, "longitude" to longitude, "altitude" to altitude, "selfRadioID" to selfRadioID,
    "sampleKind" to if (version >= BACKUP_FORMAT_CURRENT_VERSION) sampleKind.wireName else null,
)

data class DiscoveredNodeFixture(
    val id: Uuid,
    val radioID: Uuid,
    val publicKey: ByteArray,
    val name: String,
    val typeRawValue: Int,
    val lastHeard: Double,
    val lastAdvertTimestamp: Long,
    val latitude: Double,
    val longitude: Double,
    val outPathLength: Int,
    val outPath: ByteArray,
    val inboundHopCount: Int? = null,
    val inboundHopAdvertTimestamp: Long? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DiscoveredNodeFixture) return false
        if (id != other.id || radioID != other.radioID || !publicKey.contentEquals(other.publicKey)) return false
        if (name != other.name || typeRawValue != other.typeRawValue) return false
        if (lastHeard != other.lastHeard || lastAdvertTimestamp != other.lastAdvertTimestamp) return false
        if (latitude != other.latitude || longitude != other.longitude) return false
        if (outPathLength != other.outPathLength || !outPath.contentEquals(other.outPath)) return false
        return inboundHopCount == other.inboundHopCount && inboundHopAdvertTimestamp == other.inboundHopAdvertTimestamp
    }

    override fun hashCode(): Int {
        var r = id.hashCode()
        r = 31 * r + radioID.hashCode()
        r = 31 * r + publicKey.contentHashCode()
        r = 31 * r + name.hashCode()
        r = 31 * r + typeRawValue
        r = 31 * r + lastHeard.hashCode()
        r = 31 * r + lastAdvertTimestamp.hashCode()
        r = 31 * r + latitude.hashCode()
        r = 31 * r + longitude.hashCode()
        r = 31 * r + outPathLength
        r = 31 * r + outPath.contentHashCode()
        r = 31 * r + (inboundHopCount ?: 0)
        return 31 * r + (inboundHopAdvertTimestamp?.hashCode() ?: 0)
    }
}

private fun DiscoveredNodeFixture.toJson(): JsonObject = backupJsonObject(
    "id" to id, "radioID" to radioID, "publicKey" to publicKey, "name" to name,
    "typeRawValue" to typeRawValue, "lastHeard" to lastHeard, "lastAdvertTimestamp" to lastAdvertTimestamp,
    "latitude" to latitude, "longitude" to longitude, "outPathLength" to outPathLength, "outPath" to outPath,
    "inboundHopCount" to inboundHopCount, "inboundHopAdvertTimestamp" to inboundHopAdvertTimestamp,
)

@Suppress("LongParameterList")
fun buildBackupFixtureJson(
    appVersion: String = "1.0.0",
    appBuild: String = "1",
    exportDate: Double = 1_700_000_000.0,
    devices: List<DeviceDto> = emptyList(),
    contacts: List<ContactDto> = emptyList(),
    channels: List<ChannelDto> = emptyList(),
    messages: List<MessageDto> = emptyList(),
    messageRepeats: List<MessageRepeatDto> = emptyList(),
    reactions: List<ReactionDto> = emptyList(),
    roomMessages: List<RoomMessageDto> = emptyList(),
    savedTracePaths: List<SavedTracePathDto> = emptyList(),
    blockedChannelSenders: List<BlockedChannelSenderDto> = emptyList(),
    nodeStatusSnapshots: List<NodeStatusSnapshotDto> = emptyList(),
    discoveredNodes: List<DiscoveredNodeFixture> = emptyList(),
    userDefaults: JsonObject? = null,
    version: Int = BACKUP_FORMAT_CURRENT_VERSION,
    roomMemberships: List<RoomMembershipDto> = emptyList(),
    remoteAdminTargets: List<RemoteAdminTargetDto> = emptyList(),
): String {
    val manifest = if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
        backupJsonObject(
            "deviceCount" to devices.size, "contactCount" to contacts.size, "channelCount" to channels.size,
            "messageCount" to messages.size, "messageRepeatCount" to messageRepeats.size,
            "reactionCount" to reactions.size, "roomMessageCount" to roomMessages.size,
            "roomMembershipCount" to roomMemberships.size,
            "remoteAdminTargetCount" to remoteAdminTargets.size,
            "savedTracePathCount" to savedTracePaths.size,
            "blockedChannelSenderCount" to blockedChannelSenders.size,
            "nodeStatusSnapshotCount" to nodeStatusSnapshots.size, "discoveredNodeCount" to discoveredNodes.size,
        )
    } else {
        backupJsonObject(
            "deviceCount" to devices.size, "contactCount" to contacts.size, "channelCount" to channels.size,
            "messageCount" to messages.size, "messageRepeatCount" to messageRepeats.size,
            "reactionCount" to reactions.size, "roomMessageCount" to roomMessages.size,
            "remoteNodeSessionCount" to 0, "savedTracePathCount" to savedTracePaths.size,
            "blockedChannelSenderCount" to blockedChannelSenders.size,
            "nodeStatusSnapshotCount" to nodeStatusSnapshots.size, "discoveredNodeCount" to discoveredNodes.size,
        )
    }
    val rootEntries = buildList<Pair<String, Any?>> {
        add("version" to version)
        add("exportDate" to exportDate)
        add("appVersion" to appVersion)
        add("appBuild" to appBuild)
        add("manifest" to manifest)
        add("devices" to devices.map { it.toJson() })
        add("contacts" to contacts.map { it.toBackupJsonObject() })
        add("channels" to channels.map { it.toJson(version) })
        add("messages" to messages.map { it.toJson() })
        add("messageRepeats" to messageRepeats.map { it.toJson() })
        add("reactions" to reactions.map { it.toJson() })
        add("roomMessages" to roomMessages.map { it.toJson(version) })
        if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
            add("roomMemberships" to roomMemberships.map { it.toJson() })
            add("remoteAdminTargets" to remoteAdminTargets.map { it.toJson() })
        } else {
            add("remoteNodeSessions" to emptyList<JsonObject>())
        }
        add("savedTracePaths" to savedTracePaths.map { it.toJson(version) })
        add("blockedChannelSenders" to blockedChannelSenders.map { it.toJson() })
        add("nodeStatusSnapshots" to nodeStatusSnapshots.map { it.toJson(version) })
        add("discoveredNodes" to discoveredNodes.map { it.toJson() })
        add("userDefaults" to userDefaults)
    }
    return backupJsonObject(*rootEntries.toTypedArray()).toString()
}

fun File.writeCompressedBackupJson(json: String) {
    writeBytes(deflateRawForTest(json.encodeToByteArray()))
}

@Suppress("LongParameterList")
fun File.writeCompressedBackupFixture(
    appVersion: String = "1.0.0",
    appBuild: String = "1",
    exportDate: Double = 1_700_000_000.0,
    devices: List<DeviceDto> = emptyList(),
    contacts: List<ContactDto> = emptyList(),
    channels: List<ChannelDto> = emptyList(),
    messages: List<MessageDto> = emptyList(),
    messageRepeats: List<MessageRepeatDto> = emptyList(),
    reactions: List<ReactionDto> = emptyList(),
    roomMessages: List<RoomMessageDto> = emptyList(),
    savedTracePaths: List<SavedTracePathDto> = emptyList(),
    blockedChannelSenders: List<BlockedChannelSenderDto> = emptyList(),
    nodeStatusSnapshots: List<NodeStatusSnapshotDto> = emptyList(),
    discoveredNodes: List<DiscoveredNodeFixture> = emptyList(),
    userDefaults: JsonObject? = null,
    version: Int = BACKUP_FORMAT_CURRENT_VERSION,
    roomMemberships: List<RoomMembershipDto> = emptyList(),
    remoteAdminTargets: List<RemoteAdminTargetDto> = emptyList(),
) = writeCompressedBackupJson(
    buildBackupFixtureJson(
        appVersion, appBuild, exportDate, devices, contacts, channels, messages, messageRepeats, reactions,
        roomMessages, savedTracePaths, blockedChannelSenders, nodeStatusSnapshots,
        discoveredNodes, userDefaults, version, roomMemberships, remoteAdminTargets,
    ),
)

fun deflateRawForTest(bytes: ByteArray): ByteArray {
    val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
    return try {
        deflater.setInput(bytes)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) out.write(buf, 0, n)
        }
        out.toByteArray()
    } finally {
        deflater.end()
    }
}

fun inflateRawForTest(bytes: ByteArray): ByteArray =
    InflaterInputStream(bytes.inputStream(), Inflater(true)).use { it.readBytes() }

fun decodeCompressedBackupJsonForTest(bytes: ByteArray): JsonObject =
    backupJson.parseToJsonElement(inflateRawForTest(bytes).decodeToString()).jsonObject
