@file:Suppress("TooManyFunctions")

package one.meshcore.rust.stores

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import one.meshcore.backup.BlockedChannelSenderDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.NeighborSnapshotEntry
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.PairingState
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.backup.RoomPostAuthor
import one.meshcore.backup.SavedTracePathDto
import one.meshcore.backup.TelemetrySnapshotEntry
import one.meshcore.backup.TracePathRunDto
import one.meshcore.chat.ChatSearchQuery
import one.meshcore.chat.ConversationSearchHit
import one.meshcore.chat.linkpreview.LinkPreviewData
import one.meshcore.chat.linkpreview.LinkPreviewStore
import one.meshcore.connection.BleMac
import one.meshcore.connection.RadioEndpoint
import one.meshcore.contact.BlockedChannelSenderStore
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.contact.PrefixMatch
import one.meshcore.model.MeshNodeCoordinate
import one.meshcore.model.MeshNodeDirectory
import one.meshcore.model.MeshNodeEntry
import one.meshcore.model.MeshNodePrefixMatch
import one.meshcore.model.MeshNodeSource
import one.meshcore.model.NotificationLevel
import one.meshcore.model.OutboundRoute
import one.meshcore.model.PacketPath
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.notification.UnreadCounts
import one.meshcore.remotenode.NeighborBaseline
import one.meshcore.remotenode.NodeLocationFix
import one.meshcore.remotenode.NodeSnapshotStore
import one.meshcore.remotenode.NodeStatusSnapshotHistory
import one.meshcore.remotenode.RemoteAdminTargetStore
import one.meshcore.remotenode.SnapshotSampleKind
import one.meshcore.remotenode.toDomainSensorType
import one.meshcore.remotenode.toFfiSensorType
import one.meshcore.room.RoomMembershipStore
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.ffi.toDomainBleMac
import one.meshcore.rust.ffi.toFfiBleMacBytes
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toFfiPublicKey
import one.meshcore.rust.ffi.toFfiRadioId
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.observeDistinct
import one.meshcore.rustffi.RadioId
import one.meshcore.settings.DebugLogEntryDto
import one.meshcore.settings.DebugLogLevel
import one.meshcore.settings.DebugLogStore
import one.meshcore.textrules.RecentlyBlockedMessageDto
import one.meshcore.textrules.TextRulesPreference
import one.meshcore.textrules.toDomainKind
import one.meshcore.textrules.toDomainPreference
import one.meshcore.textrules.toDomainRule
import one.meshcore.textrules.toDomainRuleMatch
import one.meshcore.textrules.toFfiKey
import one.meshcore.textrules.toFfiKind
import one.meshcore.textrules.toFfiPreference
import one.meshcore.textrules.toFfiRule
import one.meshcore.textrules.toFfiSelection
import one.meshcore.tools.DecryptStatus
import one.meshcore.tools.MAX_RX_LOG_ENTRIES
import one.meshcore.tools.PacketRate
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.RxLogPacketSummary
import one.meshcore.tools.RxLogStore
import one.meshcore.tools.RxPacketPulse
import one.meshcore.trace.RoutingHashWidth
import one.meshcore.trace.SavedTracePathStore
import one.meshcore.trace.TraceHashWidth
import uniffi.mc1_ffi.EngineStoreMutation
import uniffi.mc1_ffi.FfiContactQuery
import uniffi.mc1_ffi.FfiConversationMutationKey
import uniffi.mc1_ffi.FfiConversationTarget
import uniffi.mc1_ffi.FfiDeviceQuery
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiMessagePageDirection
import uniffi.mc1_ffi.FfiNodeSnapshotQuery
import uniffi.mc1_ffi.FfiRemoteAdminTargetQuery
import uniffi.mc1_ffi.FfiRoomMembershipQuery
import uniffi.mc1_ffi.FfiRoomMessageCursorV2
import uniffi.mc1_ffi.FfiSavedTracePathQuery
import uniffi.mc1_ffi.Mc1Runtime
import uniffi.mc1_ffi.PureStoreMutation
import uniffi.mc1_ffi.RemoteAdminTargetView
import uniffi.mc1_ffi.RoomMembershipView
import uniffi.mc1_ffi.decodeMessagePacketPath
import uniffi.mc1_ffi.decodeOutboundRoute
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import uniffi.mc1_codecs.OutboundRoute as RustOutboundRoute
import uniffi.mc1_codecs.PacketPath as RustPacketPath
import uniffi.mc1_codecs.RoutingHashWidth as RustRoutingHashWidth
import uniffi.mc1_codecs.TraceHashWidth as RustTraceHashWidth
import uniffi.mc1_store.BluetoothAddress as RustBluetoothAddress
import uniffi.mc1_store.DebugLogEntryDto as RustDebugLogRow
import uniffi.mc1_store.DeviceDto as RustDeviceRow
import uniffi.mc1_store.LinkPreviewDataDto as RustLinkPreviewRow
import uniffi.mc1_store.MeshNodeCoordinate as RustMeshNodeCoordinate
import uniffi.mc1_store.MeshNodeDirectory as RustMeshNodeDirectory
import uniffi.mc1_store.MeshNodeEntry as RustMeshNodeEntry
import uniffi.mc1_store.MeshNodePrefixMatch as RustMeshNodePrefixMatch
import uniffi.mc1_store.MeshNodeSource as RustMeshNodeSource
import uniffi.mc1_store.NodeStatusSnapshotDto as RustNodeSnapshotRow
import uniffi.mc1_store.PairingState as RustPairingState
import uniffi.mc1_store.PrefixMatch as RustPrefixMatch
import uniffi.mc1_store.RadioEndpoint as RustRadioEndpoint
import uniffi.mc1_store.RemoteAdminTargetDto as RustRemoteAdminTargetRow
import uniffi.mc1_store.RoomMembershipDto as RustRoomMembershipRow
import uniffi.mc1_store.RoomMessageDto as RustRoomMessageRow
import uniffi.mc1_store.RoomPostAuthor as RustRoomPostAuthor
import uniffi.mc1_store.RxLogEntryDto as RustRxLogRow
import uniffi.mc1_store.SearchConversationKind as RustSearchConversationKind
import uniffi.mc1_store.SnapshotSampleKind as RustSnapshotSampleKind
import uniffi.mc1_store.TelemetrySnapshotEntryDto as RustTelemetrySnapshotEntry
import uniffi.mc1_store.TracePathRunDto as RustTracePathRunRow
import uniffi.mc1_store.WifiEndpoint as RustWifiEndpoint

private const val MILLIS_PER_SECOND = 1_000.0
private const val FLOOD_PATH_LENGTH = 0xFF

fun RustPairingState.toDomain(): PairingState = when (this) {
    RustPairingState.PAIRED -> PairingState.PAIRED
    RustPairingState.GHOST -> PairingState.GHOST
    RustPairingState.IMPORTED_UNPAIRED -> PairingState.IMPORTED_UNPAIRED
}

fun RustRadioEndpoint.toDomain(): RadioEndpoint = when (this) {
    is RustRadioEndpoint.Bluetooth -> when (val addr = address) {
        is RustBluetoothAddress.BleMac -> RadioEndpoint.Ble(addr.v1.toDomainBleMac(), displayName)
        is RustBluetoothAddress.CoreBluetoothUuid -> RadioEndpoint.CoreBluetooth(addr.v1.toMc1Uuid(), displayName)
    }
    is RustRadioEndpoint.Wifi -> RadioEndpoint.Wifi(v1.host, v1.port.toInt(), v1.displayName)
}

fun RadioEndpoint.toFfiEndpoint(): RustRadioEndpoint = when (this) {
    is RadioEndpoint.Ble -> RustRadioEndpoint.Bluetooth(
        RustBluetoothAddress.BleMac(mac.toFfiBleMacBytes()),
        displayName,
    )
    is RadioEndpoint.CoreBluetooth -> RustRadioEndpoint.Bluetooth(
        RustBluetoothAddress.CoreBluetoothUuid(peripheralUuid.toFfiBytes()),
        displayName,
    )
    is RadioEndpoint.Wifi -> RustRadioEndpoint.Wifi(RustWifiEndpoint(displayName, host, port.toUShort()))
}

