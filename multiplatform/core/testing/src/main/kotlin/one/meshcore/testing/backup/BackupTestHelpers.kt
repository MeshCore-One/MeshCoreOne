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
import one.meshcore.backup.MessagePayloadKind
import one.meshcore.backup.MessageRepeatDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.ReactionDto
import one.meshcore.backup.ReactionStatus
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
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.roundToLong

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

private fun epochMs(seconds: Double): Long = (seconds * 1_000.0).roundToLong()

private fun optEpochMs(seconds: Double?): Long? = seconds?.let(::epochMs)

private fun sha256Bytes(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

private fun MessagePayloadKind.toBackupWireName(): String = when (this) {
    MessagePayloadKind.TEXT -> "text"
    MessagePayloadKind.MCO_IMAGE -> "mcoImage"
    MessagePayloadKind.MESH_SEQ -> "meshSeq"
}

private fun ReactionStatus.toBackupWireName(): String = when (this) {
    ReactionStatus.INCOMING -> "incoming"
    ReactionStatus.OUTGOING_PENDING -> "outgoingPending"
    ReactionStatus.OUTGOING_SENT -> "outgoingSent"
    ReactionStatus.OUTGOING_DELIVERED -> "outgoingDelivered"
    ReactionStatus.OUTGOING_FAILED -> "outgoingFailed"
}

private fun RadioEndpoint.toV1V2Json(): JsonObject? = when (this) {
    is RadioEndpoint.Wifi -> backupJsonObject(
        "wifi" to backupJsonObject("host" to host, "port" to port, "displayName" to displayName),
    )
    is RadioEndpoint.CoreBluetooth -> backupJsonObject(
        "bluetooth" to backupJsonObject(
            "peripheralUUID" to peripheralUuid,
            "displayName" to displayName,
        ),
    )
    is RadioEndpoint.Ble -> null
}

private fun DeviceDto.toJson(version: Int): JsonObject = if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
    backupJsonObject(
        "buildDate" to buildDate,
        "configUpdatedAtMs" to 0L,
        "customOCVArrayString" to customOCVArrayString,
        "defaultFloodScopeName" to defaultFloodScopeName,
        "firmwareVersion" to firmwareVersion,
        "firmwareVersionString" to firmwareVersionString,
        "knownRegions" to knownRegions,
        "lastConnectedMs" to epochMs(lastConnected),
        "lastContactSyncSecs" to lastContactSync,
        "manufacturerName" to manufacturerName,
        "maxChannels" to maxChannels,
        "maxContacts" to maxContacts,
        "nodeName" to nodeName,
        "ocvPreset" to ocvPreset,
        "publicKey" to publicKey,
        "radioID" to radioID,
        "userUpdatedAtMs" to 0L,
    )
} else {
    backupJsonObject(
        "id" to radioID, "isActive" to false,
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
        "connectionMethods" to endpoints.mapNotNull { it.toV1V2Json() }, "knownRegions" to knownRegions,
        "defaultFloodScopeName" to defaultFloodScopeName, "preRepeatFrequency" to preRepeatFrequency,
        "preRepeatBandwidth" to preRepeatBandwidth, "preRepeatSpreadingFactor" to preRepeatSpreadingFactor,
        "preRepeatCodingRate" to preRepeatCodingRate, "ocvPreset" to ocvPreset,
        "customOCVArrayString" to customOCVArrayString, "appliedRadioPresetID" to appliedRadioPresetID,
    )
}

private fun DeviceDto.toWifiEndpointsV3(): List<JsonObject> = endpoints.mapIndexedNotNull { idx, endpoint ->
    val wifi = endpoint as? RadioEndpoint.Wifi ?: return@mapIndexedNotNull null
    backupJsonObject(
        "displayName" to wifi.displayName,
        "host" to wifi.host,
        "hostNorm" to wifi.host.trim().lowercase(),
        "port" to wifi.port,
        "radioID" to radioID,
        "sortOrder" to idx.toLong(),
        "updatedAtMs" to epochMs(lastConnected),
    )
}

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

