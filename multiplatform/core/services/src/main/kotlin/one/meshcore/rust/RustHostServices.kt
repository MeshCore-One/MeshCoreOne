@file:Suppress("TooManyFunctions")

package one.meshcore.rust

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.meshcore.backup.CHANNEL_DATA_MIN_FIRMWARE_VERSION
import one.meshcore.backup.MessageDto
import one.meshcore.channel.ChannelService
import one.meshcore.channel.ChannelSlotOccupantChanged
import one.meshcore.channel.ChannelStore
import one.meshcore.chat.ActiveConversation
import one.meshcore.chat.ChannelMessageNotice
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatCoordinatorRegistry
import one.meshcore.chat.ChatPrewarmRefresher
import one.meshcore.chat.ChatThreadStore
import one.meshcore.chat.Conversation
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.DMSendBudget
import one.meshcore.chat.EnvInputs
import one.meshcore.chat.IncomingMessageEvent
import one.meshcore.chat.MessageService
import one.meshcore.chat.MessageServiceIdentity
import one.meshcore.chat.MessageStatusEvent
import one.meshcore.chat.MessageStore
import one.meshcore.chat.ResolvedChannel
import one.meshcore.chat.ResolvedContact
import one.meshcore.chat.RoomMessageNotice
import one.meshcore.chat.notifyHeardRepeatRecorded
import one.meshcore.chat.notifyMessagesRegionUpdated
import one.meshcore.chat.notifyReactionCommitted
import one.meshcore.chat.notifyReactionDeleted
import one.meshcore.chat.notifyReactionStatusResolved
import one.meshcore.chat.pathdetail.loadContacts
import one.meshcore.chat.reactions.MessageServiceReactionSender
import one.meshcore.chat.reactions.ReactionService
import one.meshcore.chat.reactions.ReactionStore
import one.meshcore.chat.text.MentionUtilities
import one.meshcore.connection.DevicePlatform
import one.meshcore.contact.BlockedChannelSenderService
import one.meshcore.contact.ChannelMessageDeleting
import one.meshcore.contact.ContactCleanupCoordinator
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactServiceCollaborators
import one.meshcore.contact.ContactServiceEdges
import one.meshcore.contact.ContactServiceEvent
import one.meshcore.contact.ContactStore
import one.meshcore.contact.ContactSyncCoordinator
import one.meshcore.contact.NotifierContactNotificationCleanup
import one.meshcore.contact.PrefixMatch
import one.meshcore.contact.RemoteNodeServiceSessionCleanup
import one.meshcore.contact.clearNodeStorageFull
import one.meshcore.contact.displayName
import one.meshcore.contact.getContactByID
import one.meshcore.contact.notifyNodeStorageFull
import one.meshcore.contact.removeContact
import one.meshcore.di.ListInvalidationBus
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.DiscoverResponse
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.meshcore.TraceInfo
import one.meshcore.meshcore.TraceNode
import one.meshcore.meshcore.TraceObservation
import one.meshcore.meshcore.TraceSentInfo
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.meshcore.toImmutableBytesOrNull
import one.meshcore.model.ContactType
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.removeDeliveredForRoom
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.remotenode.NodeCliCoordinator
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.remotenode.NodeSnapshotService
import one.meshcore.remotenode.NodeSnapshotStore
import one.meshcore.remotenode.RemoteAdminTargetStore
import one.meshcore.remotenode.RemoteNodeEvent
import one.meshcore.remotenode.RemoteNodeService
import one.meshcore.remotenode.RepeaterAdminEdges
import one.meshcore.remotenode.RepeaterAdminService
import one.meshcore.remotenode.SensorAdminService
import one.meshcore.remotenode.requestRemoteTelemetry
import one.meshcore.remotenode.toDomainLpp
import one.meshcore.room.RoomAdminService
import one.meshcore.room.RoomLeavingConversationListStore
import one.meshcore.room.RoomMembershipStore
import one.meshcore.room.RoomServerEdges
import one.meshcore.room.RoomServerEvent
import one.meshcore.room.RoomServerService
import one.meshcore.room.fetchSession
import one.meshcore.rust.ffi.toFfiRadioId
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.stores.RustBlockedChannelSenderStore
import one.meshcore.rust.stores.RustChatThreadStore
import one.meshcore.rust.stores.RustContactStore
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.rust.stores.RustMessageStore
import one.meshcore.rust.stores.RustNodeSnapshotStore
import one.meshcore.rust.stores.RustReactionStore
import one.meshcore.rust.stores.RustRemoteAdminTargetStore
import one.meshcore.rust.stores.RustRoomMembershipStore
import one.meshcore.rust.stores.toDomain
import one.meshcore.rust.stores.toDomainDto
import one.meshcore.rust.stores.toFfi
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.CommandAuditLogger
import one.meshcore.settings.DebugLogRetention
import one.meshcore.settings.DebugLogStore
import one.meshcore.settings.NodeConfigService
import one.meshcore.settings.PersistentLogger
import one.meshcore.settings.RadioWifiStateStore
import one.meshcore.settings.SettingsService
import one.meshcore.textrules.TextRulesStore
import one.meshcore.tools.NoiseFloorReading
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.RxPacketPulse
import one.meshcore.tools.newNoiseFloorReadingId
import one.meshcore.trace.TraceHashWidth
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.PushEvent
import uniffi.mc1_app.RadioCapabilities
import uniffi.mc1_app.SyncPhaseStatus
import uniffi.mc1_app.TraceExecutionMode
import uniffi.mc1_app.TraceExecutionOutput
import uniffi.mc1_ffi.FfiRadioWrite
import uniffi.mc1_ffi.FfiSessionAction
import uniffi.mc1_codecs.ContactType as RustContactType
import uniffi.mc1_codecs.TraceHopEntry as RustTraceHopEntry