fun RustDeviceRow.toDomainDto(): DeviceDto = DeviceDto(
    radioID = radioId.toMc1Uuid(),
    publicKey = publicKey,
    nodeName = nodeName,
    firmwareVersion = firmwareVersion.toInt(),
    firmwareVersionString = firmwareVersionString,
    manufacturerName = manufacturerName,
    buildDate = buildDate,
    maxContacts = maxContacts.toInt(),
    maxChannels = maxChannels.toInt(),
    frequency = frequency.toLong(),
    bandwidth = bandwidth.toLong(),
    spreadingFactor = spreadingFactor.toInt(),
    codingRate = codingRate.toInt(),
    txPower = txPower.toInt(),
    maxTxPower = maxTxPower.toInt(),
    latitude = latitude,
    longitude = longitude,
    blePin = blePin.toLong(),
    clientRepeat = clientRepeat,
    pathHashMode = pathHashMode.toInt(),
    manualAddContacts = manualAddContacts,
    autoAddConfig = autoAddConfig.toInt(),
    autoAddMaxHops = autoAddMaxHops.toInt(),
    multiAcks = multiAcks.toInt(),
    telemetryModeBase = telemetryModeBase.toInt(),
    telemetryModeLoc = telemetryModeLoc.toInt(),
    telemetryModeEnv = telemetryModeEnv.toInt(),
    advertLocationPolicy = advertLocationPolicy.toInt(),
    lastConnected = msToSecs(lastConnectedMs),
    lastContactSync = lastContactSync.toLong(),
    pairingState = pairingState.toDomain(),
    endpoints = endpoints.map(RustRadioEndpoint::toDomain),
    knownRegions = knownRegions,
    defaultFloodScopeName = defaultFloodScopeName,
    preRepeatFrequency = preRepeatFrequency?.toLong(),
    preRepeatBandwidth = preRepeatBandwidth?.toLong(),
    preRepeatSpreadingFactor = preRepeatSpreadingFactor?.toInt(),
    preRepeatCodingRate = preRepeatCodingRate?.toInt(),
    ocvPreset = ocvPreset,
    customOCVArrayString = customOcvArrayString,
    appliedRadioPresetID = appliedRadioPresetId,
)

fun RoomMembershipView.toDomainDto(): RoomMembershipDto = membership.toDomainDto(isConnected = isConnected)

fun RustRoomMembershipRow.toDomainDto(isConnected: Boolean = false): RoomMembershipDto = RoomMembershipDto(
    id = id.toMc1Uuid(),
    radioID = radioId.toMc1Uuid(),
    publicKey = publicKey,
    name = name,
    latitude = latitude,
    longitude = longitude,
    isConnected = isConnected,
    permissionLevel = RoomPermissionLevel.fromRaw(permissionLevel.toInt()) ?: RoomPermissionLevel.GUEST,
    unreadCount = unreadCount.toInt(),
    lastReadWatermark = null,
    hasUnreadReminder = hasUnreadReminder,
    notificationLevel = NotificationLevel.fromRaw(notificationLevel.toInt()) ?: NotificationLevel.ALL,
    isPinned = isPinned,
    lastSyncTimestamp = lastSyncTimestamp.toLong(),
    lastConnectedDate = lastConnectedMs?.let(::msToSecs),
    lastMessageDate = lastMessageDateMs?.let(::msToSecs),
    textRulesId = id.toMc1Uuid(),
)

fun RemoteAdminTargetView.toDomainDto(): RemoteAdminTargetDto = target.toDomainDto(isConnected = isConnected)

fun RustRemoteAdminTargetRow.toDomainDto(isConnected: Boolean = false): RemoteAdminTargetDto = RemoteAdminTargetDto(
    id = id.toMc1Uuid(),
    radioID = radioId.toMc1Uuid(),
    publicKey = publicKey,
    name = name,
    role = RemoteNodeRole.fromRaw(role.toInt()) ?: RemoteNodeRole.REPEATER,
    latitude = latitude,
    longitude = longitude,
    isConnected = isConnected,
    permissionLevel = RoomPermissionLevel.fromRaw(permissionLevel.toInt()) ?: RoomPermissionLevel.GUEST,
    lastConnectedDate = lastConnectedMs?.let(::msToSecs),
)

fun RustRoomPostAuthor.toDomain(): RoomPostAuthor = when (this) {
    RustRoomPostAuthor.SelfLocal -> RoomPostAuthor.SelfLocal
    is RustRoomPostAuthor.Remote -> RoomPostAuthor.Remote(prefix = prefix)
}

fun RustPrefixMatch.toDomain(): PrefixMatch = when (this) {
    RustPrefixMatch.None -> PrefixMatch.None
    is RustPrefixMatch.Unique -> PrefixMatch.Unique(v1.toDomainDto())
    RustPrefixMatch.Ambiguous -> PrefixMatch.Ambiguous
}

fun SnapshotSampleKind.toFfi(): RustSnapshotSampleKind = when (this) {
    SnapshotSampleKind.STATUS -> RustSnapshotSampleKind.STATUS
    SnapshotSampleKind.TELEMETRY -> RustSnapshotSampleKind.TELEMETRY
    SnapshotSampleKind.NEIGHBORS -> RustSnapshotSampleKind.NEIGHBORS
    SnapshotSampleKind.LOCATION_FIX -> RustSnapshotSampleKind.LOCATION_FIX
}

fun RustSnapshotSampleKind.toDomain(): SnapshotSampleKind = when (this) {
    RustSnapshotSampleKind.STATUS -> SnapshotSampleKind.STATUS
    RustSnapshotSampleKind.TELEMETRY -> SnapshotSampleKind.TELEMETRY
    RustSnapshotSampleKind.NEIGHBORS -> SnapshotSampleKind.NEIGHBORS
    RustSnapshotSampleKind.LOCATION_FIX -> SnapshotSampleKind.LOCATION_FIX
}

fun RustRoomMessageRow.toDomainDto(): RoomMessageDto = RoomMessageDto(
    id = id.toMc1Uuid(),
    roomMembershipID = roomMembershipId.toMc1Uuid(),
    author = author.toDomain(),
    text = text,
    timestamp = timestamp.toLong(),
    createdAt = msToSecs(createdAtMs),
    deduplicationKey = deduplicationKey,
    status = status.toDomain(),
    admittedSeq = admittedSeq,
    retryAttempt = retryAttempt.toInt(),
    maxRetryAttempts = maxRetryAttempts.toInt(),
    failureSeen = failureSeen,
    authorName = authorName,
    ackCode = ackCode?.toLong(),
    roundTripTime = roundTripTime?.toLong(),
    hasInlineMedia = hasInlineMedia,
)

fun RustRoutingHashWidth.toDomain(): RoutingHashWidth = when (this) {
    RustRoutingHashWidth.ONE_BYTE -> RoutingHashWidth.ONE_BYTE
    RustRoutingHashWidth.TWO_BYTE -> RoutingHashWidth.TWO_BYTE
    RustRoutingHashWidth.THREE_BYTE -> RoutingHashWidth.THREE_BYTE
}

fun RoutingHashWidth.toFfi(): RustRoutingHashWidth = when (this) {
    RoutingHashWidth.ONE_BYTE -> RustRoutingHashWidth.ONE_BYTE
    RoutingHashWidth.TWO_BYTE -> RustRoutingHashWidth.TWO_BYTE
    RoutingHashWidth.THREE_BYTE -> RustRoutingHashWidth.THREE_BYTE
}

fun RustTraceHashWidth.toDomain(): TraceHashWidth = when (this) {
    RustTraceHashWidth.ONE_BYTE -> TraceHashWidth.ONE_BYTE
    RustTraceHashWidth.TWO_BYTE -> TraceHashWidth.TWO_BYTE
    RustTraceHashWidth.FOUR_BYTE -> TraceHashWidth.FOUR_BYTE
    RustTraceHashWidth.EIGHT_BYTE -> TraceHashWidth.EIGHT_BYTE
}

fun TraceHashWidth.toFfi(): RustTraceHashWidth = when (this) {
    TraceHashWidth.ONE_BYTE -> RustTraceHashWidth.ONE_BYTE
    TraceHashWidth.TWO_BYTE -> RustTraceHashWidth.TWO_BYTE
    TraceHashWidth.FOUR_BYTE -> RustTraceHashWidth.FOUR_BYTE
    TraceHashWidth.EIGHT_BYTE -> RustTraceHashWidth.EIGHT_BYTE
}

fun RustOutboundRoute.toDomain(): OutboundRoute = when (this) {
    RustOutboundRoute.Flood -> OutboundRoute.Flood
    is RustOutboundRoute.Direct -> OutboundRoute.Direct(hashWidth.toDomain(), hops)
}

fun RustPacketPath.toDomain(): PacketPath = when (this) {
    is RustPacketPath.TraversedFloodHops ->
        PacketPath.TraversedFloodHops(hashWidth.toDomain(), hopCount.toInt(), hops)
    is RustPacketPath.RemainingDirectHops ->
        PacketPath.RemainingDirectHops(hashWidth.toDomain(), hopCount.toInt(), hops)
    is RustPacketPath.OutboundRoute -> PacketPath.Outbound(route.toDomain())
}