fun ContactDto.toBackupJsonObject(version: Int = BACKUP_FORMAT_CURRENT_VERSION): JsonObject =
    if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
        val wireFlags = if (isFavorite) (flags or 0x01) else (flags and 0x01.inv())
        backupJsonObject(
            "avatarImageData" to avatarImageData,
            "customOCVArrayString" to customOCVArrayString,
            "flags" to wireFlags,
            "hasUnreadReminder" to hasUnreadReminder,
            "id" to id,
            "isBlocked" to isBlocked,
            "isMuted" to isMuted,
            "isMyNode" to isMyNode,
            "isPinned" to isPinned,
            "lastAdvertTimestamp" to lastAdvertTimestamp,
            "lastHeardTimestamp" to lastHeardTimestamp,
            "lastMessageDateMs" to optEpochMs(lastMessageDate),
            "latitude" to latitude,
            "longitude" to longitude,
            "myNodeFirmwareVersion" to myNodeFirmwareVersion,
            "name" to name,
            "nickname" to nickname,
            "ocvPreset" to ocvPreset,
            "outPath" to outPath,
            "outPathLength" to outPathLength,
            "publicKey" to publicKey,
            "radioID" to radioID,
            "rfLastModifiedSecs" to lastModified,
            "typeRawValue" to typeRawValue,
            "unreadCount" to unreadCount,
            "unreadMentionCount" to unreadMentionCount,
            "userUpdatedAtMs" to 0L,
        )
    } else {
        backupJsonObject(
            "id" to id, "radioID" to radioID, "publicKey" to publicKey, "name" to name,
            "typeRawValue" to typeRawValue, "flags" to flags, "outPathLength" to outPathLength, "outPath" to outPath,
            "lastAdvertTimestamp" to lastAdvertTimestamp, "latitude" to latitude, "longitude" to longitude,
            "lastModified" to lastModified, "lastHeardTimestamp" to lastHeardTimestamp, "isBlocked" to isBlocked,
            "isMuted" to isMuted, "isFavorite" to isFavorite, "isPinned" to isPinned, "unreadCount" to unreadCount,
            "unreadMentionCount" to unreadMentionCount,
            "nickname" to nickname, "lastMessageDate" to lastMessageDate,
            "ocvPreset" to ocvPreset, "customOCVArrayString" to customOCVArrayString,
            "avatarImageData" to avatarImageData, "isMyNode" to isMyNode,
            "myNodeFirmwareVersion" to myNodeFirmwareVersion,
        )
    }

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
        "floodScope" to resolvedFloodScope.toBackupJson(),
        "hasUnreadReminder" to hasUnreadReminder,
        "id" to id,
        "isPinned" to isPinned,
        "kind" to kind.wireName,
        "lastMessageDateMs" to optEpochMs(lastMessageDate),
        "name" to name,
        "notificationLevel" to notificationLevel.raw,
        "radioID" to radioID,
        "secret" to secret,
        "unreadCount" to unreadCount,
        "unreadMentionCount" to unreadMentionCount,
        "userUpdatedAtMs" to 0L,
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

private fun ChannelDto.toChannelSlotV3(): JsonObject? = slotIndex?.let { slot ->
    backupJsonObject(
        "channelID" to id,
        "radioID" to radioID,
        "slotIndex" to slot,
        "updatedAtMs" to 0L,
    )
}

