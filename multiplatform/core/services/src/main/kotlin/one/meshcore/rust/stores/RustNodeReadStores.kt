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
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.backup.BlockedChannelSenderDto
import one.meshcore.backup.ConnectionMethod
import one.meshcore.backup.ContactDto
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.NeighborSnapshotEntry
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.backup.SavedTracePathDto
import one.meshcore.backup.TelemetrySnapshotEntry
import one.meshcore.backup.TracePathRunDto
import one.meshcore.chat.ChatSearchQuery
import one.meshcore.chat.ConversationSearchHit
import one.meshcore.chat.linkpreview.LinkPreviewData
import one.meshcore.chat.linkpreview.LinkPreviewStore
import one.meshcore.contact.BlockedChannelSenderStore
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.model.NotificationLevel
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.notification.UnreadCounts
import one.meshcore.remotenode.NeighborBaseline
import one.meshcore.remotenode.NodeLocationFix
import one.meshcore.remotenode.NodeSnapshotStore
import one.meshcore.remotenode.RemoteNodeStore
import one.meshcore.room.RoomReadStore
import one.meshcore.room.RoomStore
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.observeDistinct
import one.meshcore.rustffi.toFfiBytes
import one.meshcore.rustffi.toMc1Uuid
import one.meshcore.settings.DebugLogEntryDto
import one.meshcore.settings.DebugLogLevel
import one.meshcore.settings.DebugLogStore
import one.meshcore.textrules.RecentlyBlockedMessageDto
import one.meshcore.textrules.TextRulesPreference
import one.meshcore.textrules.toDomainRuleMatch
import one.meshcore.textrules.toFfiKind
import one.meshcore.textrules.toFfiPreference
import one.meshcore.textrules.toFfiRule
import one.meshcore.textrules.utf16HighlightToUtf8Span
import one.meshcore.tools.DecryptStatus
import one.meshcore.tools.MAX_RX_LOG_ENTRIES
import one.meshcore.tools.PacketRate
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.RxLogPacketSummary
import one.meshcore.tools.RxLogStore
import one.meshcore.trace.SavedTracePathStore
import uniffi.mc1_ffi.FfiContactQuery
import uniffi.mc1_ffi.FfiConversationMutationKey
import uniffi.mc1_ffi.FfiDeviceQuery
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiNodeSnapshotQuery
import uniffi.mc1_ffi.FfiRemoteSessionQuery
import uniffi.mc1_ffi.FfiRemoteSessionRow
import uniffi.mc1_ffi.FfiSavedTracePathQuery
import uniffi.mc1_ffi.FfiSessionAction
import uniffi.mc1_ffi.FfiStoreMutation
import uniffi.mc1_ffi.Mc1Runtime
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import uniffi.mc1_store.ConnectionMethodDto as RustConnectionMethod
import uniffi.mc1_store.DebugLogEntryDto as RustDebugLogRow
import uniffi.mc1_store.DeviceDto as RustDeviceRow
import uniffi.mc1_store.LinkPreviewDataDto as RustLinkPreviewRow
import uniffi.mc1_store.MessagePageCursor as RustMessagePageCursor
import uniffi.mc1_store.NodeStatusSnapshotDto as RustNodeSnapshotRow
import uniffi.mc1_store.RecentlyBlockedMessageDto as RustRecentlyBlockedMessageRow
import uniffi.mc1_store.RoomMessageDto as RustRoomMessageRow
import uniffi.mc1_store.RxLogEntryDto as RustRxLogRow
import uniffi.mc1_store.SearchConversationKind as RustSearchConversationKind
import uniffi.mc1_store.TelemetrySnapshotEntryDto as RustTelemetrySnapshotEntry
import uniffi.mc1_store.TextRuleMatch as RustTextRuleMatch
import uniffi.mc1_store.TextRulesKind as RustTextRulesKind
import uniffi.mc1_store.TextRulesOverride as RustTextRulesOverride
import uniffi.mc1_store.TracePathRunDto as RustTracePathRunRow

private const val MILLIS_PER_SECOND = 1_000.0
private const val FLOOD_PATH_LENGTH = 0xFF

fun RustConnectionMethod.toDomain(): ConnectionMethod = when (this) {
    is RustConnectionMethod.Bluetooth -> ConnectionMethod.Bluetooth(peripheralUuid.toMc1Uuid(), displayName)
    is RustConnectionMethod.Wifi -> ConnectionMethod.WiFi(host, port.toInt(), displayName)
}