private const val MILLIS_PER_SECOND = 1_000.0
private const val SNR_QUARTER_DB_SCALE = 4.0
private const val SNAPSHOT_RETENTION_SECONDS = 365.0 * 24.0 * 60.0 * 60.0
private const val FLOOD_PATH_LENGTH = 0xFF

data class ConnectedRadioIdentity(
    val radioId: Uuid,
    val selfPublicKey: ByteArray,
    val selfNodeName: String,
    val maxContacts: Int = 0,
    val maxChannels: Int = 0,
    val firmwareVersion: Int = 0,
    val devicePlatform: DevicePlatform = DevicePlatform.UNKNOWN,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ConnectedRadioIdentity) return false
        return radioId == other.radioId &&
            selfPublicKey.contentEquals(other.selfPublicKey) &&
            selfNodeName == other.selfNodeName &&
            maxContacts == other.maxContacts &&
            maxChannels == other.maxChannels &&
            firmwareVersion == other.firmwareVersion &&
            devicePlatform == other.devicePlatform
    }

    override fun hashCode(): Int {
        var result = radioId.hashCode()
        result = 31 * result + selfPublicKey.contentHashCode()
        result = 31 * result + selfNodeName.hashCode()
        result = 31 * result + maxContacts
        result = 31 * result + maxChannels
        result = 31 * result + firmwareVersion
        result = 31 * result + devicePlatform.hashCode()
        return result
    }
}

data class HostServicesRuntime(
    val scope: CoroutineScope,
    val nowEpochSeconds: () -> Double,
    val nodeSnapshotStore: NodeSnapshotStore? = null,
    val isInForeground: suspend () -> Boolean = { true },
    val newMessageId: () -> Uuid = Uuid::random,
)

data class ChatIngestCallbacks(
    val warmConversationPreviews: suspend (Conversation) -> Unit = {},
    val envInputs: suspend () -> EnvInputs = { EnvInputs.DEFAULT },
    val unknownSenderLabel: suspend () -> String = { "" },
    val roomNameFallback: suspend () -> String = { "" },
)