fun decodeOutboundRouteDomain(outPathLength: Int, outPath: ByteArray): OutboundRoute =
    decodeOutboundRoute(outPathLength.coerceIn(0, UByte.MAX_VALUE.toInt()).toUInt(), outPath).toDomain()

fun decodeMessagePacketPathDomain(pathLength: Int, pathNodes: ByteArray, routeType: Int?): PacketPath? =
    decodeMessagePacketPath(
        pathLength.coerceIn(0, UByte.MAX_VALUE.toInt()).toUInt(),
        pathNodes,
        routeType?.takeIf { it in 0..UByte.MAX_VALUE.toInt() }?.toUByte(),
    )?.toDomain()

fun RustMeshNodeSource.toDomain(): MeshNodeSource = when (this) {
    RustMeshNodeSource.SAVED_CONTACT -> MeshNodeSource.SAVED_CONTACT
    RustMeshNodeSource.DISCOVERED_ONLY -> MeshNodeSource.DISCOVERED_ONLY
    RustMeshNodeSource.MERGED -> MeshNodeSource.MERGED
}

fun RustMeshNodeCoordinate.toDomain(): MeshNodeCoordinate = MeshNodeCoordinate(latitude, longitude)

fun RustMeshNodeEntry.toDomain(): MeshNodeEntry = MeshNodeEntry(
    radioID = radioId.toMc1Uuid(),
    publicKey = publicKey,
    source = source.toDomain(),
    contactID = contactId?.toMc1Uuid(),
    discoveredNodeID = discoveredNodeId?.toMc1Uuid(),
    name = name,
    nickname = nickname,
    displayName = displayName,
    nodeType = nodeType.toDomain(),
    coordinate = coordinate?.toDomain(),
    lastAdvertTimestamp = lastAdvertTimestamp.toLong(),
    lastHeard = lastHeard,
    outPathLength = outPathLength.toInt(),
    outPath = outPath,
    inboundHopCount = inboundHopCount,
    inboundHopAdvertTimestamp = inboundHopAdvertTimestamp?.toLong(),
    isFavorite = isFavorite,
    isBlocked = isBlocked,
    isMyNode = isMyNode,
)

fun RustMeshNodeDirectory.toDomain(): MeshNodeDirectory = MeshNodeDirectory(
    radioID = radioId.toMc1Uuid(),
    entries = entries.map(RustMeshNodeEntry::toDomain),
)

fun RustMeshNodePrefixMatch.toDomain(): MeshNodePrefixMatch = when (this) {
    RustMeshNodePrefixMatch.None -> MeshNodePrefixMatch.None
    is RustMeshNodePrefixMatch.Unique -> MeshNodePrefixMatch.Unique(v1.toDomain())
    is RustMeshNodePrefixMatch.Ambiguous -> MeshNodePrefixMatch.Ambiguous(v1.map(RustMeshNodeEntry::toDomain))
}

class RustMeshNodeDirectoryStore(private val hostProvider: RustRuntimeHostProvider) {
    suspend fun fetchMeshNodeDirectory(radioID: Uuid): MeshNodeDirectory = hostProvider.io { rt ->
        rt.fetchMeshNodeDirectory(radioID.toFfiRadioId()).toDomain()
    }

    suspend fun fetchMeshNodeByPublicKey(radioID: Uuid, publicKey: ByteArray): MeshNodeEntry? = hostProvider.io { rt ->
        rt.fetchMeshNodeByPublicKey(radioID.toFfiRadioId(), publicKey)?.toDomain()
    }

    suspend fun fetchMeshNodeByPrefix(radioID: Uuid, publicKeyPrefix: ByteArray): MeshNodePrefixMatch =
        hostProvider.io { rt ->
            rt.fetchMeshNodeByPrefix(radioID.toFfiRadioId(), publicKeyPrefix).toDomain()
        }
}

fun RustRxLogRow.toDomainEntry(): RxLogEntry = RxLogEntry(
    id = id.toMc1Uuid(),
    radioID = radioId.toMc1Uuid(),
    receivedAtEpochMs = receivedAtMs,
    snr = snr,
    rssi = rssi?.toInt(),
    routeType = routeType.toInt(),
    payloadType = payloadType.toInt(),
    pathLength = pathLength.toInt(),
    packetHash = packetHash,
    packetPayloadSize = packetPayload.size,
    decryptStatus = DecryptStatus.fromRaw(decryptStatus.toInt()),
    regionScope = regionScope,
    regionScopeMatches = regionScopeMatches,
    channelID = channelId?.toMc1Uuid(),
    channelName = channelName,
    decodedText = decodedText,
    senderTimestamp = senderTimestamp,
    rawPayload = rawPayload,
    packetPayload = packetPayload,
    pathNodes = pathNodes,
    payloadVersion = payloadVersion.toInt(),
    transportCode = transportCode,
    payloadTypeBits = payloadTypeBits.toInt(),
    datagramDataType = datagramDataType?.toInt(),
    datagramData = datagramData,
    summary = RxLogPacketSummary(
        pathHashSize = summary.pathHashSize.toInt(),
        hopCount = summary.hopCount.toInt(),
        senderPrefix = summary.senderPrefix,
        recipientPrefix = summary.recipientPrefix,
        advertPublicKey = summary.advertPublicKey,
        traceTargetHashes = summary.traceTargetHashes,
        traceHashWidth = summary.traceHashWidth?.toDomain(),
        packetPath = summary.packetPath?.toDomain(),
    ),
)

private fun RustNodeSnapshotRow.toDomainDto(): NodeStatusSnapshotDto = NodeStatusSnapshotDto(
    id = id.toMc1Uuid(),
    timestamp = msToSecs(timestampMs),
    nodePublicKey = nodePublicKey,
    batteryMillivolts = batteryMillivolts?.toInt(),
    lastSNR = lastSnr,
    lastRSSI = lastRssi?.toInt(),
    noiseFloor = noiseFloor?.toInt(),
    uptimeSeconds = uptimeSeconds?.toLong(),
    rxAirtimeSeconds = rxAirtimeSeconds?.toLong(),
    packetsSent = packetsSent?.toLong(),
    packetsReceived = packetsReceived?.toLong(),
    receiveErrors = receiveErrors?.toLong(),
    sentDirect = sentDirect?.toLong(),
    sentFlood = sentFlood?.toLong(),
    receivedDirect = receivedDirect?.toLong(),
    receivedFlood = receivedFlood?.toLong(),
    directDuplicates = directDuplicates?.toLong(),
    floodDuplicates = floodDuplicates?.toLong(),
    postedCount = postedCount?.toInt(),
    postPushCount = postPushCount?.toInt(),
    neighborSnapshots = neighborSnapshots?.map {
        NeighborSnapshotEntry(it.publicKeyPrefix, it.snr, it.secondsAgo.toInt())
    },
    telemetryEntries = telemetryEntries?.mapNotNull { entry ->
        val sensorType = entry.sensorType.toDomainSensorType() ?: return@mapNotNull null
        TelemetrySnapshotEntry(
            channel = entry.channel.toInt(),
            sensorType = sensorType,
            value = entry.value,
            isMcuTemperature = entry.isMcuTemperature,
        )
    },
    latitude = latitude,
    longitude = longitude,
    altitude = altitude,
    selfRadioID = selfRadioId?.toMc1Uuid(),
    sampleKind = sampleKind.toDomain(),
)

private fun TracePathRunDto.toFfiRow() =
    RustTracePathRunRow(secsToMs(date), endSnr, hopsSNR, id.toFfiBytes(), roundTripMs.toLong(), success)

class RustDiscoveredNodeStore(private val hostProvider: RustRuntimeHostProvider) : DiscoveredNodeStore {
    private fun uniffi.mc1_store.DiscoveredNodeDto.toRecord() = DiscoveredNodeRecord(
        id.toMc1Uuid(), radioId.toMc1Uuid(), publicKey, name, nodeType.toRawInt(), msToSecs(lastHeardMs).toLong(),
        lastAdvertTimestamp.toLong(), latitude, longitude, outPathLength.toInt(), outPath,
        inboundHopCount?.toInt(), inboundHopAdvertTimestamp?.toLong(),
    )

    override fun observeByRadio(radioID: Uuid): Flow<List<DiscoveredNodeRecord>> = radioID.toFfiRadioId().let { rid ->
        hostProvider.observeRadioDistinct(rid, { it.discoveredNodes }) { rt ->
            rt.fetchDiscoveredNodes(rid).map { it.toRecord() }
        }
    }

