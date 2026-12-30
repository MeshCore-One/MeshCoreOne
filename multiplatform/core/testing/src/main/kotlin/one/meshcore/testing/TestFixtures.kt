package one.meshcore.testing

import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.MessageDto
import one.meshcore.backup.PairingState
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.backup.RoomPostAuthor
import one.meshcore.backup.SavedTracePathDto
import one.meshcore.connection.RadioEndpoint
import one.meshcore.model.ChannelKind
import one.meshcore.model.ContactType
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.NotificationLevel
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomMessageStatus
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.TextType
import one.meshcore.model.Uuid
import one.meshcore.testing.backup.DiscoveredNodeFixture

private const val DEFAULT_PUBLIC_KEY_SIZE = 32
private const val DEFAULT_CHANNEL_SECRET_SIZE = 16
private const val DEFAULT_EPOCH_SECONDS = 1_700_000_000.0
private const val DEFAULT_MAX_CONTACTS = 100
private const val DEFAULT_MAX_CHANNELS = 8
private const val DEFAULT_FREQ_HZ = 915_000L
private const val DEFAULT_BW_HZ = 250_000L
private const val DEFAULT_SF = 11
private const val DEFAULT_CR = 5
private const val DEFAULT_TX_POWER = 22
private const val DEFAULT_MAX_RETRIES = 3
private const val TEST_UUID_TAIL_WIDTH = 12

val DEFAULT_TEST_RADIO_ID: Uuid = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")

fun sequentialTestUuid(counter: Int): Uuid =
    Uuid.normalized("00000000-0000-0000-0000-" + counter.toString().padStart(TEST_UUID_TAIL_WIDTH, '0'))

fun testDeviceDto(
    radioID: Uuid = DEFAULT_TEST_RADIO_ID,
    publicKey: ByteArray = ByteArray(DEFAULT_PUBLIC_KEY_SIZE),
    nodeName: String = "TestRadio",
    firmwareVersion: Int = 11,
    firmwareVersionString: String = "1.0",
    manufacturerName: String = "Test",
    buildDate: String = "2026-01-01",
    maxContacts: Int = DEFAULT_MAX_CONTACTS,
    maxChannels: Int = DEFAULT_MAX_CHANNELS,
    frequency: Long = DEFAULT_FREQ_HZ,
    bandwidth: Long = DEFAULT_BW_HZ,
    spreadingFactor: Int = DEFAULT_SF,
    codingRate: Int = DEFAULT_CR,
    txPower: Int = DEFAULT_TX_POWER,
    maxTxPower: Int = DEFAULT_TX_POWER,
    latitude: Double = 0.0,
    longitude: Double = 0.0,
    blePin: Long = 0L,
    clientRepeat: Boolean = false,
    pathHashMode: Int = 0,
    manualAddContacts: Boolean = false,
    autoAddConfig: Int = 0,
    autoAddMaxHops: Int = 0,
    multiAcks: Int = 0,
    telemetryModeBase: Int = 0,
    telemetryModeLoc: Int = 0,
    telemetryModeEnv: Int = 0,
    advertLocationPolicy: Int = 0,
    lastConnected: Double = 0.0,
    lastContactSync: Long = 0L,
    pairingState: PairingState = PairingState.PAIRED,
    endpoints: List<RadioEndpoint> = emptyList(),
    knownRegions: List<String> = emptyList(),
): DeviceDto = DeviceDto(
    radioID = radioID,
    publicKey = publicKey,
    nodeName = nodeName,
    firmwareVersion = firmwareVersion,
    firmwareVersionString = firmwareVersionString,
    manufacturerName = manufacturerName,
    buildDate = buildDate,
    maxContacts = maxContacts,
    maxChannels = maxChannels,
    frequency = frequency,
    bandwidth = bandwidth,
    spreadingFactor = spreadingFactor,
    codingRate = codingRate,
    txPower = txPower,
    maxTxPower = maxTxPower,
    latitude = latitude,
    longitude = longitude,
    blePin = blePin,
    clientRepeat = clientRepeat,
    pathHashMode = pathHashMode,
    manualAddContacts = manualAddContacts,
    autoAddConfig = autoAddConfig,
    autoAddMaxHops = autoAddMaxHops,
    multiAcks = multiAcks,
    telemetryModeBase = telemetryModeBase,
    telemetryModeLoc = telemetryModeLoc,
    telemetryModeEnv = telemetryModeEnv,
    advertLocationPolicy = advertLocationPolicy,
    lastConnected = lastConnected,
    lastContactSync = lastContactSync,
    pairingState = pairingState,
    endpoints = endpoints,
    knownRegions = knownRegions,
)