private fun MessageDto.toJson(version: Int, mediaSha256: ByteArray?): JsonObject =
    if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
        val wireDedup = deduplicationKey?.takeIf { it.isNotEmpty() } ?: "seed:${id.value}"
        backupJsonObject(
            "ackCode" to ackCode,
            "channelID" to channelID,
            "contactID" to contactID,
            "containsSelfMention" to containsSelfMention,
            "createdAtMs" to epochMs(createdAt),
            "deduplicationKey" to wireDedup,
            "direction" to direction.raw,
            "failureSeen" to failureSeen,
            "hasWireSendTime" to hasWireSendTime,
            "heardRepeats" to heardRepeats,
            "id" to id,
            "linkPreviewTitle" to linkPreviewTitle,
            "linkPreviewURL" to linkPreviewURL,
            "maxRetryAttempts" to maxRetryAttempts,
            "mediaSha256" to mediaSha256,
            "mentionSeen" to mentionSeen,
            "pathLength" to pathLength,
            "pathNodes" to pathNodes,
            "payloadKind" to payloadKind.toBackupWireName(),
            "radioID" to radioID,
            "reactionSummary" to reactionSummary,
            "regionScope" to regionScope,
            "regionScopeMatches" to regionScopeMatches,
            "replyToID" to replyToID,
            "retryAttempt" to retryAttempt,
            "roundTripTime" to roundTripTime,
            "routeType" to routeType?.raw,
            "rssi" to rssi,
            "sendCount" to sendCount,
            "senderKeyPrefix" to senderKeyPrefix,
            "senderNodeName" to senderNodeName,
            "senderTimestamp" to senderTimestamp,
            "snr" to snr,
            "sortDateMs" to epochMs(sortDate),
            "status" to status.toBackupJson(),
            "text" to text,
            "textType" to textType.raw,
            "timestamp" to timestamp,
            "timestampCorrected" to timestampCorrected,
            "updatedAtMs" to 0L,
        )
    } else {
        backupJsonObject(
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
    }

private fun MessageRepeatDto.toJson(version: Int): JsonObject = if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
    backupJsonObject(
        "id" to id,
        "messageID" to messageID,
        "pathLength" to pathLength,
        "pathNodes" to pathNodes,
        "receivedAtMs" to epochMs(receivedAt),
        "rssi" to rssi,
        "rxLogEntryID" to rxLogEntryID,
        "snr" to snr,
    )
} else {
    backupJsonObject(
        "id" to id,
        "messageID" to messageID,
        "receivedAt" to receivedAt,
        "pathNodes" to pathNodes,
        "pathLength" to pathLength,
        "snr" to snr,
        "rssi" to rssi,
        "rxLogEntryID" to rxLogEntryID,
    )
}

private fun ReactionDto.toJson(version: Int): JsonObject = if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
    backupJsonObject(
        "contactID" to contactID,
        "emoji" to emoji,
        "failureSeen" to failureSeen,
        "id" to id,
        "messageHash" to messageHash,
        "messageID" to messageID,
        "radioID" to radioID,
        "rawText" to rawText,
        "receivedAtMs" to epochMs(receivedAt),
        "senderName" to senderName,
        "status" to status.toBackupWireName(),
        "updatedAtMs" to 0L,
    )
} else {
    backupJsonObject(
        "id" to id, "messageID" to messageID, "emoji" to emoji, "senderName" to senderName,
        "messageHash" to messageHash, "rawText" to rawText, "receivedAt" to receivedAt, "radioID" to radioID,
        "contactID" to contactID,
    )
}

private fun RoomPostAuthor.toBackupJson(): JsonElement = when (this) {
    RoomPostAuthor.SelfLocal -> JsonPrimitive("selfLocal")
    is RoomPostAuthor.Remote -> buildJsonObject {
        put("remote", backupJsonObject("prefix" to prefix))
    }
}

private fun RoomMessageDto.toJson(version: Int): JsonObject = if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
    val wireDedup = deduplicationKey.ifEmpty { "seed:${id.value}" }
    backupJsonObject(
        "ackCode" to ackCode,
        "author" to author.toBackupJson(),
        "authorName" to if (author.isFromSelf) null else authorName,
        "createdAtMs" to epochMs(createdAt),
        "deduplicationKey" to wireDedup,
        "failureSeen" to failureSeen,
        "id" to id,
        "maxRetryAttempts" to maxRetryAttempts,
        "retryAttempt" to retryAttempt,
        "roomMembershipID" to roomMembershipID,
        "roundTripTime" to roundTripTime,
        "status" to status.toBackupJson(),
        "text" to text,
        "timestamp" to timestamp,
        "updatedAtMs" to 0L,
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
    "hasUnreadReminder" to hasUnreadReminder,
    "id" to id,
    "isPinned" to isPinned,
    "lastConnectedMs" to optEpochMs(lastConnectedDate),
    "lastMessageDateMs" to optEpochMs(lastMessageDate),
    "lastSyncTimestampSecs" to lastSyncTimestamp,
    "latitude" to latitude,
    "longitude" to longitude,
    "name" to name,
    "notificationLevel" to notificationLevel.raw,
    "permissionLevel" to permissionLevel.raw,
    "publicKey" to publicKey,
    "radioID" to radioID,
    "unreadCount" to unreadCount,
    "userUpdatedAtMs" to 0L,
)