    override suspend fun list(radioID: Uuid): List<DiscoveredNodeRecord> = hostProvider.io { rt ->
        rt.fetchDiscoveredNodes(radioID.toFfiRadioId()).map { it.toRecord() }
    }

    override suspend fun clear(radioID: Uuid) =
        hostProvider.pureMutate(PureStoreMutation.ClearDiscoveredNodes(radioID.toFfiRadioId()))
    override suspend fun remove(radioID: Uuid, publicKey: ByteArray) =
        hostProvider.pureMutate(PureStoreMutation.DeleteDiscoveredNode(radioID.toFfiRadioId(), publicKey))
}

@OptIn(ExperimentalCoroutinesApi::class)
class RustRxLogStore(
    private val hostProvider: RustRuntimeHostProvider,
    scope: CoroutineScope? = null,
    activeRadioId: Flow<Uuid?>? = null,
    private val defaultLimit: Int = MAX_RX_LOG_ENTRIES,
) : RxLogStore {
    private val trackedRadioId = MutableStateFlow<Uuid?>(null)
    private val hasExternalRadioSource = activeRadioId != null
    private val radioSource: Flow<Uuid?> = activeRadioId ?: trackedRadioId
    override val snapshot: StateFlow<List<RxLogEntry>> = if (scope != null) {
        radioSource.distinctUntilChanged()
            .flatMapLatest { id -> if (id == null) flowOf(emptyList()) else observeByRadio(id, defaultLimit) }
            .catch { if (it !is FfiException.Closed) throw it }
            .stateIn(scope, SharingStarted.WhileSubscribed(SNAPSHOT_STOP_TIMEOUT_MS), emptyList())
    } else {
        EMPTY_SNAPSHOT
    }

    fun observePacketsPerMinute(
        nowMsProvider: () -> Long,
        windowMs: Long = PacketRate.WINDOW_MS,
        decayTickMs: Long = PACKET_RATE_DECAY_TICK_MS,
    ): Flow<Int> = radioSource.distinctUntilChanged()
        .flatMapLatest { radioID ->
            if (radioID == null) {
                flowOf(0)
            } else {
                observeRadioPacketsPerMinute(radioID, nowMsProvider, windowMs, decayTickMs)
            }
        }
        .catch { if (it !is FfiException.Closed) throw it }

    private sealed interface RxLogStreamBatch {
        data class Reset(val snapshot: List<RxLogEntry>, val buffered: List<RxLogEntry>) : RxLogStreamBatch
        data class Live(val entries: List<RxLogEntry>) : RxLogStreamBatch
    }

    private fun observeRadioStream(radioID: Uuid, limit: Int): Flow<RxLogStreamBatch> = flow {
        val host = hostProvider.awaitHost()
        val rid = radioID.toFfiRadioId()
        host.acquireRxLogStreamingLease().use {
            emitAll(
                host.dirtyEpochs
                    .map { it.rxLog }
                    .distinctUntilChanged()
                    .flatMapLatest {
                        flow {
                            coroutineScope {
                                val liveBuffer = Channel<RxLogEntry>(Channel.UNLIMITED)
                                val collectorJob = launch(start = CoroutineStart.UNDISPATCHED) {
                                    host.rxLogEvents.collect { item ->
                                        if (item.radioID == radioID) {
                                            liveBuffer.trySend(item)
                                        }
                                    }
                                }
                                try {
                                    val snapshot = host.runBlockingIo { rt ->
                                        rt.fetchRxLogEntries(rid, limit.toUInt(), 0u).map { it.toDomainEntry() }
                                    }
                                    val buffered = ArrayList<RxLogEntry>()
                                    while (true) {
                                        buffered.add(liveBuffer.tryReceive().getOrNull() ?: break)
                                    }
                                    emit(RxLogStreamBatch.Reset(snapshot, buffered))
                                    for (first in liveBuffer) {
                                        val batch = ArrayList<RxLogEntry>()
                                        batch.add(first)
                                        while (true) {
                                            batch.add(liveBuffer.tryReceive().getOrNull() ?: break)
                                        }
                                        emit(RxLogStreamBatch.Live(batch))
                                    }
                                } finally {
                                    collectorJob.cancel()
                                    liveBuffer.cancel()
                                }
                            }
                        }
                    },
            )
        }
    }

    private sealed interface PacketRateEvent {
        data class Pulse(val pulse: RxPacketPulse) : PacketRateEvent
        data object DirtyReseed : PacketRateEvent
        data object DecayTick : PacketRateEvent
    }

    private suspend fun fetchRxWindow(host: RustRuntimeHost, rid: RadioId, cutoff: Long): List<Pair<Uuid, Long>> =
        host.runBlockingIo { rt ->
            val pageSize = defaultLimit.coerceAtLeast(1)
            val collected = ArrayList<Pair<Uuid, Long>>()
            var offset = 0
            var hasMore = true
            while (hasMore) {
                val page = rt.fetchRxLogEntries(rid, pageSize.toUInt(), offset.toUInt())
                val withinWindow = page
                    .map { row -> row.id.toMc1Uuid() to row.receivedAtMs }
                    .takeWhile { (_, ts) -> ts >= cutoff }
                collected.addAll(withinWindow)
                offset += page.size
                hasMore = page.size == pageSize && withinWindow.size == page.size
            }
            collected
        }

    private fun observeRadioPacketsPerMinute(
        radioID: Uuid,
        nowMsProvider: () -> Long,
        windowMs: Long,
        decayTickMs: Long,
    ): Flow<Int> = channelFlow {
        val host = hostProvider.awaitHost()
        val rid = radioID.toFfiRadioId()
        val events = Channel<PacketRateEvent>(Channel.UNLIMITED)
        val entries = ArrayDeque<Pair<Uuid, Long>>()
        val seenIds = HashSet<Uuid>()
        var lastEmitted = -1
        var decayJob: Job? = null

        suspend fun emitCurrentRate() {
            val cutoff = nowMsProvider() - windowMs
            val iter = entries.iterator()
            while (iter.hasNext()) {
                val (id, ts) = iter.next()
                if (ts < cutoff) {
                    iter.remove()
                    seenIds.remove(id)
                }
            }
            val rate = (entries.size.toDouble() * MS_PER_MINUTE / windowMs).roundToInt()
            if (rate != lastEmitted) {
                lastEmitted = rate
                send(rate)
            }
        }

        fun syncDecayLoop() {
            if (entries.isEmpty()) {
                decayJob?.cancel()
                decayJob = null
                return
            }
            if (decayJob?.isActive == true) return
            decayJob = launch {
                while (isActive) {
                    delay(decayTickMs)
                    events.trySend(PacketRateEvent.DecayTick)
                }
            }
        }

        fun record(entryId: Uuid, receivedAtEpochMs: Long, cutoff: Long): Boolean {
            if (receivedAtEpochMs < cutoff || !seenIds.add(entryId)) return false
            entries.addLast(entryId to receivedAtEpochMs)
            return true
        }

        val pulseJob = launch(start = CoroutineStart.UNDISPATCHED) {
            host.rxPacketPulses.collect { pulse ->
                if (pulse.radioID == radioID) events.trySend(PacketRateEvent.Pulse(pulse))
            }
        }
        val dirtyJob = launch(start = CoroutineStart.UNDISPATCHED) {
            host.dirtyEpochs
                .map { it.rxLog }
                .distinctUntilChanged()
                .drop(1)
                .collect { events.trySend(PacketRateEvent.DirtyReseed) }
        }
        try {
            emitCurrentRate()
            for (event in events) {
                when (event) {
                    is PacketRateEvent.Pulse -> {
                        val cutoff = nowMsProvider() - windowMs
                        if (record(event.pulse.entryId, event.pulse.receivedAtEpochMs, cutoff)) {
                            emitCurrentRate()
                            syncDecayLoop()
                        }
                    }
                    PacketRateEvent.DirtyReseed -> {
                        val snapshot = fetchRxWindow(host, rid, nowMsProvider() - windowMs)
                        entries.clear()
                        seenIds.clear()
                        val cutoff = nowMsProvider() - windowMs
                        for (i in snapshot.lastIndex downTo 0) {
                            val (id, ts) = snapshot[i]
                            record(id, ts, cutoff)
                        }
                        emitCurrentRate()
                        syncDecayLoop()
                    }
                    PacketRateEvent.DecayTick -> {
                        emitCurrentRate()
                        syncDecayLoop()
                    }
                }
            }
        } finally {
            pulseJob.cancel()
            dirtyJob.cancel()
            decayJob?.cancel()
            events.cancel()
        }
    }

    fun observeByRadio(radioID: Uuid, limit: Int = defaultLimit, offset: Int = 0): Flow<List<RxLogEntry>> = flow {
        val cappedLimit = limit.coerceAtLeast(0)
        if (cappedLimit == 0) {
            emit(emptyList())
            return@flow
        }
        if (offset != 0) {
            val host = hostProvider.awaitHost()
            val rid = radioID.toFfiRadioId()
            val offsetUInt = offset.coerceAtLeast(0).toUInt()
            emitAll(
                host.dirtyEpochs
                    .map { it.rxLog }
                    .distinctUntilChanged()
                    .mapLatest {
                        host.runBlockingIo { rt ->
                            rt.fetchRxLogEntries(rid, cappedLimit.toUInt(), offsetUInt)
                                .map { it.toDomainEntry() }
                        }
                    },
            )
            return@flow
        }
        val entries = ArrayDeque<RxLogEntry>()
        val seenIds = HashSet<Uuid>()
        fun prependIfNew(item: RxLogEntry): Boolean {
            if (entries.size == cappedLimit && item.receivedAtEpochMs < entries.last().receivedAtEpochMs) {
                return false
            }
            if (!seenIds.add(item.id)) return false
            entries.addFirst(item)
            while (entries.size > cappedLimit) {
                seenIds.remove(entries.removeLast().id)
            }
            return true
        }
        observeRadioStream(radioID, cappedLimit).collect { batch ->
            when (batch) {
                is RxLogStreamBatch.Reset -> {
                    entries.clear()
                    seenIds.clear()
                    for (item in batch.snapshot) {
                        if (seenIds.add(item.id)) entries.addLast(item)
                    }
                    for (item in batch.buffered) prependIfNew(item)
                    emit(entries.toList())
                }
                is RxLogStreamBatch.Live -> {
                    var changed = false
                    for (item in batch.entries) {
                        if (prependIfNew(item)) changed = true
                    }
                    if (changed) emit(entries.toList())
                }
            }
        }
    }

    override suspend fun list(radioID: Uuid): List<RxLogEntry> = list(radioID, defaultLimit)
    suspend fun list(radioID: Uuid, limit: Int, offset: Int = 0): List<RxLogEntry> {
        val entries = hostProvider.io { rt ->
            rt.fetchRxLogEntries(
                radioID.toFfiRadioId(),
                limit.coerceAtLeast(0).toUInt(),
                offset.coerceAtLeast(0).toUInt(),
            ).map { it.toDomainEntry() }
        }
        if (!hasExternalRadioSource) trackedRadioId.value = radioID
        return entries
    }

    override suspend fun clear(radioID: Uuid) =
        hostProvider.pureMutate(PureStoreMutation.ClearRxLogEntries(radioID.toFfiRadioId()))

    private companion object {
        const val SNAPSHOT_STOP_TIMEOUT_MS = 5_000L
        const val MS_PER_MINUTE = 60_000.0
        const val PACKET_RATE_DECAY_TICK_MS = 1_000L
        val EMPTY_SNAPSHOT: StateFlow<List<RxLogEntry>> = MutableStateFlow<List<RxLogEntry>>(emptyList()).asStateFlow()
    }
}