fun ConnectionMethod.toFfiConnectionMethod(): RustConnectionMethod = when (this) {
    is ConnectionMethod.WiFi -> RustConnectionMethod.Wifi(displayName, host, port.toUShort())
    is ConnectionMethod.Bluetooth -> RustConnectionMethod.Bluetooth(displayName, peripheralUuid.toFfiBytes())
}

fun RustTextRulesOverride.toDomainOverride(): TextRulesPreference.Override = when (this) {
    RustTextRulesOverride.INHERIT -> TextRulesPreference.Override.INHERIT
    RustTextRulesOverride.ON -> TextRulesPreference.Override.ON
    RustTextRulesOverride.OFF -> TextRulesPreference.Override.OFF
}

fun RustDeviceRow.toDomainDto(): DeviceDto = DeviceDto(
    id = id.toMc1Uuid(),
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
    lastConnected = lastConnected,
    lastContactSync = lastContactSync.toLong(),
    isActive = isActive,
    connectionMethods = connectionMethods.map(RustConnectionMethod::toDomain),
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

fun FfiRemoteSessionRow.toDomainDto(): RemoteNodeSessionDto {
    val s = meta.session
    return RemoteNodeSessionDto(
        id = s.id.toMc1Uuid(),
        radioID = s.radioId.toMc1Uuid(),
        publicKey = s.publicKey,
        name = s.name,
        role = RemoteNodeRole.fromRaw(s.role.toInt()) ?: RemoteNodeRole.REPEATER,
        latitude = s.latitude,
        longitude = s.longitude,
        isConnected = isConnected,
        permissionLevel = RoomPermissionLevel.fromRaw(s.permissionLevel.toInt()) ?: RoomPermissionLevel.GUEST,
        unreadCount = s.unreadCount.toInt(),
        notificationLevel = NotificationLevel.fromRaw(s.notificationLevel.toInt()) ?: NotificationLevel.ALL,
        isPinned = s.isPinned,
        neighborCount = s.neighborCount.toInt(),
        lastSyncTimestamp = s.lastSyncTimestamp.toLong(),
        lastConnectedDate = s.lastConnectedDate,
        lastBatteryMillivolts = s.lastBatteryMillivolts?.toInt(),
        lastUptimeSeconds = s.lastUptimeSeconds?.toLong(),
        lastNoiseFloor = s.lastNoiseFloor?.toInt(),
        lastRxAirtimeSeconds = s.lastRxAirtimeSeconds?.toLong(),
        lastMessageDate = s.lastMessageDate,
        textRulesId = s.id.toMc1Uuid(),
        textRulesOverride = meta.textRulesOverride.toDomainOverride(),
    )
}

fun RustRoomMessageRow.toDomainDto(): RoomMessageDto = RoomMessageDto(
    id = id.toMc1Uuid(),
    sessionID = sessionId.toMc1Uuid(),
    authorKeyPrefix = authorKeyPrefix,
    text = text,
    timestamp = timestamp.toLong(),
    createdAt = createdAt,
    isFromSelf = isFromSelf,
    deduplicationKey = deduplicationKey,
    statusRawValue = statusRawValue.toInt(),
    retryAttempt = retryAttempt.toInt(),
    maxRetryAttempts = maxRetryAttempts.toInt(),
    failureSeen = failureSeen,
    authorName = authorName,
    ackCode = ackCode?.toLong(),
    roundTripTime = roundTripTime?.toLong(),
)

fun RustRxLogRow.toDomainEntry(): RxLogEntry = RxLogEntry(
    id = id.toMc1Uuid(),
    radioID = radioId.toMc1Uuid(),
    receivedAtEpochMs = (receivedAt * MILLIS_PER_SECOND).roundToLong(),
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
    channelIndex = channelIndex?.toInt(),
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
    ),
)

private fun RustNodeSnapshotRow.toDomainDto(): NodeStatusSnapshotDto = NodeStatusSnapshotDto(
    id = id.toMc1Uuid(),
    timestamp = timestamp,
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
    telemetryEntries = telemetryEntries?.map {
        TelemetrySnapshotEntry(it.channel.toInt(), it.entryType, it.value)
    },
    latitude = latitude,
    longitude = longitude,
    altitude = altitude,
    selfRadioID = selfRadioId?.toMc1Uuid(),
)

private fun TracePathRunDto.toFfiRow() =
    RustTracePathRunRow(date, endSnr, hopsSNR, id.toFfiBytes(), roundTripMs.toLong(), success)

