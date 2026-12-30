package one.meshcore.room

import one.meshcore.backup.ContactDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.backup.RoomPostAuthor
import one.meshcore.meshcore.StatusResponse
import one.meshcore.model.ContactType
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.remotenode.testPublicKey
import one.meshcore.remotenode.testStatusResponse
import one.meshcore.remotenode.testUuid
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testRoomMembershipDto

@Suppress("LongParameterList")
fun roomSession(
    id: Uuid = testUuid(1),
    radioID: Uuid = testUuid(99),
    publicKey: ByteArray = testPublicKey(),
    isConnected: Boolean = true,
    permissionLevel: RoomPermissionLevel = RoomPermissionLevel.READ_WRITE,
    unreadCount: Int = 0,
    lastSyncTimestamp: Long = 0,
): RoomMembershipDto = testRoomMembershipDto(
    id = id,
    radioID = radioID,
    publicKey = publicKey,
    name = "Test Room",
    isConnected = isConnected,
    permissionLevel = permissionLevel,
    unreadCount = unreadCount,
    lastSyncTimestamp = lastSyncTimestamp,
)

fun roomContact(
    radioID: Uuid = testUuid(99),
    publicKey: ByteArray = testPublicKey(),
    name: String = "Test Room",
): ContactDto = testContactDto(
    id = testUuid(50),
    radioID = radioID,
    publicKey = publicKey,
    name = name,
    typeRawValue = ContactType.ROOM.raw,
)

@Suppress("LongParameterList")
fun roomMessage(
    id: Uuid,
    sessionID: Uuid = testUuid(1),
    text: String = "hello",
    timestamp: Long = 1_720_000_000L,
    isFromSelf: Boolean = false,
    authorName: String? = "Alice",
    status: one.meshcore.model.RoomMessageStatus =
        if (isFromSelf) one.meshcore.model.RoomMessageStatus.SENT else one.meshcore.model.RoomMessageStatus.Received,
    admittedSeq: Long = 0L,
    authorKeyPrefix: ByteArray = byteArrayOf(1, 2, 3, 4),
): RoomMessageDto = RoomMessageDto(
    id = id,
    roomMembershipID = sessionID,
    author = if (isFromSelf) {
        RoomPostAuthor.SelfLocal
    } else {
        RoomPostAuthor.Remote(authorKeyPrefix.takeIf { it.isNotEmpty() })
    },
    text = text,
    timestamp = timestamp,
    createdAt = timestamp.toDouble(),
    deduplicationKey = "$timestamp-$text",
    status = status,
    admittedSeq = admittedSeq,
    retryAttempt = 0,
    maxRetryAttempts = 0,
    authorName = authorName,
)

fun roomStatus(posted: Int = 42, pushed: Int = 7): StatusResponse = testStatusResponse().copy(
    layout = "roomServer",
    rxAirtime = 0,
    receiveErrors = 0,
    roomServerPostedCount = posted,
    roomServerPostPushCount = pushed,
)