private fun RemoteAdminTargetDto.toJson(): JsonObject = backupJsonObject(
    "id" to id,
    "lastConnectedMs" to optEpochMs(lastConnectedDate),
    "latitude" to latitude,
    "longitude" to longitude,
    "name" to name,
    "permissionLevel" to permissionLevel.raw,
    "publicKey" to publicKey,
    "radioID" to radioID,
    "role" to role.raw,
    "updatedAtMs" to 0L,
)

private fun SavedTracePathDto.toJson(version: Int): JsonObject = if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
    val encodedRuns = runs.map {
        backupJsonObject(
            "endSNR" to it.endSnr,
            "hopsSNR" to it.hopsSNR,
            "id" to it.id,
            "roundTripMs" to it.roundTripMs,
            "runAtMs" to epochMs(it.date),
            "success" to it.success,
        )
    }
    val width = traceHashWidth ?: TraceHashWidth.ONE_BYTE
    backupJsonObject(
        "createdAtMs" to epochMs(createdDate),
        "hashWidth" to width.toBackupWireName(),
        "id" to id,
        "isAutoReturn" to isAutoReturn,
        "name" to name,
        "pathBytes" to pathBytes,
        "radioID" to radioID,
        "runs" to encodedRuns,
        "updatedAtMs" to 0L,
    )
} else {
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

private fun BlockedChannelSenderDto.toJson(version: Int): JsonObject = if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
    backupJsonObject(
        "blockedAtMs" to epochMs(dateBlocked),
        "id" to id,
        "name" to name,
        "radioID" to radioID,
    )
} else {
    backupJsonObject("id" to id, "name" to name, "radioID" to radioID, "dateBlocked" to dateBlocked)
}