class RustDiscoveredNodeStore(private val hostProvider: RustRuntimeHostProvider) : DiscoveredNodeStore {
    private fun uniffi.mc1_store.DiscoveredNodeDto.toRecord() = DiscoveredNodeRecord(
        id.toMc1Uuid(), radioId.toMc1Uuid(), publicKey, name, typeRawValue.toInt(), lastHeard.toLong(),
        lastAdvertTimestamp.toLong(), latitude, longitude, outPathLength.toInt(), outPath,
        inboundHopCount?.toInt(), inboundHopAdvertTimestamp?.toLong(),
    )

    override fun observeByRadio(radioID: Uuid): Flow<List<DiscoveredNodeRecord>> = radioID.toFfiBytes().let { rb ->
        hostProvider.observeDistinct({ it.contacts }) { rt -> rt.fetchDiscoveredNodes(rb).map { it.toRecord() } }
    }

    override suspend fun list(radioID: Uuid): List<DiscoveredNodeRecord> = hostProvider.io { rt ->
        rt.fetchDiscoveredNodes(radioID.toFfiBytes()).map { it.toRecord() }
    }

    override suspend fun clear(radioID: Uuid) =
        hostProvider.mutate(FfiStoreMutation.ClearDiscoveredNodes(radioID.toFfiBytes()))
    override suspend fun remove(radioID: Uuid, publicKey: ByteArray) =
        hostProvider.mutate(FfiStoreMutation.DeleteDiscoveredNode(radioID.toFfiBytes(), publicKey))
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
        val radioBytes = radioID.toFfiBytes()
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
                                    rt.fetchRxLogEntries(radioBytes, limit.toUInt(), 0u).map { it.toDomainEntry() }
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