fun testContactDto(
    id: Uuid = Uuid.random(),
    radioID: Uuid = DEFAULT_TEST_RADIO_ID,
    publicKey: ByteArray = ByteArray(DEFAULT_PUBLIC_KEY_SIZE),
    name: String = "Alice",
    typeRawValue: Int = ContactType.CHAT.raw,
    flags: Int = 0,
    outPathLength: Int = 0,
    outPath: ByteArray = ByteArray(0),
    lastAdvertTimestamp: Long = 0L,
    latitude: Double = 0.0,
    longitude: Double = 0.0,
    lastModified: Long = 0L,
    lastHeardTimestamp: Long? = null,
    isBlocked: Boolean = false,
    isMuted: Boolean = false,
    isFavorite: Boolean = false,
    isPinned: Boolean = false,
    unreadCount: Int = 0,
    unreadMentionCount: Int = 0,
    nickname: String? = null,
    lastMessageDate: Double? = null,
    isMyNode: Boolean = false,
    myNodeFirmwareVersion: String? = null,
    isVirtualLocalCli: Boolean = false,
): ContactDto = ContactDto(
    id = id,
    radioID = radioID,
    publicKey = publicKey,
    name = name,
    typeRawValue = typeRawValue,
    flags = flags,
    outPathLength = outPathLength,
    outPath = outPath,
    lastAdvertTimestamp = lastAdvertTimestamp,
    latitude = latitude,
    longitude = longitude,
    lastModified = lastModified,
    lastHeardTimestamp = lastHeardTimestamp,
    isBlocked = isBlocked,
    isMuted = isMuted,
    isFavorite = isFavorite,
    isPinned = isPinned,
    unreadCount = unreadCount,
    unreadMentionCount = unreadMentionCount,
    nickname = nickname,
    lastMessageDate = lastMessageDate,
    isMyNode = isMyNode,
    myNodeFirmwareVersion = myNodeFirmwareVersion,
    isVirtualLocalCli = isVirtualLocalCli,
)

fun testChannelDto(
    id: Uuid = Uuid.random(),
    radioID: Uuid = DEFAULT_TEST_RADIO_ID,
    name: String = "Public",
    secret: ByteArray = ByteArray(DEFAULT_CHANNEL_SECRET_SIZE),
    isEnabled: Boolean = true,
    unreadCount: Int = 0,
    unreadMentionCount: Int = 0,
    notificationLevel: NotificationLevel = NotificationLevel.ALL,
    isPinned: Boolean = false,
    floodScopeModeRawValue: String? = null,
    regionScope: String? = null,
    lastMessageDate: Double? = null,
    slotIndex: Int? = 0,
    kind: ChannelKind = ChannelKind.classify(name, secret),
): ChannelDto = ChannelDto(
    id = id,
    radioID = radioID,
    name = name,
    secret = secret,
    isEnabled = isEnabled,
    unreadCount = unreadCount,
    unreadMentionCount = unreadMentionCount,
    notificationLevel = notificationLevel,
    isPinned = isPinned,
    floodScopeModeRawValue = floodScopeModeRawValue,
    regionScope = regionScope,
    lastMessageDate = lastMessageDate,
    slotIndex = slotIndex,
    kind = kind,
)