private fun NodeStatusSnapshotDto.toJson(version: Int): JsonObject {
    val isV3 = version >= BACKUP_FORMAT_CURRENT_VERSION
    return backupJsonObject(
        "id" to id,
        (if (isV3) "timestampMs" else "timestamp") to (if (isV3) epochMs(timestamp) else timestamp),
        "nodePublicKey" to nodePublicKey,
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
            if (isV3) {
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
        "sampleKind" to if (isV3) sampleKind.wireName else null,
    )
}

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

private fun DiscoveredNodeFixture.toJson(version: Int): JsonObject = if (version >= BACKUP_FORMAT_CURRENT_VERSION) {
    backupJsonObject(
        "id" to id,
        "inboundHopAdvertTimestamp" to inboundHopAdvertTimestamp,
        "inboundHopCount" to inboundHopCount,
        "lastAdvertTimestamp" to lastAdvertTimestamp,
        "lastHeardMs" to epochMs(lastHeard),
        "latitude" to latitude,
        "longitude" to longitude,
        "name" to name,
        "outPath" to outPath,
        "outPathLength" to outPathLength,
        "publicKey" to publicKey,
        "radioID" to radioID,
        "typeRawValue" to typeRawValue,
    )
} else {
    backupJsonObject(
        "id" to id, "radioID" to radioID, "publicKey" to publicKey, "name" to name,
        "typeRawValue" to typeRawValue, "lastHeard" to lastHeard, "lastAdvertTimestamp" to lastAdvertTimestamp,
        "latitude" to latitude, "longitude" to longitude, "outPathLength" to outPathLength, "outPath" to outPath,
        "inboundHopCount" to inboundHopCount, "inboundHopAdvertTimestamp" to inboundHopAdvertTimestamp,
    )
}

@OptIn(ExperimentalEncodingApi::class)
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
    val isV3 = version >= BACKUP_FORMAT_CURRENT_VERSION
    val wifiEndpoints = if (isV3) devices.flatMap { it.toWifiEndpointsV3() } else emptyList()
    val channelSlots = if (isV3) channels.mapNotNull { it.toChannelSlotV3() } else emptyList()
    val mediaBlobsByHash = LinkedHashMap<String, JsonObject>()
    val encodedMessages = messages.map { msg ->
        val blob = msg.mediaBlob
        val hash = if (isV3 && blob != null) {
            val digest = sha256Bytes(blob)
            val hashKey = Base64.encode(digest)
            if (hashKey !in mediaBlobsByHash) {
                val mediaKind = if (msg.payloadKind == MessagePayloadKind.MESH_SEQ) "mesh_seq" else "mco_image"
                mediaBlobsByHash[hashKey] = backupJsonObject(
                    "byteLen" to blob.size.toLong(),
                    "createdAtMs" to epochMs(msg.createdAt),
                    "data" to blob,
                    "mediaKind" to mediaKind,
                    "sha256" to digest,
                )
            }
            digest
        } else {
            null
        }
        msg.toJson(version, hash)
    }
    val mediaBlobs = mediaBlobsByHash.values.toList()

    val manifest = if (isV3) {
        backupJsonObject(
            "deviceCount" to devices.size, "contactCount" to contacts.size, "channelCount" to channels.size,
            "mediaBlobCount" to mediaBlobs.size,
            "messageCount" to messages.size, "messageRepeatCount" to messageRepeats.size,
            "reactionCount" to reactions.size, "roomMessageCount" to roomMessages.size,
            "radioChannelSlotCount" to channelSlots.size, "radioKeyAliasCount" to 0,
            "radioWifiEndpointCount" to wifiEndpoints.size,
            "roomMembershipCount" to roomMemberships.size,
            "remoteAdminTargetCount" to remoteAdminTargets.size,
            "savedTracePathCount" to savedTracePaths.size,
            "blockedChannelSenderCount" to blockedChannelSenders.size,
            "nodeStatusSnapshotCount" to nodeStatusSnapshots.size, "discoveredNodeCount" to discoveredNodes.size,
            "textRuleCount" to 0, "userPreferenceCount" to 0,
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
        if (isV3) {
            add("exportDateMs" to epochMs(exportDate))
        } else {
            add("exportDate" to exportDate)
        }
        add("appVersion" to appVersion)
        add("appBuild" to appBuild)
        add("manifest" to manifest)
        add("devices" to devices.map { it.toJson(version) })
        if (isV3) {
            add("radioKeyAliases" to emptyList<JsonObject>())
            add("radioWifiEndpoints" to wifiEndpoints)
            add("radioChannelSlots" to channelSlots)
            add("mediaBlobs" to mediaBlobs)
            add("textRules" to emptyList<JsonObject>())
            add("userPreferences" to emptyList<JsonObject>())
        }
        add("contacts" to contacts.map { it.toBackupJsonObject(version) })
        add("channels" to channels.map { it.toJson(version) })
        add("messages" to encodedMessages)
        add("messageRepeats" to messageRepeats.map { it.toJson(version) })
        add("reactions" to reactions.map { it.toJson(version) })
        add("roomMessages" to roomMessages.map { it.toJson(version) })
        if (isV3) {
            add("roomMemberships" to roomMemberships.map { it.toJson() })
            add("remoteAdminTargets" to remoteAdminTargets.map { it.toJson() })
        } else {
            add("remoteNodeSessions" to emptyList<JsonObject>())
        }
        add("savedTracePaths" to savedTracePaths.map { it.toJson(version) })
        add("blockedChannelSenders" to blockedChannelSenders.map { it.toJson(version) })
        add("nodeStatusSnapshots" to nodeStatusSnapshots.map { it.toJson(version) })
        add("discoveredNodes" to discoveredNodes.map { it.toJson(version) })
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