    private fun observeRadioPacketsPerMinute(
        radioID: Uuid,
        nowMsProvider: () -> Long,
        windowMs: Long,
        decayTickMs: Long,
    ): Flow<Int> = channelFlow {
        val entries = ArrayDeque<Pair<Uuid, Long>>()
        val seenIds = HashSet<Uuid>()
        val stateLock = Mutex()
        var lastEmitted = -1
        var decayJob: Job? = null

        suspend fun emitCurrentRateLocked() {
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

        fun ensureDecayLoopLocked() {
            if (decayJob?.isActive == true || entries.isEmpty()) return
            decayJob = launch {
                while (isActive) {
                    delay(decayTickMs)
                    val empty = stateLock.withLock {
                        emitCurrentRateLocked()
                        entries.isEmpty()
                    }
                    if (empty) break
                }
            }
        }

        fun recordLocked(item: RxLogEntry, cutoff: Long): Boolean {
            if (item.receivedAtEpochMs < cutoff || !seenIds.add(item.id)) return false
            entries.addLast(item.id to item.receivedAtEpochMs)
            return true
        }

        observeRadioStream(radioID, defaultLimit).collect { batch ->
            stateLock.withLock {
                val cutoff = nowMsProvider() - windowMs
                when (batch) {
                    is RxLogStreamBatch.Reset -> {
                        entries.clear()
                        seenIds.clear()
                        for (item in batch.snapshot.asReversed()) recordLocked(item, cutoff)
                        for (item in batch.buffered) recordLocked(item, cutoff)
                        emitCurrentRateLocked()
                        ensureDecayLoopLocked()
                    }
                    is RxLogStreamBatch.Live -> {
                        var added = false
                        for (item in batch.entries) {
                            if (recordLocked(item, cutoff)) added = true
                        }
                        if (added) {
                            emitCurrentRateLocked()
                            ensureDecayLoopLocked()
                        }
                    }
                }
            }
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
            val radioBytes = radioID.toFfiBytes()
            val offsetUInt = offset.coerceAtLeast(0).toUInt()
            emitAll(
                host.dirtyEpochs
                    .map { it.rxLog }
                    .distinctUntilChanged()
                    .mapLatest {
                        host.runBlockingIo { rt ->
                            rt.fetchRxLogEntries(radioBytes, cappedLimit.toUInt(), offsetUInt)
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
                radioID.toFfiBytes(),
                limit.coerceAtLeast(0).toUInt(),
                offset.coerceAtLeast(0).toUInt(),
            ).map { it.toDomainEntry() }
        }
        if (!hasExternalRadioSource) trackedRadioId.value = radioID
        return entries
    }

    override suspend fun clear(radioID: Uuid) =
        hostProvider.mutate(FfiStoreMutation.ClearRxLogEntries(radioID.toFfiBytes()))

    private companion object {
        const val SNAPSHOT_STOP_TIMEOUT_MS = 5_000L
        const val MS_PER_MINUTE = 60_000.0
        const val PACKET_RATE_DECAY_TICK_MS = 1_000L
        val EMPTY_SNAPSHOT: StateFlow<List<RxLogEntry>> = MutableStateFlow<List<RxLogEntry>>(emptyList()).asStateFlow()
    }
}

class RustNodeSnapshotStore(private val hostProvider: RustRuntimeHostProvider) : NodeSnapshotStore {
    override suspend fun fetchSelfTelemetry(radioID: Uuid, nodePublicKey: ByteArray) = hostProvider.io { rt ->
        rt.fetchNodeStatusSnapshots(FfiNodeSnapshotQuery.SelfTelemetry(radioID.toFfiBytes(), nodePublicKey))
            .map { it.toDomainDto() }
    }

    override suspend fun fetchSnapshots(nodePublicKey: ByteArray, since: Double?) = hostProvider.io { rt ->
        rt.fetchNodeStatusSnapshots(FfiNodeSnapshotQuery.History(nodePublicKey, since)).map { it.toDomainDto() }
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
        deviceID: Uuid,
        radioID: Uuid,
        nodePublicKey: ByteArray,
        telemetry: List<TelemetrySnapshotEntry>?,
        location: NodeLocationFix?,
    ) {
        val host = hostProvider.awaitHost()
        host.applyMutation(
            FfiStoreMutation.RecordSelfTelemetrySnapshot(
                deviceID.toFfiBytes(),
                radioID.toFfiBytes(),
                nodePublicKey,
                telemetry?.map { RustTelemetrySnapshotEntry(it.channel.toLong(), it.type, it.value) },
                location?.latitude,
                location?.longitude,
                location?.altitude,
                host.nowUnixSecs().toDouble(),
            ),
        )
    }

    override suspend fun deleteSnapshotsOlderThan(cutoff: Double) =
        hostProvider.mutate(FfiStoreMutation.PruneNodeStatusSnapshots(cutoff))
}

@Suppress("TooManyFunctions")
class RustRoomReadStore(
    private val hostProvider: RustRuntimeHostProvider,
    private val radioIdProvider: (() -> Uuid)? = null,
) : RoomReadStore,
    RoomStore,
    RemoteNodeStore {
    private fun requireRadioId(): Uuid =
        requireNotNull(radioIdProvider) { "RustRoomReadStore requires radioIdProvider for session-scoped queries" }()

    override suspend fun fetchSession(id: Uuid): RemoteNodeSessionDto? = fetchSessionById(id)

    override suspend fun fetchSessionById(sessionID: Uuid): RemoteNodeSessionDto? = hostProvider.io {
        it.fetchRemoteNodeSessions(FfiRemoteSessionQuery.ById(sessionID.toFfiBytes())).firstOrNull()?.toDomainDto()
    }

    override suspend fun fetchSessions(radioID: Uuid): List<RemoteNodeSessionDto> = hostProvider.io { rt ->
        rt.fetchRemoteNodeSessions(FfiRemoteSessionQuery.ByRadio(radioID.toFfiBytes(), connectedOnly = false))
            .map { it.toDomainDto() }
    }

    override suspend fun fetchSessionsByRadioId(radioID: Uuid): List<RemoteNodeSessionDto> = fetchSessions(radioID)

    override suspend fun fetchSessionByPublicKey(publicKey: ByteArray): RemoteNodeSessionDto? =
        fetchSessionByPublicKey(requireRadioId(), publicKey)

    override suspend fun fetchSessionByPublicKey(radioID: Uuid, publicKey: ByteArray): RemoteNodeSessionDto? =
        hostProvider.io {
            it.fetchRemoteNodeSessions(FfiRemoteSessionQuery.ByPublicKey(radioID.toFfiBytes(), publicKey))
                .firstOrNull()?.toDomainDto()
        }

    override suspend fun fetchSessionByPrefix(prefix: ByteArray): RemoteNodeSessionDto? =
        fetchSessionByPrefix(requireRadioId(), prefix)

    override suspend fun fetchSessionByPrefix(radioID: Uuid, prefix: ByteArray): RemoteNodeSessionDto? =
        hostProvider.io {
            it.fetchRemoteNodeSessions(FfiRemoteSessionQuery.ByPublicKeyPrefix(radioID.toFfiBytes(), prefix))
                .firstOrNull()?.toDomainDto()
        }

    override suspend fun fetchConnectedSessions(): List<RemoteNodeSessionDto> = fetchConnectedSessions(requireRadioId())

    override suspend fun fetchConnectedSessions(radioID: Uuid): List<RemoteNodeSessionDto> = hostProvider.io { rt ->
        rt.fetchRemoteNodeSessions(FfiRemoteSessionQuery.ByRadio(radioID.toFfiBytes(), connectedOnly = true))
            .map { it.toDomainDto() }
    }

    override suspend fun fetchRoomMessage(id: Uuid): RoomMessageDto? =
        hostProvider.io { it.fetchRoomMessageById(id.toFfiBytes())?.toDomainDto() }

    override suspend fun fetchRoomMessages(sessionID: Uuid): List<RoomMessageDto> =
        fetchRoomMessages(requireRadioId(), sessionID)

    override suspend fun fetchRoomMessages(
        radioID: Uuid,
        sessionID: Uuid,
        limit: Int?,
        offset: Int?,
    ): List<RoomMessageDto> = hostProvider.io { rt ->
        rt.fetchRoomMessages(
            radioID.toFfiBytes(),
            sessionID.toFfiBytes(),
            limit?.coerceAtLeast(0)?.toUInt(),
            offset?.coerceAtLeast(0)?.toUInt(),
        ).map { it.toDomainDto() }
    }

    override suspend fun fetchLatestRoomMessages(sessionID: Uuid, limit: Int): List<RoomMessageDto> =
        fetchLatestRoomMessages(requireRadioId(), sessionID, limit)

    override suspend fun fetchLatestRoomMessages(radioID: Uuid, sessionID: Uuid, limit: Int): List<RoomMessageDto> =
        if (limit <= 0) {
            emptyList()
        } else {
            hostProvider.io { rt ->
                rt.fetchRoomMessagesNewest(
                    radioID.toFfiBytes(),
                    sessionID.toFfiBytes(),
                    limit.toUInt(),
                ).map { it.toDomainDto() }.asReversed()
            }
        }

    override suspend fun fetchRoomMessagesOlderThan(
        radioID: Uuid,
        sessionID: Uuid,
        before: RoomMessageDto,
        limit: Int,
    ): List<RoomMessageDto> =
        fetchRoomMessagesOlderThan(radioID, sessionID, before.timestamp, before.createdAt, before.id, limit)

    override suspend fun fetchRoomMessagesOlderThan(
        sessionID: Uuid,
        timestamp: Long,
        createdAt: Double,
        id: Uuid,
        limit: Int,
    ): List<RoomMessageDto> = fetchRoomMessagesOlderThan(requireRadioId(), sessionID, timestamp, createdAt, id, limit)

    override suspend fun markOfflineRoomViewed(sessionID: Uuid) {
        resetRoomUnreadCount(sessionID)
        markFailedSendsSeen(sessionID)
    }

    override suspend fun searchRoomMessages(
        radioID: Uuid,
        sessionID: Uuid,
        query: ChatSearchQuery,
        limit: Int,
    ): List<ConversationSearchHit> =
        hostProvider.searchConversation(roomConversationKey(radioID.toFfiBytes(), sessionID), query, limit)

    override suspend fun fetchRoomMessagesOlderThan(
        radioID: Uuid,
        sessionID: Uuid,
        beforeTimestamp: Long,
        beforeCreatedAt: Double,
        beforeId: Uuid,
        limit: Int,
    ): List<RoomMessageDto> = if (limit <= 0) {
        emptyList()
    } else {
        hostProvider.io { rt ->
            val cursor = RustMessagePageCursor(
                beforeCreatedAt,
                beforeTimestamp.coerceAtLeast(0L).toUInt(),
                beforeCreatedAt,
                beforeId.toFfiBytes(),
            )
            rt.fetchRoomMessagesBefore(
                radioID.toFfiBytes(),
                sessionID.toFfiBytes(),
                cursor,
                limit.toUInt(),
            ).map { it.toDomainDto() }.asReversed()
        }
    }

    override suspend fun resetRoomUnreadCount(sessionID: Uuid) = hostProvider.mutate(
        FfiStoreMutation.ClearConversationUnread(RustSearchConversationKind.ROOM, sessionID.toFfiBytes()),
    )

    override suspend fun markFailedSendsSeen(sessionID: Uuid) = hostProvider.mutate(
        FfiStoreMutation.MarkFailedSendsSeen(FfiConversationMutationKey.Room(sessionID.toFfiBytes())),
    )

    override suspend fun markSessionDisconnected(sessionID: Uuid) =
        hostProvider.mutate(FfiStoreMutation.MarkSessionDisconnected(sessionID.toFfiBytes()))

    override suspend fun disconnectAllSessions(radioID: Uuid) =
        hostProvider.mutate(FfiStoreMutation.DisconnectRadioSessions(radioID.toFfiBytes()))

    override suspend fun findContactNameByKeyPrefix(keyPrefix: ByteArray): String? = hostProvider.io {
        val c = it.fetchContact(FfiContactQuery.ByPublicKeyPrefix(requireRadioId().toFfiBytes(), keyPrefix))?.contact
            ?: return@io null
        c.nickname?.takeIf { n -> n.isNotBlank() } ?: c.name
    }

    override suspend fun contactFloodRouted(radioID: Uuid, publicKey: ByteArray): Boolean? =
        fetchContact(radioID, publicKey)?.let { it.outPathLength == FLOOD_PATH_LENGTH }

    override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = hostProvider.io {
        it.fetchContact(FfiContactQuery.ByPublicKey(radioID.toFfiBytes(), publicKey))?.toDomainDto()
    }
}

class RustDeviceStore(private val hostProvider: RustRuntimeHostProvider) {
    fun observeDevices(): Flow<List<DeviceDto>> =
        hostProvider.observeDistinct({ it.devices }) { rt -> rt.fetchDevices().map { it.toDomainDto() } }

    suspend fun fetchDevices(): List<DeviceDto> = hostProvider.io { rt -> rt.fetchDevices().map { it.toDomainDto() } }
    suspend fun fetchDeviceById(id: Uuid): DeviceDto? =
        hostProvider.io { it.fetchDevice(FfiDeviceQuery.ById(id.toFfiBytes()))?.toDomainDto() }
    suspend fun fetchDeviceByRadioId(radioID: Uuid): DeviceDto? =
        hostProvider.io { it.fetchDevice(FfiDeviceQuery.ByRadioId(radioID.toFfiBytes()))?.toDomainDto() }
    suspend fun fetchActiveDevice(): DeviceDto? =
        hostProvider.io { it.fetchDevice(FfiDeviceQuery.Active)?.toDomainDto() }
    suspend fun updateOcvSettings(deviceID: Uuid, preset: String, customArray: String?) =
        hostProvider.mutate(FfiStoreMutation.UpdateDeviceOcv(deviceID.toFfiBytes(), preset, customArray))
    suspend fun updateWifiEndpoint(deviceID: Uuid, hostAddress: String, port: Int, displayName: String? = null) =
        hostProvider.mutate(
            FfiStoreMutation.UpdateDeviceWifiEndpoint(
                deviceID.toFfiBytes(),
                hostAddress,
                port.coerceIn(0, UShort.MAX_VALUE.toInt()).toUShort(),
                displayName,
            ),
        )
    suspend fun addKnownRegion(radioID: Uuid, region: String) =
        hostProvider.mutate(FfiStoreMutation.AddKnownRegion(radioID.toFfiBytes(), region))
    suspend fun removeKnownRegion(radioID: Uuid, region: String) =
        hostProvider.mutate(FfiStoreMutation.RemoveKnownRegion(radioID.toFfiBytes(), region))
    suspend fun demoteToGhost(deviceID: Uuid) =
        hostProvider.mutate(FfiStoreMutation.DemoteDeviceToGhost(deviceID.toFfiBytes()))
    suspend fun deleteDevice(deviceID: Uuid) = hostProvider.mutate(FfiStoreMutation.DeleteDevice(deviceID.toFfiBytes()))
    suspend fun updatePreRepeatSettings(
        deviceID: Uuid,
        frequency: Long?,
        bandwidth: Long?,
        spreadingFactor: Int?,
        codingRate: Int?,
    ) = hostProvider.mutate(
        FfiStoreMutation.UpdateDevicePreRepeatParams(
            deviceID.toFfiBytes(),
            frequency?.coerceIn(0L, UInt.MAX_VALUE.toLong())?.toUInt(),
            bandwidth?.coerceIn(0L, UInt.MAX_VALUE.toLong())?.toUInt(),
            spreadingFactor?.coerceIn(0, UByte.MAX_VALUE.toInt())?.toUByte(),
            codingRate?.coerceIn(0, UByte.MAX_VALUE.toInt())?.toUByte(),
        ),
    )
}

class RustTextRulesRepository(private val hostProvider: RustRuntimeHostProvider) {
    internal var onDecodeWarning: (String) -> Unit = { System.err.println(it) }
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
                    r.arrivedAt, r.body, r.sender, r.conversationName, r.radioName, match, r.contactId?.toMc1Uuid(),
                )
            }
        }