class RustNodeSnapshotStore(private val hostProvider: RustRuntimeHostProvider) : NodeSnapshotStore {
    override suspend fun fetchSelfTelemetry(radioID: Uuid, nodePublicKey: ByteArray) = hostProvider.io { rt ->
        rt.fetchNodeStatusSnapshots(FfiNodeSnapshotQuery.SelfTelemetry(radioID.toFfiRadioId(), nodePublicKey))
            .map { it.toDomainDto() }
    }

    override suspend fun fetchSnapshots(nodePublicKey: ByteArray, since: Double?): List<NodeStatusSnapshotDto> =
        fetchSnapshotHistory(nodePublicKey, since).snapshots

    override suspend fun fetchSnapshotHistory(nodePublicKey: ByteArray, since: Double?): NodeStatusSnapshotHistory =
        hostProvider.io { rt ->
            val history = rt.fetchNodeStatusSnapshotHistory(nodePublicKey, since)
            NodeStatusSnapshotHistory(
                snapshots = history.snapshots.map { it.toDomainDto() },
                hasAnyHistory = history.hasAnyHistory,
            )
        }

    private suspend fun fetchLatestBattery(nodePublicKeys: Collection<ByteArray>, telemetryOnly: Boolean) =
        if (nodePublicKeys.isEmpty()) {
            emptyList()
        } else {
            hostProvider.io { rt ->
                rt.fetchLatestBatterySnapshots(nodePublicKeys.distinctBy { it.toList() }, telemetryOnly)
                    .map { it.toDomainDto() }
            }
        }

    override suspend fun fetchLatestBatterySnapshots(nodePublicKeys: Collection<ByteArray>) =
        fetchLatestBattery(nodePublicKeys, telemetryOnly = false)

    override suspend fun fetchLatestTelemetryBatterySnapshots(nodePublicKeys: Collection<ByteArray>) =
        fetchLatestBattery(nodePublicKeys, telemetryOnly = true)

    override suspend fun fetchLatestSnapshot(nodePublicKey: ByteArray) = hostProvider.io { rt ->
        rt.fetchNodeStatusSnapshots(FfiNodeSnapshotQuery.Latest(nodePublicKey)).firstOrNull()?.toDomainDto()
    }

    override suspend fun fetchLatestSnapshotByKind(
        nodePublicKey: ByteArray,
        sampleKind: SnapshotSampleKind,
    ): NodeStatusSnapshotDto? = hostProvider.io { rt ->
        rt.fetchLatestNodeStatusSnapshotByKind(nodePublicKey, sampleKind.toFfi())?.toDomainDto()
    }

    override suspend fun neighborBaseline(nodePublicKey: ByteArray): NeighborBaseline {
        val host = hostProvider.awaitHost()
        val b = host.runBlockingIo { it.fetchNeighborBaseline(nodePublicKey, host.nowUnixSecs().toDouble()) }
        return NeighborBaseline(b.previousSnapshot?.toDomainDto(), b.seenPrefixes.mapTo(mutableSetOf()) { it.toList() })
    }

    override suspend fun previousStatusSnapshot(nodePublicKey: ByteArray, before: Double) = hostProvider.io { rt ->
        rt.fetchNodeStatusSnapshots(FfiNodeSnapshotQuery.StatusBaseline(nodePublicKey, before))
            .firstOrNull()?.toDomainDto()
    }

    override suspend fun recordSelfTelemetry(
        radioID: Uuid,
        nodePublicKey: ByteArray,
        telemetry: List<TelemetrySnapshotEntry>?,
        location: NodeLocationFix?,
    ) {
        val host = hostProvider.awaitHost()
        host.applyPureStoreMutation(
            PureStoreMutation.RecordSelfTelemetrySnapshot(
                radioID.toFfiRadioId(),
                nodePublicKey.toFfiPublicKey(),
                telemetry?.map {
                    RustTelemetrySnapshotEntry(
                        channel = it.channel.toLong(),
                        isMcuTemperature = it.isMcuTemperature,
                        sensorType = it.sensorType.toFfiSensorType(),
                        value = it.value,
                    )
                },
                location?.latitude,
                location?.longitude,
                location?.altitude,
                host.nowUnixSecs().toDouble(),
            ),
        )
    }

    override suspend fun deleteSnapshotsOlderThan(cutoff: Double) =
        hostProvider.pureMutate(PureStoreMutation.PruneNodeStatusSnapshots(cutoff))
}

@Suppress("TooManyFunctions")
class RustRoomMembershipStore(private val hostProvider: RustRuntimeHostProvider) : RoomMembershipStore {
    override fun observeMemberships(radioID: Uuid): Flow<List<RoomMembershipDto>> = radioID.toFfiRadioId().let { rid ->
        hostProvider.observeRadioDistinct(rid, { it.rooms }) { rt ->
            rt.fetchRoomMemberships(FfiRoomMembershipQuery.ByRadio(rid, connectedOnly = false))
                .map { it.toDomainDto() }
        }
    }

    fun observeRoomMessages(radioID: Uuid, roomMembershipID: Uuid, limit: Int): Flow<List<RoomMessageDto>> {
        val rid = radioID.toFfiRadioId()
        val roomKey = roomConversationKey(radioID, roomMembershipID)
        val membershipBytes = roomMembershipID.toFfiBytes()
        return hostProvider.observeConversationDistinct(rid, roomKey) { rt ->
            if (limit <= 0) {
                emptyList()
            } else {
                rt.fetchRoomMessageWindowPage(
                    radioId = rid,
                    roomMembershipId = membershipBytes,
                    direction = FfiMessagePageDirection.BEFORE,
                    cursor = null,
                    offset = 0u,
                    limit = limit.toUInt(),
                    cancel = null,
                ).messages.map { it.toDomainDto() }
            }
        }
    }