fun testMessageDto(
    id: Uuid = Uuid.random(),
    radioID: Uuid = DEFAULT_TEST_RADIO_ID,
    text: String = "hello",
    timestamp: Long = DEFAULT_EPOCH_SECONDS.toLong(),
    createdAt: Double = DEFAULT_EPOCH_SECONDS,
    direction: MessageDirection = MessageDirection.OUTGOING,
    status: MessageStatus = MessageStatus.DM_SENT,
    textType: TextType = TextType.PLAIN,
    pathLength: Int = 0,
    admittedSeq: Long = 0L,
    heardRepeats: Int = 0,
    sendCount: Int = 1,
    retryAttempt: Int = 0,
    maxRetryAttempts: Int = DEFAULT_MAX_RETRIES,
    linkPreviewFetched: Boolean = false,
    containsSelfMention: Boolean = false,
    mentionSeen: Boolean = false,
    failureSeen: Boolean = false,
    timestampCorrected: Boolean = false,
    contactID: Uuid? = null,
    channelID: Uuid? = null,
    sortDateRaw: Double? = null,
    senderNodeName: String? = null,
    senderTimestamp: Long? = null,
    deduplicationKey: String? = null,
): MessageDto = MessageDto(
    id = id,
    radioID = radioID,
    text = text,
    timestamp = timestamp,
    createdAt = createdAt,
    direction = direction,
    status = status,
    textType = textType,
    pathLength = pathLength,
    admittedSeq = admittedSeq,
    heardRepeats = heardRepeats,
    sendCount = sendCount,
    retryAttempt = retryAttempt,
    maxRetryAttempts = maxRetryAttempts,
    linkPreviewFetched = linkPreviewFetched,
    containsSelfMention = containsSelfMention,
    mentionSeen = mentionSeen,
    failureSeen = failureSeen,
    timestampCorrected = timestampCorrected,
    contactID = contactID,
    channelID = channelID,
    sortDateRaw = sortDateRaw,
    senderNodeName = senderNodeName,
    senderTimestamp = senderTimestamp,
    deduplicationKey = deduplicationKey,
)

fun testRoomMembershipDto(
    id: Uuid = Uuid.random(),
    radioID: Uuid = DEFAULT_TEST_RADIO_ID,
    publicKey: ByteArray = ByteArray(DEFAULT_PUBLIC_KEY_SIZE),
    name: String = "Room",
    latitude: Double = 0.0,
    longitude: Double = 0.0,
    isConnected: Boolean = false,
    permissionLevel: RoomPermissionLevel = RoomPermissionLevel.GUEST,
    unreadCount: Int = 0,
    notificationLevel: NotificationLevel = NotificationLevel.ALL,
    isPinned: Boolean = false,
    lastSyncTimestamp: Long = 0L,
    lastMessageDate: Double? = null,
): RoomMembershipDto = RoomMembershipDto(
    id = id,
    radioID = radioID,
    publicKey = publicKey,
    name = name,
    latitude = latitude,
    longitude = longitude,
    isConnected = isConnected,
    permissionLevel = permissionLevel,
    unreadCount = unreadCount,
    notificationLevel = notificationLevel,
    isPinned = isPinned,
    lastSyncTimestamp = lastSyncTimestamp,
    lastMessageDate = lastMessageDate,
)

fun testRemoteAdminTargetDto(
    id: Uuid = Uuid.random(),
    radioID: Uuid = DEFAULT_TEST_RADIO_ID,
    publicKey: ByteArray = ByteArray(DEFAULT_PUBLIC_KEY_SIZE),
    name: String = "Repeater",
    role: RemoteNodeRole = RemoteNodeRole.REPEATER,
    latitude: Double = 0.0,
    longitude: Double = 0.0,
    isConnected: Boolean = false,
    permissionLevel: RoomPermissionLevel = RoomPermissionLevel.ADMIN,
    lastConnectedDate: Double? = null,
): RemoteAdminTargetDto = RemoteAdminTargetDto(
    id = id,
    radioID = radioID,
    publicKey = publicKey,
    name = name,
    role = role,
    latitude = latitude,
    longitude = longitude,
    isConnected = isConnected,
    permissionLevel = permissionLevel,
    lastConnectedDate = lastConnectedDate,
)