    suspend fun setPreference(preference: TextRulesPreference?) = hostProvider.awaitHost().dispatch(
        FfiSessionAction.SetTextRulesPreference(preference?.toFfiPreference()),
    )

    suspend fun conversations(kind: TextRulesPreference.Kind? = null): List<TextRulesPreference.Conversation> =
        hostProvider.io { rt ->
            rt.fetchTextRulesConversations(kind?.toFfiKind()).map { c ->
                val domainKind = when (c.kind) {
                    RustTextRulesKind.PUBLIC_CHANNEL -> TextRulesPreference.Kind.PUBLIC_CHANNEL
                    RustTextRulesKind.HASHTAG_CHANNEL -> TextRulesPreference.Kind.HASHTAG_CHANNEL
                    RustTextRulesKind.PRIVATE_CHANNEL -> TextRulesPreference.Kind.PRIVATE_CHANNEL
                    RustTextRulesKind.DIRECT_MESSAGE -> TextRulesPreference.Kind.DIRECT_MESSAGE
                    RustTextRulesKind.ROOM -> TextRulesPreference.Kind.ROOM
                }
                TextRulesPreference.Conversation(
                    TextRulesPreference.Key(c.key.radioId.toMc1Uuid(), c.key.conversationId.toMc1Uuid()),
                    domainKind,
                    c.name,
                    c.radioName,
                    c.textRulesOverride.toDomainOverride(),
                )
            }
        }