    override suspend fun fetchMembershipById(roomMembershipID: Uuid): RoomMembershipDto? = hostProvider.io {
        it.fetchRoomMemberships(FfiRoomMembershipQuery.ById(roomMembershipID.toFfiBytes()))
            .firstOrNull()?.toDomainDto()
    }

    override suspend fun fetchMemberships(radioID: Uuid): List<RoomMembershipDto> = hostProvider.io { rt ->
        rt.fetchRoomMemberships(FfiRoomMembershipQuery.ByRadio(radioID.toFfiRadioId(), connectedOnly = false))
            .map { it.toDomainDto() }
    }

    override suspend fun fetchConnectedMemberships(radioID: Uuid): List<RoomMembershipDto> = hostProvider.io { rt ->
        rt.fetchRoomMemberships(FfiRoomMembershipQuery.ByRadio(radioID.toFfiRadioId(), connectedOnly = true))
            .map { it.toDomainDto() }
    }

    override suspend fun fetchMembershipByPublicKey(radioID: Uuid, publicKey: ByteArray): RoomMembershipDto? =
        hostProvider.io {
            it.fetchRoomMemberships(FfiRoomMembershipQuery.ByPublicKey(radioID.toFfiRadioId(), publicKey))
                .firstOrNull()?.toDomainDto()
        }

    override suspend fun fetchMembershipByPrefix(radioID: Uuid, prefix: ByteArray): RoomMembershipDto? =
        hostProvider.io {
            it.fetchRoomMemberships(FfiRoomMembershipQuery.ByPublicKeyPrefix(radioID.toFfiRadioId(), prefix))
                .firstOrNull()?.toDomainDto()
        }

    override suspend fun fetchRoomMessage(id: Uuid): RoomMessageDto? =
        hostProvider.io { it.fetchRoomMessageById(id.toFfiBytes())?.toDomainDto() }

    override suspend fun fetchRoomMessages(
        radioID: Uuid,
        roomMembershipID: Uuid,
        limit: Int?,
        offset: Int?,
    ): List<RoomMessageDto> = hostProvider.io { rt ->
        rt.fetchRoomMessages(
            radioID.toFfiRadioId(),
            roomMembershipID.toFfiBytes(),
            limit?.coerceAtLeast(0)?.toUInt(),
            offset?.coerceAtLeast(0)?.toUInt(),
        ).map { it.toDomainDto() }
    }

    override suspend fun fetchLatestRoomMessages(
        radioID: Uuid,
        roomMembershipID: Uuid,
        limit: Int,
    ): List<RoomMessageDto> = if (limit <= 0) {
        emptyList()
    } else {
        hostProvider.awaitHost().runCancellableIo { rt, cancel ->
            rt.fetchRoomMessageWindowPage(
                radioId = radioID.toFfiRadioId(),
                roomMembershipId = roomMembershipID.toFfiBytes(),
                direction = FfiMessagePageDirection.BEFORE,
                cursor = null,
                offset = 0u,
                limit = limit.toUInt(),
                cancel = cancel,
            )
        }.messages.map { it.toDomainDto() }
    }

    override suspend fun fetchRoomMessagesOlderThan(
        radioID: Uuid,
        roomMembershipID: Uuid,
        before: RoomMessageDto,
        limit: Int,
    ): List<RoomMessageDto> = fetchRoomMessagesOlderThan(
        radioID = radioID,
        roomMembershipID = roomMembershipID,
        beforeTimestamp = before.timestamp,
        beforeCreatedAt = before.createdAt,
        beforeId = before.id,
        limit = limit,
    )

    override suspend fun fetchRoomMessagesOlderThan(
        radioID: Uuid,
        roomMembershipID: Uuid,
        beforeTimestamp: Long,
        beforeCreatedAt: Double,
        beforeId: Uuid,
        limit: Int,
    ): List<RoomMessageDto> = if (limit <= 0) {
        emptyList()
    } else {
        val cursor = FfiRoomMessageCursorV2(
            timestamp = beforeTimestamp.coerceAtLeast(0L).toUInt(),
            createdAtMs = secsToMs(beforeCreatedAt),
            id = beforeId.toFfiBytes(),
        )
        hostProvider.awaitHost().runCancellableIo { rt, cancel ->
            rt.fetchRoomMessageWindowPage(
                radioId = radioID.toFfiRadioId(),
                roomMembershipId = roomMembershipID.toFfiBytes(),
                direction = FfiMessagePageDirection.BEFORE,
                cursor = cursor,
                offset = 0u,
                limit = limit.toUInt(),
                cancel = cancel,
            )
        }.messages.map { it.toDomainDto() }
    }

    override suspend fun searchRoomMessages(
        radioID: Uuid,
        roomMembershipID: Uuid,
        query: ChatSearchQuery,
        limit: Int,
    ): List<ConversationSearchHit> = hostProvider.searchConversation(
        radioId = radioID,
        target = FfiConversationTarget.Room(roomMembershipID.toFfiBytes()),
        query = query,
        limit = limit,
    )

    override suspend fun resetRoomUnreadCount(roomMembershipID: Uuid) = hostProvider.pureMutate(
        PureStoreMutation.ClearConversationUnread(RustSearchConversationKind.ROOM, roomMembershipID.toFfiBytes()),
    )

    override suspend fun clearRoomConversation(roomMembershipID: Uuid) {
        val radioId = fetchMembershipById(roomMembershipID)?.radioID ?: return
        val host = hostProvider.awaitHost()
        host.runBlockingWrite { rt ->
            rt.clearConversation(
                radioId = radioId.toFfiRadioId(),
                target = FfiConversationTarget.Room(roomMembershipID.toFfiBytes()),
                clock = host.currentClock(),
            )
        }
    }

    override suspend fun markFailedSendsSeen(roomMembershipID: Uuid) = hostProvider.pureMutate(
        PureStoreMutation.MarkFailedSendsSeen(FfiConversationMutationKey.Room(roomMembershipID.toFfiBytes())),
    )

    override suspend fun findContactByPrefix(radioID: Uuid, keyPrefix: ByteArray): PrefixMatch = hostProvider.io {
        it.fetchContactByPrefix(radioID.toFfiRadioId(), keyPrefix).toDomain()
    }

    override suspend fun contactFloodRouted(radioID: Uuid, publicKey: ByteArray): Boolean? = hostProvider.io {
        it.fetchContact(FfiContactQuery.ByPublicKey(radioID.toFfiRadioId(), publicKey))
            ?.let { c -> c.outPathLength.toInt() == FLOOD_PATH_LENGTH }
    }
}

class RustRemoteAdminTargetStore(private val hostProvider: RustRuntimeHostProvider) : RemoteAdminTargetStore {
    override fun observeTargets(radioID: Uuid): Flow<List<RemoteAdminTargetDto>> = radioID.toFfiRadioId().let { rid ->
        hostProvider.observeRadioDistinct(rid, { it.rooms }) { rt ->
            rt.fetchRemoteAdminTargets(FfiRemoteAdminTargetQuery.ByRadio(rid, connectedOnly = false))
                .map { it.toDomainDto() }
        }
    }

    override suspend fun fetchTargetById(targetID: Uuid): RemoteAdminTargetDto? = hostProvider.io {
        it.fetchRemoteAdminTargets(FfiRemoteAdminTargetQuery.ById(targetID.toFfiBytes()))
            .firstOrNull()?.toDomainDto()
    }

    override suspend fun fetchTargets(radioID: Uuid): List<RemoteAdminTargetDto> = hostProvider.io { rt ->
        rt.fetchRemoteAdminTargets(FfiRemoteAdminTargetQuery.ByRadio(radioID.toFfiRadioId(), connectedOnly = false))
            .map { it.toDomainDto() }
    }

    override suspend fun fetchConnectedTargets(radioID: Uuid): List<RemoteAdminTargetDto> = hostProvider.io { rt ->
        rt.fetchRemoteAdminTargets(FfiRemoteAdminTargetQuery.ByRadio(radioID.toFfiRadioId(), connectedOnly = true))
            .map { it.toDomainDto() }
    }

    override suspend fun fetchTargetByPublicKey(radioID: Uuid, publicKey: ByteArray): RemoteAdminTargetDto? =
        hostProvider.io {
            it.fetchRemoteAdminTargets(FfiRemoteAdminTargetQuery.ByPublicKey(radioID.toFfiRadioId(), publicKey))
                .firstOrNull()?.toDomainDto()
        }