class RustHostServices(
    val host: RustRuntimeHost,
    internal val runtime: HostServicesRuntime,
    internal val deviceStore: RustDeviceStore = RustDeviceStore(RustRuntimeHostProvider { host }),
    val nodeSnapshotStore: NodeSnapshotStore =
        runtime.nodeSnapshotStore ?: RustNodeSnapshotStore(RustRuntimeHostProvider { host }),
    internal val preferences: PreferencesStore? = null,
    internal val nodePasswordStore: NodePasswordStore = InMemoryNodePasswordStore(),
    internal val radioWifiStateStore: RadioWifiStateStore? = null,
    internal val debugLogStore: DebugLogStore? = null,
    internal val textRulesStore: TextRulesStore? = null,
    internal val activeConversation: ActiveConversation = ActiveConversation.None,
    internal val notificationCoordinator: NotificationCoordinator? = null,
    internal val activePartition: ActivePartitionTracker? = null,
    internal val listInvalidationBus: ListInvalidationBus? = null,
    internal val slotOccupantChanged: ChannelSlotOccupantChanged? = null,
    internal val chatIngest: ChatIngestCallbacks = ChatIngestCallbacks(),
    internal val onDeviceSynced: suspend () -> Unit = {},
    private val shouldNotifySyncCompleted: () -> Boolean = { true },
) {
    internal val hostProvider = RustRuntimeHostProvider { host }
    private val hostJob = SupervisorJob(runtime.scope.coroutineContext[Job])
    val scope = CoroutineScope(runtime.scope.coroutineContext + hostJob)
    private val sessionMutex = Mutex()

    private val sessionIdentityOverride = MutableStateFlow<ConnectedRadioIdentity?>(null)
    private val sessionDeactivated = MutableStateFlow(false)

    @Volatile
    private var engineReadyInStream = host.connectionState.value is EngineConnectionState.Ready

    val activeIdentity: StateFlow<ConnectedRadioIdentity?> = combine(
        host.connectionState,
        sessionIdentityOverride,
        sessionDeactivated,
    ) { conn, override, deactivated ->
        if (deactivated) null else resolveIdentity(conn, override)
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = resolveIdentity(host.connectionState.value, sessionIdentityOverride.value),
    )

    private fun currentIdentity(): ConnectedRadioIdentity? = if (sessionDeactivated.value) {
        null
    } else {
        resolveIdentity(host.connectionState.value, sessionIdentityOverride.value)
    }

    val activeRadioId: Uuid? get() = currentIdentity()?.radioId

    val selfPublicKey: ByteArray get() = currentIdentity()?.selfPublicKey ?: ByteArray(0)
    val maxContacts: Int get() = currentIdentity()?.maxContacts ?: 0
    val supportsChannelData: Boolean
        get() = (currentIdentity()?.firmwareVersion ?: 0) >= CHANNEL_DATA_MIN_FIRMWARE_VERSION
    val devicePlatform: DevicePlatform
        get() = currentIdentity()?.devicePlatform ?: DevicePlatform.UNKNOWN

    internal val connectionLogger = PersistentLogger(scope, category = "AndroidRadioTransport")
    internal val syncLogger = PersistentLogger(scope, category = "SyncCoordinator")

    val batteryEvents: Flow<BatteryInfo> = host.events.mapNotNull {
        (it as? PushEvent.MeshBattery)?.v1?.toDomain()
    }
    val traceEvents: Flow<TraceObservation> = host.events.mapNotNull { ev ->
        when (ev) {
            is PushEvent.MeshTraceData -> TraceObservation.Data(ev.v1.toDomain())
            is PushEvent.TraceSnrObserved ->
                TraceObservation.Snr(ev.tag.toLong(), ev.localSnr, ev.remoteSnr)
            else -> null
        }
    }
    val discoverEvents: Flow<DiscoverResponse> = host.events.mapNotNull { ev ->
        val r = (ev as? PushEvent.MeshDiscoverResponse)?.v1 ?: return@mapNotNull null
        DiscoverResponse(
            r.nodeType.toRawInt(),
            r.snrInQuarterDb.toDouble() / SNR_QUARTER_DB_SCALE,
            r.snrQuarterDb.toDouble() / SNR_QUARTER_DB_SCALE,
            r.rssi.toInt(),
            r.pathLength.toInt(),
            r.tag.toImmutableBytes(),
            r.publicKey.toImmutableBytes(),
        )
    }

    val contactStore: ContactStore = RustContactStore(hostProvider)
    internal val blockedChannelSenderStore = RustBlockedChannelSenderStore(hostProvider)
    internal val channelMessageDeleter = ChannelMessageDeleting { sender, radioID ->
        blockedChannelSenderStore.deleteChannelMessagesFromSender(radioID, sender)
    }
    internal val conversationListBase = RustConversationListStore(hostProvider)
    val roomMembershipStore: RoomMembershipStore = RustRoomMembershipStore(hostProvider)
    val remoteAdminTargetStore: RemoteAdminTargetStore = RustRemoteAdminTargetStore(hostProvider)
    internal val channelStore: ChannelStore = conversationListBase
    val channelService = ChannelService(host, channelStore)
    internal val messageStoreAdapter: MessageStore = RustMessageStore(hostProvider, deviceStore)
    val reactionStore: ReactionStore = RustReactionStore(hostProvider)
    val nodeSnapshotService = NodeSnapshotService(nodeSnapshotStore)
    val chatStore: ChatThreadStore = RustChatThreadStore({ activeRadioId }, hostProvider)
    internal val syncCoordinator: ContactSyncCoordinator = object : ContactSyncCoordinator {
        override suspend fun notifyContactsChanged() {
            listInvalidationBus?.notifyContactsChanged()
        }

        override suspend fun notifyConversationsChanged() {
            listInvalidationBus?.notifyConversationsChanged()
        }
    }

    val remoteNodeService = RemoteNodeService(
        remoteAdminTargetStore,
        nodePasswordStore,
        scope,
        engine = host,
    )
    private val contactCleanupCoordinator = ContactCleanupCoordinator(
        contactStore,
        channelMessageDeleter,
        syncCoordinator,
        NotifierContactNotificationCleanup(notificationCoordinator),
        RemoteNodeServiceSessionCleanup(remoteAdminTargetStore, remoteNodeService) { activeRadioId },
    )
    val contactService = ContactService(
        contactStore,
        { runtime.nowEpochSeconds().toLong() },
        host,
        ContactServiceCollaborators(
            syncCoordinator,
            contactCleanupCoordinator,
        ),
        ContactServiceEdges(
            { selfPublicKey },
            PersistentLogger(scope, category = "AdvertisementService"),
        ),
    )
    val blockedChannelSenderService = BlockedChannelSenderService(
        blockedChannelSenderStore,
        channelMessageDeleter,
        syncCoordinator,
        { runtime.nowEpochSeconds().toLong() },
        runtime.newMessageId,
        PersistentLogger(scope, category = "BlockedChannelSenderService"),
    )
    val nodeCliCoordinator = NodeCliCoordinator(
        remoteAdminTargetStore,
        engine = host,
        logger = PersistentLogger(scope, category = "RemoteNode"),
    ).also {
        it.rustContactStore = contactStore
        it.rustRadioId = { activeRadioId }
    }
    val repeaterAdminService = RepeaterAdminService(
        remoteNodeService,
        nodeCliCoordinator,
        remoteAdminTargetStore,
        nodePasswordStore,
        engine = host,
        edges = RepeaterAdminEdges(logger = PersistentLogger(scope, category = "RepeaterAdmin")),
    )
    val sensorAdminService =
        SensorAdminService(remoteNodeService, nodeCliCoordinator, remoteAdminTargetStore, nodePasswordStore, host)
    val roomServerService = RoomServerService(
        remoteNodeService,
        roomMembershipStore,
        scope,
        host,
        RoomServerEdges(null),
    )
    val roomAdminService = RoomAdminService(
        roomMembershipStore,
        remoteAdminTargetStore,
        nodeCliCoordinator,
        engine = host,
        logger = PersistentLogger(scope, category = "RoomAdmin"),
    )
    val nodeConfigService = NodeConfigService(host)
    val conversationListStore: ConversationListStore = RoomLeavingConversationListStore(
        conversationListBase,
        roomServerService,
        { radioID, publicKey -> contactService.removeContact(radioID, publicKey) },
        {},
    )
    val messageService = MessageService(
        messageStoreAdapter,
        host,
        { activeRadioId },
        MessageServiceIdentity(runtime.nowEpochSeconds, runtime.newMessageId),
    )
    val reactionService = ReactionService()
    val reactionSender = MessageServiceReactionSender { messageService }
    private val incomingEventsFlow = MutableSharedFlow<IncomingMessageEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val incomingEvents: SharedFlow<IncomingMessageEvent> = incomingEventsFlow.asSharedFlow()
    val rxPacketPulses: SharedFlow<RxPacketPulse> get() = host.rxPacketPulses
    val rxLogEvents: SharedFlow<RxLogEntry> get() = host.rxLogEvents

    val settingsService = SettingsService(
        firmwareVersionProvider = { currentIdentity()?.firmwareVersion ?: 0 },
        rebootRadio = { host.applyRadioWrite(FfiRadioWrite.Reboot) },
        radioIdProvider = { activeRadioId },
        preferences = preferences,
        logger = connectionLogger,
        onClearNodeStorageFull = { contactService.clearNodeStorageFull() },
        engine = host,
        rustDeviceStore = deviceStore,
        radioWifiStateStore = radioWifiStateStore,
    )

    private val rustEventJob: Job
    private val dirtyEpochJob: Job
    private val dmBudgetJob: Job?
    private val chatPrewarmCollectJob: Job
    private val fallbackCoordinatorRegistry = lazy { ChatCoordinatorRegistry(chatStore, scope) }

    internal val chatPrewarmRefresher = ChatPrewarmRefresher(
        ChatPrewarmRefresher.Hooks(
            registry = {
                activeRadioId?.let { activePartition?.threadCoordinatorRegistry(it) }
                    ?: fallbackCoordinatorRegistry.value
            },
            store = { activeRadioId?.let { activePartition?.threadChatStore(it) } ?: chatStore },
            isConversationActive = { id ->
                when (val k = id.conversation) {
                    is ChatConversationID.ConversationKey.Dm ->
                        activeConversation.activeContactID() == k.contactID
                    is ChatConversationID.ConversationKey.Channel -> activeConversation.activeChannel()
                        ?.let { it.radioID == id.radioID && it.channelID == k.channelID } == true
                }
            },
            conversation = { id ->
                when (val k = id.conversation) {
                    is ChatConversationID.ConversationKey.Dm ->
                        contactService.getContactByID(k.contactID)?.let(Conversation::Direct)
                    is ChatConversationID.ConversationKey.Channel ->
                        channelService.getChannel(k.channelID)?.let(Conversation::Channel)
                }
            },
            loadContacts = { loadContacts(contactService, it) },
            warmPreviews = chatIngest.warmConversationPreviews,
            envInputs = chatIngest.envInputs,
            unknownLabel = chatIngest.unknownSenderLabel,
            isInForeground = runtime.isInForeground,
        ),
        scope,
    )

    init {
        chatPrewarmCollectJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            incomingEvents.collect { event ->
                when (event) {
                    is IncomingMessageEvent.DirectMessageReceived ->
                        chatPrewarmRefresher.noteDirectMessage(event.message.radioID, event.contactID)
                    is IncomingMessageEvent.ChannelMessageReceived ->
                        chatPrewarmRefresher.noteChannelMessage(event.message.radioID, event.channelID)
                }
            }
        }
        dirtyEpochJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var last = host.dirtyEpochs.value
            host.dirtyEpochs.collect { next ->
                val contactsDirty = next.contacts != last.contacts
                val conversationsDirty = next.messages != last.messages ||
                    next.channels != last.channels ||
                    next.rooms != last.rooms
                last = next
                try {
                    if (contactsDirty) listInvalidationBus?.notifyContactsChanged()
                    if (conversationsDirty) {
                        listInvalidationBus?.notifyConversationsChanged()
                        notificationCoordinator?.updateBadge()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                    syncLogger.warning("Dirty-epoch refresh failed: ${error.message ?: error}")
                }
            }
        }
        dmBudgetJob = preferences?.let { prefs ->
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                combine(
                    prefs.observeInt(PersistenceKeys.DM_DIRECT_ATTEMPTS),
                    prefs.observeInt(PersistenceKeys.DM_FLOOD_ATTEMPTS),
                ) { direct, flood ->
                    val budget = DMSendBudget(
                        direct ?: DMSendBudget.DEFAULT_DIRECT_ATTEMPTS,
                        flood ?: DMSendBudget.DEFAULT_FLOOD_ATTEMPTS,
                    )
                    budget.directAttempts to budget.floodAttempts
                }.distinctUntilChanged().collect { (direct, flood) ->
                    syncDmSendBudget(direct, flood)
                }
            }
        }
        rustEventJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            host.events.collect(::dispatchRustEvent)
        }
    }

    private suspend fun syncDmSendBudget(direct: Int, flood: Int) {
        try {
            host.dispatch(
                FfiSessionAction.SetDmSendBudget(
                    directAttempts = direct.toUByte(),
                    floodAttempts = flood.toUByte(),
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
            syncLogger.warning("DM send budget sync failed: ${error.message ?: error}")
        }
    }

    suspend fun getBattery(): BatteryInfo = host.execOp { rt, c -> rt.getBattery(c) }.toDomain()

    suspend fun getTime(): Long = host.execOp { rt, c -> rt.getTime(c) }.toLong()

    suspend fun getSelfTelemetry(): TelemetryResponse {
        val t = host.execOp { rt, c -> rt.getSelfTelemetry(c) }
        return TelemetryResponse(
            t.raw.publicKeyPrefix.toImmutableBytes(),
            t.raw.tag.toImmutableBytesOrNull(),
            t.raw.rawData.toImmutableBytes(),
            t.points.mapNotNull { it.toDomainLpp() },
        )
    }

    suspend fun fetchNoiseFloorReading(nowEpochMillis: Long): NoiseFloorReading {
        val s = host.execOp { rt, c -> rt.getStatsRadio(c) }
        return NoiseFloorReading(
            newNoiseFloorReadingId(),
            nowEpochMillis,
            s.noiseFloor.toInt(),
            s.lastRssi.toInt(),
            s.lastSnrQuarterDb.toDouble() / SNR_QUARTER_DB_SCALE,
        )
    }

    suspend fun requestTelemetry(publicKey: ByteArray, priority: MeshRequestPriority): TelemetryResponse =
        host.requestRemoteTelemetry(publicKey, priority)

    suspend fun nextTraceTag(): UInt = host.nextTraceTag()

    suspend fun executeTrace(
        radioId: Uuid,
        tag: UInt?,
        hashWidth: TraceHashWidth,
        path: ByteArray,
        mode: TraceExecutionMode,
        authCode: Long = 0L,
    ): TraceExecutionOutput = host.execOp { rt, c ->
        rt.executeTrace(
            radioId = radioId.toFfiRadioId(),
            tag = tag ?: host.nextTraceTag(),
            hashWidth = hashWidth.toFfi(),
            path = path,
            mode = mode,
            clock = c,
            authCode = authCode.toUInt(),
        )
    }

    suspend fun executeTrace(
        radioId: Uuid,
        tag: UInt?,
        flags: Int,
        path: ByteArray,
        mode: TraceExecutionMode,
        authCode: Long = 0L,
    ): TraceExecutionOutput {
        val hashWidth = requireNotNull(TraceHashWidth.fromWireFlags(flags)) {
            "Unsupported trace hash flags: $flags"
        }
        return executeTrace(
            radioId = radioId,
            tag = tag,
            hashWidth = hashWidth,
            path = path,
            mode = mode,
            authCode = authCode,
        )
    }

    suspend fun sendTrace(tag: Long?, authCode: Long?, hashWidth: TraceHashWidth, path: ByteArray?): TraceSentInfo {
        val q = host.execOp { rt, c ->
            rt.sendTrace(
                tag?.toUInt() ?: host.nextTraceTag(),
                (authCode ?: 0L).toUInt(),
                hashWidth.toFfi(),
                path ?: ByteArray(0),
                c,
            )
        }
        return TraceSentInfo(q.expectedAck.toImmutableBytes(), q.suggestedTimeoutMs.toLong())
    }

    suspend fun sendTrace(tag: Long?, authCode: Long?, flags: Int, path: ByteArray?): TraceSentInfo {
        val hashWidth = requireNotNull(TraceHashWidth.fromWireFlags(flags)) {
            "Unsupported trace hash flags: $flags"
        }
        return sendTrace(tag = tag, authCode = authCode, hashWidth = hashWidth, path = path)
    }

    suspend fun sendNodeDiscoverRequest(
        filter: Int,
        prefixOnly: Boolean = false,
        tag: Long? = null,
        sinceEpochSeconds: Long? = null,
    ): Long = host.execOp { rt, c ->
        rt.sendNodeDiscoverRequest(
            filter.toUByte().toUInt(),
            prefixOnly,
            tag?.toUInt() ?: host.nextTraceTag(),
            sinceEpochSeconds?.coerceIn(0L, UInt.MAX_VALUE.toLong())?.toUInt(),
            c,
        )
    }.toLong()

    suspend fun factoryReset() {
        val rid = activeRadioId ?: throw MeshBridgeException(BridgeErrorCode.NOT_CONNECTED, "Not connected")
        host.dispatch(FfiSessionAction.BeginRadioErase(rid.toFfiRadioId(), isFactoryReset = true))
    }

    suspend fun activateSession(identity: ConnectedRadioIdentity) {
        val isNewSession = sessionMutex.withLock {
            val previous = currentIdentity()
            val radioChanged = previous?.radioId != identity.radioId ||
                sessionIdentityOverride.value?.radioId != identity.radioId
            sessionDeactivated.value = false
            sessionIdentityOverride.value = identity.copy(selfPublicKey = identity.selfPublicKey.copyOf())
            radioChanged
        }
        if (!isNewSession) return
        textRulesStore?.load()
        preferences?.let { prefs ->
            runConnectPrune {
                val budget = DMSendBudget.current(prefs)
                host.dispatch(
                    FfiSessionAction.SetDmSendBudget(
                        directAttempts = budget.directAttempts.toUByte(),
                        floodAttempts = budget.floodAttempts.toUByte(),
                    ),
                )
            }
        }
        if (activeRadioId == identity.radioId) {
            runConnectPrune {
                debugLogStore?.pruneDebugLogEntries(
                    (runtime.nowEpochSeconds() * MILLIS_PER_SECOND).toLong() - DebugLogRetention.WINDOW_MS,
                    DebugLogRetention.MAX_ENTRIES,
                )
            }
            runConnectPrune {
                nodeSnapshotService.pruneOldSnapshots(runtime.nowEpochSeconds() - SNAPSHOT_RETENTION_SECONDS)
            }
        }
    }

    suspend fun deactivateSession() {
        withContext(NonCancellable) {
            sessionMutex.withLock {
                sessionDeactivated.value = true
                engineReadyInStream = false
                sessionIdentityOverride.value = null
                contactService.clearNodeStorageFull()
                chatPrewarmRefresher.cancelPending()
                radioWifiStateStore?.clearSession()
            }
        }
    }

    suspend fun close() {
        withContext(NonCancellable) {
            sessionMutex.withLock {
                sessionIdentityOverride.value = null
                contactService.clearNodeStorageFull()
                chatPrewarmRefresher.cancelPending()
                radioWifiStateStore?.clearSession()
            }
            rustEventJob.cancel()
            dirtyEpochJob.cancel()
            dmBudgetJob?.cancel()
            chatPrewarmCollectJob.cancelAndJoin()
            if (fallbackCoordinatorRegistry.isInitialized()) fallbackCoordinatorRegistry.value.tearDown()
            hostJob.cancel()
        }
    }

    private fun matchesActiveRadio(radioId: Uuid): Boolean {
        val active = activeRadioId
        if (active != null) return radioId == active
        val conn = host.connectionState.value
        return conn !is EngineConnectionState.Disconnected && conn.radioIdOrNull?.toMc1Uuid() == radioId
    }

    @Suppress("TooGenericExceptionCaught")
    internal suspend fun dispatchRustEvent(event: PushEvent) {
        try {
            handleRustEvent(event)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            syncLogger.warning("Rust event dispatch failed (${event::class.simpleName}): ${error.message ?: error}")
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private suspend fun handleRustEvent(event: PushEvent) {
        when (event) {
            is PushEvent.InboundMessageCommitted -> handleInboundMessage(event)
            is PushEvent.ReactionCommitted -> if (matchesActiveRadio(event.radioId.toMc1Uuid())) {
                messageService.notifyReactionCommitted(event.messageId.toMc1Uuid(), event.summary)
            }
            is PushEvent.ReactionStatusResolved -> if (matchesActiveRadio(event.radioId.toMc1Uuid())) {
                messageService.notifyReactionStatusResolved(
                    reactionID = event.reactionId.toMc1Uuid(),
                    messageID = event.messageId.toMc1Uuid(),
                    status = event.status.toDomain(),
                    summary = event.summary,
                    contactID = event.contactId?.toMc1Uuid(),
                    channelID = event.channelId?.toMc1Uuid(),
                )
            }
            is PushEvent.ReactionDeleted -> if (matchesActiveRadio(event.radioId.toMc1Uuid())) {
                messageService.notifyReactionDeleted(
                    reactionID = event.reactionId.toMc1Uuid(),
                    messageID = event.messageId.toMc1Uuid(),
                    summary = event.summary,
                    contactID = event.contactId?.toMc1Uuid(),
                    channelID = event.channelId?.toMc1Uuid(),
                )
            }
            is PushEvent.MessageStatusResolved -> {
                val id = event.messageId.toMc1Uuid()
                val status = event.status.toDomain()
                messageService.statusEventsFlow.emit(
                    if (status.hasFailed) {
                        MessageStatusEvent.Failed(id)
                    } else {
                        MessageStatusEvent.StatusResolved(
                            id,
                            status,
                            event.roundTripTime?.toLong(),
                            event.timestampUpdated,
                        )
                    },
                )
            }
            is PushEvent.MessageRetrying -> messageService.statusEventsFlow.emit(
                MessageStatusEvent.Retrying(
                    event.messageId.toMc1Uuid(),
                    event.attempt.toInt(),
                    event.maxAttempts.toInt(),
                ),
            )
            is PushEvent.MessageResent ->
                messageService.statusEventsFlow.emit(MessageStatusEvent.Resent(event.messageId.toMc1Uuid()))
            is PushEvent.MessagesRegionUpdated ->
                messageService.notifyMessagesRegionUpdated(event.v1.map { it.toMc1Uuid() })
            is PushEvent.HeardRepeatRecorded -> messageService.notifyHeardRepeatRecorded(
                event.messageId.toMc1Uuid(),
                event.count.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            )
            is PushEvent.InboundCliResponse -> {
                when (val match = contactStore.fetchContactByPrefix(event.radioId.toMc1Uuid(), event.senderPrefix)) {
                    is PrefixMatch.Unique -> CommandAuditLogger().logCLIResponse(match.contact.publicKey, event.text)
                    PrefixMatch.None -> syncLogger.warning("Dropping CLI response: no contact found for sender")
                    PrefixMatch.Ambiguous ->
                        syncLogger.warning("Dropping CLI response: ambiguous contact prefix for sender")
                }
            }
            is PushEvent.RoutingChanged -> {
                val contactId = event.contactId.toMc1Uuid()
                val contact = contactStore.fetchContact(contactId)
                if (contact != null && matchesActiveRadio(contact.radioID)) {
                    val isFlood = contact.outPathLength == FLOOD_PATH_LENGTH
                    messageService.statusEventsFlow.emit(MessageStatusEvent.RoutingChanged(contactId, isFlood))
                }
            }
            is PushEvent.NewContactDiscovered -> {
                val radioId = event.radioId.toMc1Uuid()
                if (matchesActiveRadio(radioId)) {
                    contactService.eventsFlow.emit(
                        ContactServiceEvent.ContactAdvertisementApplied(radioId, event.publicKey.toBytes()),
                    )
                    if (!event.suppressNotification && notificationCoordinator?.isSuppressingNotifications != true) {
                        val contactType = ContactType.fromRaw(event.contactType.toInt()) ?: ContactType.CHAT
                        notificationCoordinator?.notifyNewContact(
                            event.contactId.toMc1Uuid(),
                            event.name.ifEmpty { null },
                            contactType,
                        )
                    }
                }
            }
            is PushEvent.ContactAdvertisementApplied -> {
                val radioId = event.radioId.toMc1Uuid()
                if (matchesActiveRadio(radioId)) {
                    contactService.eventsFlow.emit(
                        ContactServiceEvent.ContactAdvertisementApplied(radioId, event.publicKey.toBytes()),
                    )
                }
            }
            is PushEvent.OrphanDirectMessagesAdopted -> handleOrphanDirectMessagesAdopted(event)
            is PushEvent.ContactsDeleted -> if (matchesActiveRadio(event.radioId.toMc1Uuid())) {
                for (rawId in event.contactIds) {
                    val contactId = rawId.toMc1Uuid()
                    notificationCoordinator?.removeDeliveredForContact(contactId)
                    notificationCoordinator?.removeConversationShortcuts(listOf(ConversationKey.direct(contactId)))
                }
                if (event.clearStorageFull) contactService.contactNodeStorage.publishNodeDeleted()
            }
            is PushEvent.RoomMessageCommitted -> handleRoomMessageCommitted(event)
            is PushEvent.RoomMessageStatusUpdated -> roomServerService.emit(
                RoomServerEvent.StatusUpdated(
                    event.messageId.toMc1Uuid(),
                    event.status.toDomain(),
                ),
            )
            is PushEvent.RoomConnectionRecovered ->
                roomServerService.emit(RoomServerEvent.ConnectionRecovered(event.roomMembershipId.toMc1Uuid()))
            is PushEvent.RoomMembershipUpdated -> remoteNodeService.emit(
                RemoteNodeEvent.SessionStateChanged(event.roomMembershipId.toMc1Uuid(), event.isConnected),
            )
            is PushEvent.RemoteAdminTargetUpdated -> remoteNodeService.emit(
                RemoteNodeEvent.SessionStateChanged(event.targetId.toMc1Uuid(), event.isConnected),
            )
            is PushEvent.RoomMembershipRemoved -> {
                val roomMembershipId = event.roomMembershipId.toMc1Uuid()
                remoteNodeService.emit(RemoteNodeEvent.SessionStateChanged(roomMembershipId, isConnected = false))
                notificationCoordinator?.removeDeliveredForRoom(roomMembershipId)
                notificationCoordinator?.removeConversationShortcuts(listOf(ConversationKey.room(roomMembershipId)))
            }
            is PushEvent.RemoteAdminTargetRemoved -> remoteNodeService.emit(
                RemoteNodeEvent.SessionStateChanged(event.targetId.toMc1Uuid(), isConnected = false),
            )
            is PushEvent.NodeStorageFullChanged -> if (matchesActiveRadio(event.radioId.toMc1Uuid())) {
                if (event.isFull) contactService.notifyNodeStorageFull() else contactService.clearNodeStorageFull()
            }
            is PushEvent.ChannelSlotOccupantsChanged ->
                slotOccupantChanged
                    ?.onOccupantChanged(event.radioId.toMc1Uuid(), event.changedSlots.map { it.toInt() }.toSet())
            is PushEvent.ConnectionStateChanged -> {
                if (event.v1 is EngineConnectionState.Disconnected) {
                    sessionDeactivated.value = false
                }
                engineReadyInStream = event.v1 is EngineConnectionState.Ready
            }
            is PushEvent.SyncCompleted -> {
                val isCleanActiveSync =
                    matchesActiveRadio(event.radioId.toMc1Uuid()) && event.result.contacts == SyncPhaseStatus.CLEAN
                if (isCleanActiveSync && engineReadyInStream && shouldNotifySyncCompleted()) {
                    onDeviceSynced()
                }
            }
            is PushEvent.IdentityImportSucceeded,
            is PushEvent.IdentityImportFailed,
            is PushEvent.RadioEraseDeferred,
            PushEvent.SyncActivityStarted,
            PushEvent.SyncActivityEnded,
            is PushEvent.SyncExhausted,
            is PushEvent.WatchlistRefreshStarted,
            is PushEvent.WatchlistPhaseChanged,
            is PushEvent.WatchlistTargetCompleted,
            is PushEvent.WatchlistFailuresUpdated,
            is PushEvent.WatchlistRefreshFinished,
            is PushEvent.RadioWiFiChanged,
            is PushEvent.TraceSnrObserved,
            is PushEvent.RxLogEntryRecorded,
            is PushEvent.MeshBattery,
            is PushEvent.MeshTraceData,
            is PushEvent.MeshDiscoverResponse,
            -> Unit
        }
    }

    private suspend fun handleOrphanDirectMessagesAdopted(event: PushEvent.OrphanDirectMessagesAdopted) {
        if (!matchesActiveRadio(event.radioId.toMc1Uuid()) || event.adopted.isEmpty()) return
        for (entry in event.adopted) {
            val msg = entry.newestUnreadMessageId?.let { bytes ->
                host.runBlockingIo { it.fetchMessageById(bytes)?.toDomainDto() }
            }
            if (msg != null) postDirectMessageNotice(entry.contactId.toMc1Uuid(), msg)
        }
    }

    private suspend fun postDirectMessageNotice(contactId: Uuid, message: MessageDto) {
        val contact = contactStore.fetchContact(contactId) ?: return
        if (contact.isBlocked) return
        notificationCoordinator?.postDirectMessage(
            ResolvedContact(
                contact.id,
                contact.displayName,
                contact.isBlocked,
                contact.isMuted,
                contact.textRulesId,
                contact.radioID,
            ),
            message.resolvedContent,
            message.id,
            message.containsSelfMention && !message.mentionSeen,
        )
    }

    private suspend fun handleInboundMessage(event: PushEvent.InboundMessageCommitted) {
        if (!matchesActiveRadio(event.radioId.toMc1Uuid())) return
        val message = host.runBlockingIo { it.fetchMessageById(event.messageId)?.toDomainDto() } ?: return
        val contactId = event.contactId?.toMc1Uuid()
        val channelId = event.channelId?.toMc1Uuid()
        when {
            contactId != null -> {
                incomingEventsFlow.emit(IncomingMessageEvent.DirectMessageReceived(message, contactId))
                if (!event.suppressNotification) postDirectMessageNotice(contactId, message)
            }
            channelId != null -> {
                incomingEventsFlow.emit(IncomingMessageEvent.ChannelMessageReceived(message, channelId))
                if (!event.suppressNotification) {
                    val ch = channelService.getChannel(channelId)
                    if (ch != null) {
                        notificationCoordinator?.postChannelMessage(
                            ChannelMessageNotice(
                                ResolvedChannel(
                                    ch.id,
                                    ch.radioID,
                                    ch.name,
                                    ch.notificationLevel,
                                    ch.slotIndex,
                                    ch.textRulesId,
                                ),
                                channelId,
                                message.radioID,
                                message.senderNodeName,
                                message.text,
                                message.id,
                                message.containsSelfMention && !message.mentionSeen,
                                content = message.resolvedContent,
                            ),
                        )
                    }
                }
            }
        }
    }

    private suspend fun handleRoomMessageCommitted(event: PushEvent.RoomMessageCommitted) {
        if (!matchesActiveRadio(event.radioId.toMc1Uuid())) return
        val sessionId = event.roomMembershipId.toMc1Uuid()
        val message = roomMembershipStore.fetchRoomMessage(event.messageId.toMc1Uuid()) ?: return
        roomServerService.emit(RoomServerEvent.MessageReceived(message, sessionId))
        if (!event.isFromSelf) {
            val eventRadioId = event.radioId.toMc1Uuid()
            val roomSession = roomServerService.fetchSession(sessionId)
            val selfNodeName = currentIdentity()?.selfNodeName?.takeIf { it.isNotEmpty() }
                ?: deviceStore.fetchDeviceByRadioId(eventRadioId)?.nodeName
                ?: ""
            val hasSelfMention = (!message.hasInlineMedia || !MCOImageCodec.isMCOImageText(message.text)) &&
                MentionUtilities.containsSelfMention(message.text, selfNodeName)
            notificationCoordinator?.postRoomMessage(
                RoomMessageNotice(
                    roomSession?.name ?: chatIngest.roomNameFallback(),
                    sessionId,
                    message.authorName,
                    message.text,
                    message.id,
                    roomSession?.notificationLevel ?: NotificationLevel.ALL,
                    roomSession?.radioID ?: eventRadioId,
                    hasSelfMention = hasSelfMention,
                    hasInlineMedia = message.hasInlineMedia,
                ),
            )
        }
    }
}

private fun resolveIdentity(conn: EngineConnectionState, override: ConnectedRadioIdentity?): ConnectedRadioIdentity? =
    when (conn) {
        is EngineConnectionState.Syncing -> identityFromEngine(
            radioId = conn.radioId.toMc1Uuid(),
            publicKey = conn.publicKey.toBytes(),
            capabilities = conn.capabilities,
            override = override,
        )
        is EngineConnectionState.Ready -> identityFromEngine(
            radioId = conn.radioId.toMc1Uuid(),
            publicKey = conn.publicKey.toBytes(),
            capabilities = conn.capabilities,
            override = override,
        )
        is EngineConnectionState.Disconnected,
        is EngineConnectionState.Handshaking,
        -> override
    }

private fun identityFromEngine(
    radioId: Uuid,
    publicKey: ByteArray,
    capabilities: RadioCapabilities,
    override: ConnectedRadioIdentity?,
): ConnectedRadioIdentity {
    val matching = override?.takeIf { it.radioId == radioId }
    return ConnectedRadioIdentity(
        radioId = radioId,
        selfPublicKey = publicKey,
        selfNodeName = matching?.selfNodeName.orEmpty(),
        maxContacts = capabilities.maxContacts.toInt(),
        maxChannels = capabilities.maxChannels.toInt(),
        firmwareVersion = capabilities.firmwareVersion.toInt(),
        devicePlatform = matching?.devicePlatform ?: DevicePlatform.UNKNOWN,
    )
}

internal fun RustContactType.toRawInt(): Int = when (this) {
    RustContactType.None -> 0
    RustContactType.Chat -> ContactType.CHAT.raw
    RustContactType.Repeater -> ContactType.REPEATER.raw
    RustContactType.Room -> ContactType.ROOM.raw
    RustContactType.Sensor -> ContactType.SENSOR.raw
    is RustContactType.Unknown -> v1.toInt()
}

private fun RustTraceHopEntry.toTraceNode(): TraceNode = when (this) {
    is RustTraceHopEntry.Intermediate ->
        TraceNode(hopHash?.toImmutableBytes(), snrQuarterDb.toDouble() / SNR_QUARTER_DB_SCALE)
    is RustTraceHopEntry.LocalReceiverSnr -> TraceNode(null, snrQuarterDb.toDouble() / SNR_QUARTER_DB_SCALE)
}

private fun uniffi.mc1_codecs.TraceInfo.toDomain(): TraceInfo = TraceInfo(
    tag.toLong(),
    authCode.toLong(),
    flags.toInt(),
    pathLength.toInt(),
    path.map(RustTraceHopEntry::toTraceNode),
)

private suspend fun runConnectPrune(prune: suspend () -> Unit) {
    try {
        prune()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
        Unit
    }
}