    suspend fun setOverride(
        kind: TextRulesPreference.Kind,
        key: TextRulesPreference.Key,
        choice: TextRulesPreference.Override,
    ) = hostProvider.mutate(
        FfiStoreMutation.SetTextRulesOverride(
            key.radioId.toFfiBytes(),
            key.conversationId.toFfiBytes(),
            kind.toFfiKind(),
            when (choice) {
                TextRulesPreference.Override.INHERIT -> RustTextRulesOverride.INHERIT
                TextRulesPreference.Override.ON -> RustTextRulesOverride.ON
                TextRulesPreference.Override.OFF -> RustTextRulesOverride.OFF
            },
        ),
    )

    suspend fun hasRecentlyBlocked(identity: RecentlyBlockedMessageDto.Identity): Boolean = hostProvider.io { rt ->
        rt.hasRecentlyBlockedIdentity(
            identity.radioId.toFfiBytes(),
            identity.conversationId?.toFfiBytes(),
            identity.senderPrefix,
            identity.senderTimestamp.coerceAtLeast(0L).toUInt(),
            identity.textType?.toUByte(),
            identity.wireText,
        )
    }

    suspend fun hasRecentlyBlockedMessages(radioID: Uuid, conversationID: Uuid): Boolean = hostProvider.io {
        it.hasRecentlyBlockedMessages(radioID.toFfiBytes(), conversationID.toFfiBytes())
    }