    override suspend fun fetchTargetByPrefix(radioID: Uuid, prefix: ByteArray): RemoteAdminTargetDto? =
        hostProvider.io {
            it.fetchRemoteAdminTargets(FfiRemoteAdminTargetQuery.ByPublicKeyPrefix(radioID.toFfiRadioId(), prefix))
                .firstOrNull()?.toDomainDto()
        }

    override suspend fun contactFloodRouted(radioID: Uuid, publicKey: ByteArray): Boolean? =
        fetchContact(radioID, publicKey)?.let { it.outPathLength == FLOOD_PATH_LENGTH }

    override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = hostProvider.io {
        it.fetchContact(FfiContactQuery.ByPublicKey(radioID.toFfiRadioId(), publicKey))?.toDomainDto()
    }
}

class RustDeviceStore(private val hostProvider: RustRuntimeHostProvider) {
    fun observeDevices(): Flow<List<DeviceDto>> =
        hostProvider.observeDistinct({ it.devices }) { rt -> rt.fetchDevices().map { it.toDomainDto() } }

    suspend fun fetchDevices(): List<DeviceDto> = hostProvider.io { rt -> rt.fetchDevices().map { it.toDomainDto() } }

    suspend fun fetchDeviceByRadioId(radioID: Uuid): DeviceDto? =
        hostProvider.io { it.fetchDevice(FfiDeviceQuery.ByRadioId(radioID.toFfiRadioId()))?.toDomainDto() }

    suspend fun fetchDeviceByBluetoothAddress(mac: BleMac): DeviceDto? = hostProvider.io {
        it.fetchDevice(FfiDeviceQuery.ByBluetoothAddress(RustBluetoothAddress.BleMac(mac.toFfiBleMacBytes())))
            ?.toDomainDto()
    }

    suspend fun removeBluetoothMethod(mac: BleMac): DeviceDto? = hostProvider.awaitHost().runBlockingWrite {
        it.removeBluetoothMethod(RustBluetoothAddress.BleMac(mac.toFfiBleMacBytes()))?.toDomainDto()
    }

    suspend fun updateOcvSettings(radioID: Uuid, preset: String, customArray: String?) =
        hostProvider.pureMutate(PureStoreMutation.UpdateDeviceOcv(radioID.toFfiRadioId(), preset, customArray))

    suspend fun updateWifiEndpoint(radioID: Uuid, hostAddress: String, port: Int, displayName: String? = null) =
        hostProvider.pureMutate(
            PureStoreMutation.UpdateDeviceWifiEndpoint(
                radioID.toFfiRadioId(),
                hostAddress,
                port.coerceIn(0, UShort.MAX_VALUE.toInt()).toUShort(),
                displayName,
            ),
        )

    suspend fun addKnownRegion(radioID: Uuid, region: String) =
        hostProvider.engineMutate(EngineStoreMutation.AddKnownRegion(radioID.toFfiRadioId(), region))

    suspend fun removeKnownRegion(radioID: Uuid, region: String) =
        hostProvider.engineMutate(EngineStoreMutation.RemoveKnownRegion(radioID.toFfiRadioId(), region))

    suspend fun demoteToGhost(radioID: Uuid) =
        hostProvider.engineMutate(EngineStoreMutation.DemoteDeviceToGhost(radioID.toFfiRadioId()))

    suspend fun deleteDevice(radioID: Uuid) =
        hostProvider.engineMutate(EngineStoreMutation.DeleteDevice(radioID.toFfiRadioId()))

    suspend fun updatePreRepeatSettings(
        radioID: Uuid,
        frequency: Long?,
        bandwidth: Long?,
        spreadingFactor: Int?,
        codingRate: Int?,
    ) = hostProvider.pureMutate(
        PureStoreMutation.UpdateDevicePreRepeatParams(
            radioID.toFfiRadioId(),
            frequency?.coerceIn(0L, UInt.MAX_VALUE.toLong())?.toUInt(),
            bandwidth?.coerceIn(0L, UInt.MAX_VALUE.toLong())?.toUInt(),
            spreadingFactor?.coerceIn(0, UByte.MAX_VALUE.toInt())?.toUByte(),
            codingRate?.coerceIn(0, UByte.MAX_VALUE.toInt())?.toUByte(),
        ),
    )
}

class RustTextRulesRepository(private val hostProvider: RustRuntimeHostProvider) {
    internal var onDecodeWarning: (String) -> Unit = { System.err.println(it) }
    fun observeRecentlyBlockedCount(): Flow<Int> =
        hostProvider.observeDistinct({ it.settings }) { rt -> rt.countRecentlyBlockedMessages().toInt() }

    fun observeRecentlyBlocked(): Flow<List<RecentlyBlockedMessageDto>> =
        hostProvider.observeDistinct({ it.settings }) { rt ->
            rt.fetchRecentlyBlockedMessages().mapNotNull { r ->
                val rustMatch = r.ruleMatch
                if (rustMatch == null) {
                    onDecodeWarning("Skipping recently blocked message ${r.id.toMc1Uuid()} with undecodable rule match")
                    return@mapNotNull null
                }
                val match = rustMatch.toDomainRuleMatch(body = r.body, sender = r.sender)
                RecentlyBlockedMessageDto(
                    r.id.toMc1Uuid(),
                    RecentlyBlockedMessageDto.Identity(
                        r.radioId.toMc1Uuid(),
                        r.conversationId?.toMc1Uuid(),
                        r.senderPrefix,
                        r.senderTimestamp.toLong(),
                        r.textTypeRawValue?.toInt(),
                        r.wireText,
                    ),
                    msToSecs(r.arrivedAtMs),
                    r.body,
                    r.sender,
                    r.conversationName,
                    r.radioName,
                    match,
                    r.contactId?.toMc1Uuid(),
                )
            }
        }

    suspend fun fetchRules(): List<TextRulesPreference.Rule> =
        hostProvider.io { rt -> rt.fetchTextRules().map { it.toDomainRule() } }

    suspend fun fetchPreference(): TextRulesPreference =
        hostProvider.io { it.fetchTextRulesPreference().toDomainPreference() }

    suspend fun upsertRule(rule: TextRulesPreference.Rule): Boolean =
        hostProvider.awaitHost().runBlockingWrite { it.upsertTextRule(rule.toFfiRule()) }

    suspend fun deleteRule(id: Uuid): Boolean =
        hostProvider.awaitHost().runBlockingWrite { it.deleteTextRule(id.toFfiBytes()) }

    suspend fun replaceRules(rules: List<TextRulesPreference.Rule>) =
        hostProvider.awaitHost().runBlockingWrite { it.replaceTextRules(rules.map { r -> r.toFfiRule() }) }

    suspend fun setSelection(kind: TextRulesPreference.Kind, selection: TextRulesPreference.Selection) =
        hostProvider.awaitHost().runBlockingWrite {
            it.setTextRulesSelection(kind.toFfiKind(), selection.toFfiSelection())
        }

    suspend fun setConversationOverride(
        kind: TextRulesPreference.Kind,
        key: TextRulesPreference.Key,
        enabled: Boolean?,
    ): Boolean = hostProvider.awaitHost().runBlockingWrite {
        it.setConversationTextRulesOverride(kind.toFfiKind(), key.toFfiKey(), enabled)
    }

    suspend fun savePreference(preference: TextRulesPreference) =
        hostProvider.awaitHost().runBlockingWrite { it.saveTextRulesPreference(preference.toFfiPreference()) }

    suspend fun conversations(kind: TextRulesPreference.Kind? = null): List<TextRulesPreference.Conversation> =
        hostProvider.io { rt ->
            rt.fetchTextRulesConversations(kind?.toFfiKind()).map { c ->
                TextRulesPreference.Conversation(
                    TextRulesPreference.Key(c.key.radioId.toMc1Uuid(), c.key.conversationId.toMc1Uuid()),
                    c.kind.toDomainKind(),
                    c.name,
                    c.radioName,
                )
            }
        }
}

private suspend fun RustRuntimeHostProvider.applyBestEffort(mutation: PureStoreMutation) {
    try {
        awaitHost().applyPureStoreMutation(mutation)
    } catch (_: FfiException.InvalidState) {
    } catch (_: FfiException.Closed) {
    }
}

class RustDebugLogStore(private val hostProvider: RustRuntimeHostProvider) : DebugLogStore {
    override suspend fun saveDebugLogEntries(entries: List<DebugLogEntryDto>) {
        if (entries.isEmpty()) return
        hostProvider.applyBestEffort(
            PureStoreMutation.SaveDebugLogEntries(
                entries.map {
                    RustDebugLogRow(
                        it.id.toFfiBytes(),
                        it.timestamp,
                        it.level.raw.toLong(),
                        it.subsystem,
                        it.category,
                        it.message,
                    )
                },
            ),
        )
    }