fun testRoomMessageDto(
    id: Uuid = Uuid.random(),
    sessionID: Uuid = Uuid.random(),
    authorKeyPrefix: ByteArray = byteArrayOf(1, 2, 3, 4),
    text: String = "room msg",
    timestamp: Long = DEFAULT_EPOCH_SECONDS.toLong(),
    createdAt: Double = DEFAULT_EPOCH_SECONDS,
    isFromSelf: Boolean = false,
    deduplicationKey: String = "room-key",
    status: RoomMessageStatus = RoomMessageStatus.Received,
    admittedSeq: Long = 0L,
    retryAttempt: Int = 0,
    maxRetryAttempts: Int = 0,
    failureSeen: Boolean = false,
    authorName: String? = null,
    ackCode: Long? = null,
    roundTripTime: Long? = null,
    author: RoomPostAuthor = if (isFromSelf) {
        RoomPostAuthor.SelfLocal
    } else {
        RoomPostAuthor.Remote(authorKeyPrefix.takeIf { it.isNotEmpty() })
    },
): RoomMessageDto = RoomMessageDto(
    id = id,
    roomMembershipID = sessionID,
    author = author,
    text = text,
    timestamp = timestamp,
    createdAt = createdAt,
    deduplicationKey = deduplicationKey,
    status = status,
    admittedSeq = admittedSeq,
    retryAttempt = retryAttempt,
    maxRetryAttempts = maxRetryAttempts,
    failureSeen = failureSeen,
    authorName = authorName,
    ackCode = ackCode,
    roundTripTime = roundTripTime,
)

fun testDiscoveredNodeDto(
    id: Uuid = Uuid.random(),
    radioID: Uuid = DEFAULT_TEST_RADIO_ID,
    publicKey: ByteArray = ByteArray(DEFAULT_PUBLIC_KEY_SIZE),
    name: String = "Discovered",
    typeRawValue: Int = ContactType.CHAT.raw,
    lastHeard: Double = DEFAULT_EPOCH_SECONDS,
    lastAdvertTimestamp: Long = DEFAULT_EPOCH_SECONDS.toLong(),
    latitude: Double = 0.0,
    longitude: Double = 0.0,
    outPathLength: Int = 0,
    outPath: ByteArray = ByteArray(0),
    inboundHopCount: Int? = null,
    inboundHopAdvertTimestamp: Long? = null,
): DiscoveredNodeFixture = DiscoveredNodeFixture(
    id = id,
    radioID = radioID,
    publicKey = publicKey,
    name = name,
    typeRawValue = typeRawValue,
    lastHeard = lastHeard,
    lastAdvertTimestamp = lastAdvertTimestamp,
    latitude = latitude,
    longitude = longitude,
    outPathLength = outPathLength,
    outPath = outPath,
    inboundHopCount = inboundHopCount,
    inboundHopAdvertTimestamp = inboundHopAdvertTimestamp,
)

fun testSavedTracePathDto(
    id: Uuid = Uuid.random(),
    radioID: Uuid = DEFAULT_TEST_RADIO_ID,
    name: String = "Path",
    pathBytes: ByteArray = byteArrayOf(0x01, 0x02),
    hashSize: Int = 1,
    createdDate: Double = DEFAULT_EPOCH_SECONDS,
): SavedTracePathDto = SavedTracePathDto(
    id = id,
    radioID = radioID,
    name = name,
    pathBytes = pathBytes,
    hashSize = hashSize,
    createdDate = createdDate,
)