    suspend fun recordRecentlyBlocked(entry: RecentlyBlockedMessageDto) = hostProvider.mutate(
        FfiStoreMutation.RecordRecentlyBlockedMessage(
            RustRecentlyBlockedMessageRow(
                entry.id.toFfiBytes(),
                entry.identity.radioId.toFfiBytes(),
                entry.identity.conversationId?.toFfiBytes(),
                entry.identity.senderPrefix,
                entry.identity.senderTimestamp.coerceAtLeast(0L).toUInt(),
                entry.identity.textType?.toUByte(),
                entry.identity.wireText,
                entry.arrivedAt,
                entry.body,
                entry.sender,
                entry.conversationName,
                entry.radioName,
                RustTextRuleMatch(
                    rule = entry.match.rule.toFfiRule(),
                    bodyHighlights = entry.match.bodyHighlights.mapNotNull { h ->
                        utf16HighlightToUtf8Span(entry.body, h)
                    },
                    senderHighlights = entry.sender?.let { sender ->
                        entry.match.senderHighlights.mapNotNull { h ->
                            utf16HighlightToUtf8Span(sender, h)
                        }
                    }.orEmpty(),
                ),
                entry.contactId?.toFfiBytes(),
            ),
        ),
    )
}

private suspend fun RustRuntimeHostProvider.applyBestEffort(mutation: FfiStoreMutation) {
    try {
        awaitHost().applyMutation(mutation)
    } catch (_: FfiException.InvalidState) {
    } catch (_: FfiException.Closed) {
    }
}

class RustDebugLogStore(private val hostProvider: RustRuntimeHostProvider) : DebugLogStore {
    override suspend fun saveDebugLogEntries(entries: List<DebugLogEntryDto>) {
        if (entries.isEmpty()) return
        hostProvider.applyBestEffort(
            FfiStoreMutation.SaveDebugLogEntries(
                entries.map {
                    RustDebugLogRow(
                        it.id.toFfiBytes(),
                        it.timestamp / MILLIS_PER_SECOND,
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
                        (e.timestamp * MILLIS_PER_SECOND).roundToLong(),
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
        FfiStoreMutation.PruneDebugLogEntries(olderThanMillis / MILLIS_PER_SECOND, keepCount.coerceAtLeast(0).toUInt()),
    )

    override suspend fun clearDebugLogEntries() = hostProvider.applyBestEffort(FfiStoreMutation.ClearDebugLogEntries)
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
                    p.fetchedAt,
                )
            }
        }
    } catch (_: FfiException.Closed) {
        null
    }