    override suspend fun fetchDebugLogEntries(since: Long, limit: Int): List<DebugLogEntryDto> {
        if (limit <= 0) return emptyList()
        return try {
            hostProvider.io { rt ->
                rt.fetchDebugLogEntries(since / MILLIS_PER_SECOND, limit.toUInt()).map { e ->
                    DebugLogEntryDto(
                        e.id.toMc1Uuid(),
                        e.timestampMs,
                        DebugLogLevel.fromRaw(e.level.toInt()),
                        e.subsystem,
                        e.category,
                        e.message,
                    )
                }
            }
        } catch (_: FfiException.Closed) {
            emptyList()
        }
    }

    override suspend fun countDebugLogEntries(): Int = try {
        hostProvider.io { it.countDebugLogEntries().toInt() }
    } catch (_: FfiException.Closed) {
        0
    }

    override suspend fun pruneDebugLogEntries(olderThanMillis: Long, keepCount: Int) = hostProvider.applyBestEffort(
        PureStoreMutation.PruneDebugLogEntries(
            olderThanMillis / MILLIS_PER_SECOND,
            keepCount.coerceAtLeast(0).toUInt(),
        ),
    )

    override suspend fun clearDebugLogEntries() = hostProvider.applyBestEffort(PureStoreMutation.ClearDebugLogEntries)
}

class RustLinkPreviewStore(private val hostProvider: RustRuntimeHostProvider) : LinkPreviewStore {
    override suspend fun fetchLinkPreview(url: String): LinkPreviewData? = try {
        hostProvider.io {
            it.fetchLinkPreview(url)?.let { p ->
                LinkPreviewData(
                    p.url,
                    p.title,
                    p.imageData,
                    p.iconData,
                    p.imageWidth?.toInt(),
                    p.imageHeight?.toInt(),
                    msToSecs(p.fetchedAtMs),
                )
            }
        }
    } catch (_: FfiException.Closed) {
        null
    }

    override suspend fun saveLinkPreview(data: LinkPreviewData) = hostProvider.applyBestEffort(
        PureStoreMutation.SaveLinkPreview(
            RustLinkPreviewRow(
                data.url,
                data.title,
                data.imageBytes,
                data.iconBytes,
                data.imageWidth?.toLong(),
                data.imageHeight?.toLong(),
                secsToMs(data.fetchedAtEpochSeconds),
            ),
        ),
    )

    override suspend fun pruneLinkPreviews(olderThanEpochSeconds: Double, maxRows: Int) = hostProvider.applyBestEffort(
        PureStoreMutation.PruneLinkPreviews(olderThanEpochSeconds, maxRows.coerceAtLeast(0).toUInt()),
    )

    suspend fun clearAll() = hostProvider.applyBestEffort(PureStoreMutation.ClearLinkPreviews)
}

@OptIn(ExperimentalTime::class)
class RustSavedTracePathStore(
    private val hostProvider: RustRuntimeHostProvider,
    private val newId: () -> Uuid = Uuid::random,
    private val now: () -> Double = { Clock.System.now().epochSeconds.toDouble() },
) : SavedTracePathStore {
    private fun uniffi.mc1_store.SavedTracePathDto.toDomain() = SavedTracePathDto(
        id.toMc1Uuid(),
        radioId.toMc1Uuid(),
        name,
        pathBytes,
        hashWidth.value.toInt(),
        msToSecs(createdAtMs),
        runs.map {
            TracePathRunDto(
                it.id.toMc1Uuid(),
                msToSecs(it.runAtMs),
                it.success,
                it.roundTripMs.toInt(),
                it.hopsSnr,
                it.endSnr,
            )
        },
        isAutoReturn = isAutoReturn,
    )

    override suspend fun fetchSavedTracePaths(radioID: Uuid): List<SavedTracePathDto> = hostProvider.io { rt ->
        rt.fetchSavedTracePaths(FfiSavedTracePathQuery.ByRadio(radioID.toFfiRadioId())).map { it.toDomain() }
    }

    override suspend fun fetchSavedTracePath(id: Uuid): SavedTracePathDto? = hostProvider.io { rt ->
        rt.fetchSavedTracePaths(FfiSavedTracePathQuery.ById(id.toFfiBytes())).firstOrNull()?.toDomain()
    }

    override suspend fun createSavedTracePath(
        radioID: Uuid,
        name: String,
        pathBytes: ByteArray,
        hashSize: Int,
        initialRun: TracePathRunDto?,
    ): SavedTracePathDto {
        val width = requireNotNull(TraceHashWidth.fromByteCount(hashSize)) {
            "Unsupported trace hash width: $hashSize"
        }
        return createSavedTracePath(radioID, name, pathBytes, width, isAutoReturn = false, initialRun = initialRun)
    }

    override suspend fun createSavedTracePath(
        radioID: Uuid,
        name: String,
        pathBytes: ByteArray,
        hashWidth: TraceHashWidth,
        isAutoReturn: Boolean,
        initialRun: TracePathRunDto?,
    ): SavedTracePathDto {
        val pathId = newId()
        val createdDate = now()
        hostProvider.pureMutate(
            PureStoreMutation.CreateSavedTracePath(
                id = pathId.toFfiBytes(),
                radioId = radioID.toFfiRadioId(),
                name = name,
                pathBytes = pathBytes,
                hashWidth = hashWidth.toFfi(),
                isAutoReturn = isAutoReturn,
                createdDate = createdDate,
                initialRun = initialRun?.toFfiRow(),
            ),
        )
        return SavedTracePathDto(
            id = pathId,
            radioID = radioID,
            name = name,
            pathBytes = pathBytes,
            hashSize = hashWidth.byteCount,
            createdDate = createdDate,
            runs = listOfNotNull(initialRun),
            isAutoReturn = isAutoReturn,
        )
    }

    override suspend fun updateSavedTracePathName(id: Uuid, name: String) =
        hostProvider.pureMutate(PureStoreMutation.RenameSavedTracePath(id.toFfiBytes(), name))

    override suspend fun deleteSavedTracePath(id: Uuid) =
        hostProvider.pureMutate(PureStoreMutation.DeleteSavedTracePath(id.toFfiBytes()))

    override suspend fun appendTracePathRun(pathID: Uuid, run: TracePathRunDto) =
        hostProvider.pureMutate(PureStoreMutation.AppendTracePathRun(pathID.toFfiBytes(), run.toFfiRow()))
}

class RustBlockedChannelSenderStore(private val hostProvider: RustRuntimeHostProvider) : BlockedChannelSenderStore {
    override suspend fun save(sender: BlockedChannelSenderDto) = hostProvider.engineMutate(
        EngineStoreMutation.SaveBlockedChannelSender(
            sender.id.toFfiBytes(),
            sender.radioID.toFfiRadioId(),
            sender.name,
            sender.dateBlocked,
        ),
    )

    override suspend fun delete(radioID: Uuid, name: String) =
        hostProvider.engineMutate(EngineStoreMutation.DeleteBlockedChannelSender(radioID.toFfiRadioId(), name))

    override suspend fun list(radioID: Uuid): List<BlockedChannelSenderDto> = hostProvider.io { rt ->
        rt.fetchBlockedChannelSenders(radioID.toFfiRadioId()).map {
            BlockedChannelSenderDto(it.id.toMc1Uuid(), it.name, it.radioId.toMc1Uuid(), msToSecs(it.blockedAtMs))
        }
    }

    suspend fun deleteChannelMessagesFromSender(radioID: Uuid, senderName: String) = hostProvider.pureMutate(
        PureStoreMutation.DeleteChannelMessagesFromSender(radioID.toFfiRadioId(), senderName),
    )
}

class RustUnreadCountsStore(private val hostProvider: RustRuntimeHostProvider) {
    suspend fun totals(radioID: Uuid): UnreadCounts = hostProvider.io {
        it.getTotalUnreadCounts(radioID.toFfiRadioId()).let { u ->
            UnreadCounts(u.contacts.toInt(), u.channels.toInt(), u.rooms.toInt())
        }
    }
}

internal suspend fun <T> RustRuntimeHostProvider.io(block: (Mc1Runtime) -> T): T = awaitHost().runBlockingIo(block)
internal suspend fun <T> RustRuntimeHostProvider.write(block: (Mc1Runtime) -> T): T =
    awaitHost().runBlockingWrite(block)
internal suspend fun RustRuntimeHostProvider.pureMutate(mutation: PureStoreMutation) =
    awaitHost().applyPureStoreMutation(mutation)
internal suspend fun RustRuntimeHostProvider.engineMutate(mutation: EngineStoreMutation) =
    awaitHost().applyEngineMutation(mutation)