    override suspend fun saveLinkPreview(data: LinkPreviewData) = hostProvider.applyBestEffort(
        FfiStoreMutation.SaveLinkPreview(
            RustLinkPreviewRow(
                data.url,
                data.title,
                data.imageBytes,
                data.iconBytes,
                data.imageWidth?.toLong(),
                data.imageHeight?.toLong(),
                data.fetchedAtEpochSeconds,
            ),
        ),
    )

    override suspend fun pruneLinkPreviews(olderThanEpochSeconds: Double, maxRows: Int) = hostProvider.applyBestEffort(
        FfiStoreMutation.PruneLinkPreviews(olderThanEpochSeconds, maxRows.coerceAtLeast(0).toUInt()),
    )

    suspend fun clearAll() = hostProvider.applyBestEffort(FfiStoreMutation.ClearLinkPreviews)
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
        hashSize.toInt(),
        createdDate,
        runs.map {
            TracePathRunDto(it.id.toMc1Uuid(), it.date, it.success, it.roundTripMs.toInt(), it.hopsSnr, it.endSnr)
        },
    )

    override suspend fun fetchSavedTracePaths(radioID: Uuid): List<SavedTracePathDto> = hostProvider.io { rt ->
        rt.fetchSavedTracePaths(FfiSavedTracePathQuery.ByRadio(radioID.toFfiBytes())).map { it.toDomain() }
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
        val pathId = newId()
        val createdDate = now()
        hostProvider.mutate(
            FfiStoreMutation.CreateSavedTracePath(
                pathId.toFfiBytes(),
                radioID.toFfiBytes(),
                name,
                pathBytes,
                hashSize.toLong(),
                createdDate,
                initialRun?.toFfiRow(),
            ),
        )
        return SavedTracePathDto(pathId, radioID, name, pathBytes, hashSize, createdDate, listOfNotNull(initialRun))
    }

    override suspend fun updateSavedTracePathName(id: Uuid, name: String) =
        hostProvider.mutate(FfiStoreMutation.RenameSavedTracePath(id.toFfiBytes(), name))

    override suspend fun deleteSavedTracePath(id: Uuid) =
        hostProvider.mutate(FfiStoreMutation.DeleteSavedTracePath(id.toFfiBytes()))

    override suspend fun appendTracePathRun(pathID: Uuid, run: TracePathRunDto) =
        hostProvider.mutate(FfiStoreMutation.AppendTracePathRun(pathID.toFfiBytes(), run.toFfiRow()))
}

class RustBlockedChannelSenderStore(private val hostProvider: RustRuntimeHostProvider) : BlockedChannelSenderStore {
    override suspend fun save(sender: BlockedChannelSenderDto) = hostProvider.mutate(
        FfiStoreMutation.SaveBlockedChannelSender(
            sender.id.toFfiBytes(),
            sender.radioID.toFfiBytes(),
            sender.name,
            sender.dateBlocked,
        ),
    )

    override suspend fun delete(radioID: Uuid, name: String) =
        hostProvider.mutate(FfiStoreMutation.DeleteBlockedChannelSender(radioID.toFfiBytes(), name))

    override suspend fun list(radioID: Uuid): List<BlockedChannelSenderDto> = hostProvider.io { rt ->
        rt.fetchBlockedChannelSenders(radioID.toFfiBytes()).map {
            BlockedChannelSenderDto(it.id.toMc1Uuid(), it.name, it.radioId.toMc1Uuid(), it.dateBlocked)
        }
    }

    suspend fun deleteChannelMessagesFromSender(radioID: Uuid, senderName: String) =
        hostProvider.mutate(FfiStoreMutation.DeleteChannelMessagesFromSender(radioID.toFfiBytes(), senderName))
}

class RustUnreadCountsStore(private val hostProvider: RustRuntimeHostProvider) {
    suspend fun totals(radioID: Uuid): UnreadCounts = hostProvider.io {
        it.getTotalUnreadCounts(radioID.toFfiBytes()).let { u ->
            UnreadCounts(u.contacts.toInt(), u.channels.toInt(), u.rooms.toInt())
        }
    }
}

internal suspend fun <T> RustRuntimeHostProvider.io(block: (Mc1Runtime) -> T): T = awaitHost().runBlockingIo(block)
internal suspend fun RustRuntimeHostProvider.mutate(mutation: FfiStoreMutation) = awaitHost().applyMutation(mutation)
