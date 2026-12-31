@file:Suppress("TooManyFunctions")

package one.meshcore.rust.stores

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import one.meshcore.avatar.avatarMemoryCacheKey
import one.meshcore.avatar.rustAvatarCacheKey
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.MessageContent
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessagePayloadKind
import one.meshcore.backup.MessageRepeatDto
import one.meshcore.backup.OutgoingReactionRow
import one.meshcore.backup.ReactionDto
import one.meshcore.backup.ReactionStatus
import one.meshcore.backup.ReactionSummary
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.channel.ChannelStore
import one.meshcore.channel.RadioChannelSlot
import one.meshcore.chat.CenteredMessageWindow
import one.meshcore.chat.ChannelPreviewKey
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatFilter
import one.meshcore.chat.ChatSearchQuery
import one.meshcore.chat.ChatThreadStore
import one.meshcore.chat.Conversation
import one.meshcore.chat.ConversationListSnapshot
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.ConversationListWrites
import one.meshcore.chat.ConversationReadState
import one.meshcore.chat.ConversationSearchHit
import one.meshcore.chat.FailedSendConversationKeys
import one.meshcore.chat.GlobalMessageSearchHit
import one.meshcore.chat.MessageCursorPage
import one.meshcore.chat.MessagePageCursor
import one.meshcore.chat.MessageStore
import one.meshcore.chat.MessageWindow
import one.meshcore.chat.SearchConversationKind
import one.meshcore.chat.reactions.ReactionStore
import one.meshcore.contact.ContactLocalFieldsPatch
import one.meshcore.contact.ContactOcvPatchValue
import one.meshcore.contact.ContactStore
import one.meshcore.contact.ContactStoreError
import one.meshcore.contact.FieldPatch
import one.meshcore.contact.PrefixMatch
import one.meshcore.mecp.deviceMecpLanguage
import one.meshcore.model.BroadcastDeliveryStatus
import one.meshcore.model.ChannelFloodScope
import one.meshcore.model.ChannelFloodScopeStorage
import one.meshcore.model.ChannelKind
import one.meshcore.model.ContactNodeType
import one.meshcore.model.ContactType
import one.meshcore.model.DmDeliveryStatus
import one.meshcore.model.FloodScope
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.NotificationLevel
import one.meshcore.model.RoomMessageStatus
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.RouteType
import one.meshcore.model.TextType
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.notification.UnreadCounts
import one.meshcore.remotenode.execRemoteOp
import one.meshcore.room.RoomMessageDedup
import one.meshcore.rust.DirtyScopeEpochs
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toFfiChannelId
import one.meshcore.rust.ffi.toFfiChannelSecret16
import one.meshcore.rust.ffi.toFfiContactId
import one.meshcore.rust.ffi.toFfiPublicKey
import one.meshcore.rust.ffi.toFfiRadioId
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rustffi.RadioId
import uniffi.mc1_ffi.DirectOrChannelTarget
import uniffi.mc1_ffi.EngineStoreMutation
import uniffi.mc1_ffi.FfiChannelQuery
import uniffi.mc1_ffi.FfiChannelRecordV2
import uniffi.mc1_ffi.FfiContactListFilter
import uniffi.mc1_ffi.FfiContactQuery
import uniffi.mc1_ffi.FfiContactRecordV2
import uniffi.mc1_ffi.FfiConversationKey
import uniffi.mc1_ffi.FfiConversationListSnapshot
import uniffi.mc1_ffi.FfiConversationMutationKey
import uniffi.mc1_ffi.FfiConversationSearchHitV2
import uniffi.mc1_ffi.FfiConversationTarget
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiGlobalMessageSearchHitV2
import uniffi.mc1_ffi.FfiGlobalSearchScope
import uniffi.mc1_ffi.FfiMessageContent
import uniffi.mc1_ffi.FfiMessagePageCursorV2
import uniffi.mc1_ffi.FfiMessagePageDirection
import uniffi.mc1_ffi.FfiMessageRecordV2
import uniffi.mc1_ffi.FfiMessageSearchFilter
import uniffi.mc1_ffi.FfiMessageView
import uniffi.mc1_ffi.FfiMessageWindowPageV2
import uniffi.mc1_ffi.FfiOcvPatch
import uniffi.mc1_ffi.FfiReactionSummary
import uniffi.mc1_ffi.FfiRoomMembershipQuery
import uniffi.mc1_ffi.FfiRoomMembershipRecordV2
import uniffi.mc1_ffi.FfiRoomMessageRecordV2
import uniffi.mc1_ffi.FfiStringPatch
import uniffi.mc1_ffi.Mc1Runtime
import uniffi.mc1_ffi.PureStoreMutation
import kotlin.math.roundToLong
import uniffi.mc1_store.BroadcastDeliveryStatus as RustBroadcastDeliveryStatus
import uniffi.mc1_store.ChannelDto as RustChannelRow
import uniffi.mc1_store.ChannelKind as RustChannelKind
import uniffi.mc1_store.ContactDto as RustContactRow
import uniffi.mc1_store.ContactNodeType as RustContactNodeType
import uniffi.mc1_store.DmDeliveryStatus as RustDmDeliveryStatus
import uniffi.mc1_store.FloodScope as RustFloodScope
import uniffi.mc1_store.MessageDto as RustMessageRow
import uniffi.mc1_store.MessagePageCursor as RustMessagePageCursor
import uniffi.mc1_store.MessagePayloadKind as RustMessagePayloadKind
import uniffi.mc1_store.MessageStatus as RustMessageStatus
import uniffi.mc1_store.ReactionDto as RustReactionRow
import uniffi.mc1_store.ReactionStatus as RustReactionStatus
import uniffi.mc1_store.RoomMessageStatus as RustRoomMessageStatus
import uniffi.mc1_store.SearchConversationKind as RustSearchConversationKind

private const val MILLIS_PER_SECOND = 1_000.0
private const val MILLIS_PER_SECOND_LONG = 1_000L

internal fun msToSecs(ms: Long): Double = ms.toDouble() / MILLIS_PER_SECOND

internal fun secsToMs(secs: Double): Long = (secs * MILLIS_PER_SECOND).roundToLong()

internal fun <T> RustRuntimeHostProvider.observeRadioDistinct(
    radioId: RadioId,
    epoch: (DirtyScopeEpochs) -> Long,
    loader: (Mc1Runtime) -> T,
): Flow<T> = flow { emitAll(awaitHost().observeRadioScope(radioId, epoch, loader).distinctUntilChanged()) }

internal fun <T> RustRuntimeHostProvider.observeConversationDistinct(
    radioId: RadioId,
    conversationKey: FfiConversationKey,
    loader: (Mc1Runtime) -> T,
): Flow<T> = flow {
    emitAll(awaitHost().observeConversationMessages(radioId, conversationKey, loader).distinctUntilChanged())
}

private val EMPTY_CURSOR_PAGE = MessageCursorPage(emptyList(), hasMore = false, boundaryCursor = null)

internal fun dmConversationKey(radioId: Uuid, contactId: Uuid) =
    FfiConversationKey.Direct(radioId.toFfiRadioId(), contactId.toFfiBytes())

internal fun channelConversationKey(radioId: Uuid, channelId: Uuid) =
    FfiConversationKey.Channel(radioId.toFfiRadioId(), channelId.toFfiChannelId())

internal fun roomConversationKey(radioId: Uuid, sessionId: Uuid) =
    FfiConversationKey.Room(radioId.toFfiRadioId(), sessionId.toFfiBytes())

internal fun ChatConversationID.toFfiConversationKey(): FfiConversationKey = when (val k = conversation) {
    is ChatConversationID.ConversationKey.Dm -> dmConversationKey(radioID, k.contactID)
    is ChatConversationID.ConversationKey.Channel -> channelConversationKey(radioID, k.channelID)
}

internal fun ChatConversationID.toFfiMutationKey(): FfiConversationMutationKey = when (val k = conversation) {
    is ChatConversationID.ConversationKey.Dm -> FfiConversationMutationKey.Direct(k.contactID.toFfiBytes())
    is ChatConversationID.ConversationKey.Channel ->
        FfiConversationMutationKey.Channel(radioID.toFfiRadioId(), k.channelID.toFfiChannelId())
}

internal fun ChatConversationID.toDirectOrChannelTarget(): DirectOrChannelTarget = when (val k = conversation) {
    is ChatConversationID.ConversationKey.Dm -> DirectOrChannelTarget.Direct(k.contactID.toFfiBytes())
    is ChatConversationID.ConversationKey.Channel ->
        DirectOrChannelTarget.Channel(radioID.toFfiRadioId(), k.channelID.toFfiChannelId())
}

fun RustContactNodeType.toDomain(): ContactNodeType = when (this) {
    RustContactNodeType.Chat -> ContactNodeType.Chat
    RustContactNodeType.Repeater -> ContactNodeType.Repeater
    RustContactNodeType.Room -> ContactNodeType.Room
    RustContactNodeType.Sensor -> ContactNodeType.Sensor
    is RustContactNodeType.Unknown -> ContactNodeType.Unknown(v1.toInt())
}

fun RustContactNodeType.toRawInt(): Int = when (this) {
    RustContactNodeType.Chat -> ContactType.CHAT.raw
    RustContactNodeType.Repeater -> ContactType.REPEATER.raw
    RustContactNodeType.Room -> ContactType.ROOM.raw
    RustContactNodeType.Sensor -> ContactType.SENSOR.raw
    is RustContactNodeType.Unknown -> v1.toInt()
}

fun RustContactRow.toDomainDto(avatarImageData: ByteArray? = null): ContactDto = ContactDto(
    id = id.toMc1Uuid(),
    radioID = radioId.toMc1Uuid(),
    publicKey = publicKey,
    name = name,
    typeRawValue = nodeType.toRawInt(),
    flags = flags.toInt(),
    outPathLength = outPathLength.toInt(),
    outPath = outPath,
    lastAdvertTimestamp = lastAdvertTimestamp.toLong(),
    latitude = latitude,
    longitude = longitude,
    lastModified = rfLastModifiedSecs.toLong(),
    lastHeardTimestamp = lastHeardTimestamp?.toLong(),
    isBlocked = isBlocked,
    isMuted = isMuted,
    isFavorite = isFavorite,
    isPinned = isPinned,
    unreadCount = unreadCount.toInt(),
    unreadMentionCount = unreadMentionCount.toInt(),
    lastReadWatermark = null,
    hasUnreadReminder = hasUnreadReminder,
    nickname = nickname,
    lastMessageDate = lastMessageDateMs?.let(::msToSecs),
    ocvPreset = ocvPreset,
    customOCVArrayString = customOcvArrayString,
    avatarImageData = avatarImageData,
    isMyNode = isMyNode,
    myNodeFirmwareVersion = myNodeFirmwareVersion,
    isVirtualLocalCli = isVirtualLocalCli,
    textRulesId = id.toMc1Uuid(),
    avatarCacheKey = avatarImageData?.takeIf { it.isNotEmpty() }?.let(::avatarMemoryCacheKey)
        ?: if (hasAvatar) rustAvatarCacheKey(publicKey, avatarUpdatedAtMs?.let(::msToSecs)) else null,
)

private fun RustChannelKind.toDomainKind(): ChannelKind = when (this) {
    RustChannelKind.PUBLIC -> ChannelKind.PUBLIC
    RustChannelKind.HASHTAG -> ChannelKind.HASHTAG
    RustChannelKind.PRIVATE -> ChannelKind.PRIVATE
}

fun RustChannelRow.toDomainDto(): ChannelDto {
    val (modeRaw, region) = when (val scope = floodScope) {
        RustFloodScope.Inherit -> ChannelFloodScopeStorage.MODE_INHERIT to null
        RustFloodScope.Unscoped -> ChannelFloodScopeStorage.MODE_ALL_REGIONS to null
        is RustFloodScope.Named -> ChannelFloodScopeStorage.MODE_SPECIFIC to scope.v1
    }
    return ChannelDto(
        id = id.toMc1Uuid(),
        radioID = radioId.toMc1Uuid(),
        name = name,
        secret = secret,
        isEnabled = slotIndex != null,
        unreadCount = unreadCount.toInt(),
        unreadMentionCount = unreadMentionCount.toInt(),
        lastReadWatermark = null,
        hasUnreadReminder = hasUnreadReminder,
        notificationLevel = NotificationLevel.fromRaw(notificationLevel.toInt()) ?: NotificationLevel.ALL,
        isPinned = isPinned,
        floodScopeModeRawValue = modeRaw,
        regionScope = region,
        lastMessageDate = lastMessageDateMs?.let(::msToSecs),
        textRulesId = id.toMc1Uuid(),
        slotIndex = slotIndex?.toInt(),
        kind = kind.toDomainKind(),
    )
}

fun RustDmDeliveryStatus.toDomain(): DmDeliveryStatus = when (this) {
    RustDmDeliveryStatus.PENDING -> DmDeliveryStatus.PENDING
    RustDmDeliveryStatus.SENT -> DmDeliveryStatus.SENT
    RustDmDeliveryStatus.DELIVERED -> DmDeliveryStatus.DELIVERED
    RustDmDeliveryStatus.FAILED -> DmDeliveryStatus.FAILED
}

fun RustBroadcastDeliveryStatus.toDomain(): BroadcastDeliveryStatus = when (this) {
    RustBroadcastDeliveryStatus.PENDING -> BroadcastDeliveryStatus.PENDING
    RustBroadcastDeliveryStatus.SENT -> BroadcastDeliveryStatus.SENT
    RustBroadcastDeliveryStatus.FAILED -> BroadcastDeliveryStatus.FAILED
}

fun RustMessageStatus.toDomain(): MessageStatus = when (this) {
    RustMessageStatus.Received -> MessageStatus.Received
    is RustMessageStatus.DmOutgoing -> MessageStatus.DmOutgoing(v1.toDomain())
    is RustMessageStatus.ChannelOutgoing -> MessageStatus.ChannelOutgoing(v1.toDomain())
}

fun RustRoomMessageStatus.toDomain(): RoomMessageStatus = when (this) {
    RustRoomMessageStatus.Received -> RoomMessageStatus.Received
    is RustRoomMessageStatus.Outgoing -> RoomMessageStatus.Outgoing(v1.toDomain())
}

fun RustMessagePayloadKind.toDomain(): MessagePayloadKind = when (this) {
    RustMessagePayloadKind.TEXT -> MessagePayloadKind.TEXT
    RustMessagePayloadKind.MCO_IMAGE -> MessagePayloadKind.MCO_IMAGE
    RustMessagePayloadKind.MESH_SEQ -> MessagePayloadKind.MESH_SEQ
}

fun RustReactionStatus.toDomain(): ReactionStatus = when (this) {
    RustReactionStatus.INCOMING -> ReactionStatus.INCOMING
    RustReactionStatus.OUTGOING_PENDING -> ReactionStatus.OUTGOING_PENDING
    RustReactionStatus.OUTGOING_SENT -> ReactionStatus.OUTGOING_SENT
    RustReactionStatus.OUTGOING_DELIVERED -> ReactionStatus.OUTGOING_DELIVERED
    RustReactionStatus.OUTGOING_FAILED -> ReactionStatus.OUTGOING_FAILED
}

fun FfiMessageContent.toDomain(): MessageContent = when (this) {
    is FfiMessageContent.Text -> MessageContent.Text(text = text, hasInlineMedia = hasInlineMedia)
    is FfiMessageContent.McoImageBytes -> MessageContent.McoImageBytes(v1)
    is FfiMessageContent.MeshSeqBytes -> MessageContent.MeshSeqBytes(v1)
}

fun FfiReactionSummary.toDomain(): ReactionSummary = ReactionSummary(emoji = emoji, count = count.toInt())

fun RustReactionRow.toDomainDto(): ReactionDto = ReactionDto(
    id = id.toMc1Uuid(),
    messageID = messageId.toMc1Uuid(),
    emoji = emoji,
    senderName = senderName,
    messageHash = messageHash,
    rawText = rawText,
    receivedAt = msToSecs(receivedAtMs),
    radioID = radioId.toMc1Uuid(),
    contactID = contactId?.toMc1Uuid(),
    status = status.toDomain(),
    failureSeen = failureSeen,
)

fun FfiMessageView.toDomainDto(): MessageDto = message.toDomainDto(
    content = content.toDomain(),
    reactionSummaries = reactionSummary.map { it.toDomain() },
)

fun RustMessageRow.toDomainDto(
    content: MessageContent = MessageContent.Text(text = text, hasInlineMedia = hasInlineMedia),
    reactionSummaries: List<ReactionSummary> = emptyList(),
): MessageDto = MessageDto(
    id = id.toMc1Uuid(),
    radioID = radioId.toMc1Uuid(),
    text = text,
    timestamp = timestamp.toLong(),
    createdAt = msToSecs(createdAtMs),
    direction = MessageDirection.fromRaw(direction.toInt()) ?: MessageDirection.OUTGOING,
    status = status.toDomain(),
    textType = TextType.fromRaw(textType.toInt()) ?: TextType.PLAIN,
    pathLength = pathLength.toInt(),
    admittedSeq = admittedSeq,
    heardRepeats = heardRepeats.toInt(),
    sendCount = sendCount.toInt(),
    retryAttempt = retryAttempt.toInt(),
    maxRetryAttempts = maxRetryAttempts.toInt(),
    linkPreviewFetched = linkPreviewFetched,
    containsSelfMention = containsSelfMention,
    mentionSeen = mentionSeen,
    failureSeen = failureSeen,
    timestampCorrected = timestampCorrected,
    contactID = contactId?.toMc1Uuid(),
    channelID = channelId?.toMc1Uuid(),
    sortDateRaw = msToSecs(sortDateMs),
    ackCode = ackCode?.toLong(),
    snr = snr,
    pathNodes = pathNodes,
    senderKeyPrefix = senderKeyPrefix,
    senderNodeName = senderNodeName,
    replyToID = replyToId?.toMc1Uuid(),
    roundTripTime = roundTripTime?.toLong(),
    deduplicationKey = deduplicationKey,
    linkPreviewURL = linkPreviewUrl,
    linkPreviewTitle = linkPreviewTitle,
    linkPreviewImageData = null,
    linkPreviewIconData = null,
    senderTimestamp = senderTimestamp?.toLong(),
    reactionSummary = reactionSummary,
    routeType = routeType?.let { RouteType.fromRaw(it.toInt()) },
    regionScope = regionScope,
    regionScopeMatches = regionScopeMatches,
    rssi = rssi?.toInt(),
    payloadKind = payloadKind.toDomain(),
    mediaBlob = mediaBlob,
    hasWireSendTime = hasWireSendTime,
    hasInlineMedia = hasInlineMedia,
    content = content,
    reactionSummaries = reactionSummaries,
)

fun RustFloodScope.toDomain(): FloodScope = when (this) {
    RustFloodScope.Inherit -> FloodScope.Inherit
    RustFloodScope.Unscoped -> FloodScope.Unscoped
    is RustFloodScope.Named -> FloodScope.Named(v1)
}

fun FloodScope.toFfi(): RustFloodScope = when (this) {
    FloodScope.Inherit -> RustFloodScope.Inherit
    FloodScope.Unscoped -> RustFloodScope.Unscoped
    is FloodScope.Named -> RustFloodScope.Named(name)
}

private fun ChannelFloodScope.toFfiScope(): RustFloodScope = when (this) {
    ChannelFloodScope.Inherit -> RustFloodScope.Inherit
    ChannelFloodScope.AllRegions -> RustFloodScope.Unscoped
    is ChannelFloodScope.Region -> RustFloodScope.Named(name)
}

fun FfiContactRecordV2.toDomainDto(avatarImageData: ByteArray? = null): ContactDto {
    val contactUuid = id.toMc1Uuid()
    val avatarUpdatedAt = avatarUpdatedAtMs?.let(::msToSecs)
    return ContactDto(
        id = contactUuid,
        radioID = radioId.toMc1Uuid(),
        publicKey = publicKey,
        name = name,
        typeRawValue = nodeType.toRawInt(),
        flags = flags.toInt(),
        outPathLength = outPathLength.toInt(),
        outPath = outPath,
        lastAdvertTimestamp = lastAdvertTimestamp.toLong(),
        latitude = latitude,
        longitude = longitude,
        lastModified = rfLastModifiedSecs.toLong(),
        lastHeardTimestamp = lastHeardTimestamp?.toLong(),
        isBlocked = isBlocked,
        isMuted = isMuted,
        isFavorite = isFavorite,
        isPinned = isPinned,
        unreadCount = unreadCount.toInt(),
        unreadMentionCount = unreadMentionCount.toInt(),
        lastReadWatermark = null,
        hasUnreadReminder = hasUnreadReminder,
        nickname = nickname,
        lastMessageDate = lastMessageDateMs?.let(::msToSecs),
        ocvPreset = ocvPreset,
        customOCVArrayString = customOcvArrayString,
        avatarImageData = avatarImageData,
        isMyNode = isMyNode,
        myNodeFirmwareVersion = myNodeFirmwareVersion,
        isVirtualLocalCli = isVirtualLocalCli,
        textRulesId = contactUuid,
        avatarCacheKey = avatarImageData?.takeIf { it.isNotEmpty() }?.let(::avatarMemoryCacheKey)
            ?: if (hasAvatar) rustAvatarCacheKey(publicKey, avatarUpdatedAt) else null,
    )
}

fun FfiChannelRecordV2.toDomainDto(): ChannelDto {
    val (modeRaw, region) = when (val scope = floodScope) {
        RustFloodScope.Inherit -> ChannelFloodScopeStorage.MODE_INHERIT to null
        RustFloodScope.Unscoped -> ChannelFloodScopeStorage.MODE_ALL_REGIONS to null
        is RustFloodScope.Named -> ChannelFloodScopeStorage.MODE_SPECIFIC to scope.v1
    }
    val channelUuid = id.toMc1Uuid()
    return ChannelDto(
        id = channelUuid,
        radioID = radioId.toMc1Uuid(),
        name = name,
        secret = secret,
        isEnabled = slotIndex != null || slotIndices.isNotEmpty(),
        unreadCount = unreadCount.toInt(),
        unreadMentionCount = unreadMentionCount.toInt(),
        lastReadWatermark = null,
        hasUnreadReminder = hasUnreadReminder,
        notificationLevel = NotificationLevel.fromRaw(notificationLevel.toInt()) ?: NotificationLevel.ALL,
        isPinned = isPinned,
        floodScopeModeRawValue = modeRaw,
        regionScope = region,
        lastMessageDate = lastMessageDateMs?.let(::msToSecs),
        textRulesId = channelUuid,
        slotIndex = slotIndex?.toInt(),
        kind = kind.toDomainKind(),
    )
}

fun FfiRoomMembershipRecordV2.toDomainDto(): RoomMembershipDto {
    val membershipUuid = id.toMc1Uuid()
    val fallbackLastMessageDate = lastSyncTimestamp.takeIf { it > 0u }?.toDouble()
    return RoomMembershipDto(
        id = membershipUuid,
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
        lastMessageDate = lastMessageDateMs?.let(::msToSecs) ?: fallbackLastMessageDate,
        textRulesId = membershipUuid,
    )
}

fun FfiMessageRecordV2.toDomainDto(): MessageDto = MessageDto(
    id = id.toMc1Uuid(),
    radioID = radioId.toMc1Uuid(),
    text = text,
    timestamp = timestamp.toLong(),
    createdAt = msToSecs(createdAtMs),
    direction = MessageDirection.fromRaw(direction.toInt()) ?: MessageDirection.OUTGOING,
    status = status.toDomain(),
    textType = TextType.fromRaw(textType.toInt()) ?: TextType.PLAIN,
    pathLength = pathLength.toInt(),
    admittedSeq = admittedSeq,
    heardRepeats = heardRepeats.toInt(),
    sendCount = sendCount.toInt(),
    retryAttempt = retryAttempt.toInt(),
    maxRetryAttempts = maxRetryAttempts.toInt(),
    linkPreviewFetched = linkPreviewFetched,
    containsSelfMention = containsSelfMention,
    mentionSeen = mentionSeen,
    failureSeen = failureSeen,
    timestampCorrected = timestampCorrected,
    contactID = contactId?.toMc1Uuid(),
    channelID = channelId?.toMc1Uuid(),
    sortDateRaw = msToSecs(sortDateMs),
    ackCode = ackCode?.toLong(),
    snr = snr,
    pathNodes = pathNodes,
    senderKeyPrefix = senderKeyPrefix,
    senderNodeName = senderNodeName,
    replyToID = replyToId?.toMc1Uuid(),
    roundTripTime = roundTripTime?.toLong(),
    deduplicationKey = null,
    linkPreviewURL = linkPreviewUrl,
    linkPreviewTitle = linkPreviewTitle,
    linkPreviewImageData = null,
    linkPreviewIconData = null,
    senderTimestamp = senderTimestamp?.toLong(),
    reactionSummary = reactionSummaryRaw,
    routeType = routeType?.let { RouteType.fromRaw(it.toInt()) },
    regionScope = regionScope,
    regionScopeMatches = regionScopeMatches,
    rssi = rssi?.toInt(),
    payloadKind = payloadKind.toDomain(),
    mediaBlob = null,
    hasWireSendTime = hasWireSendTime,
    hasInlineMedia = hasInlineMedia,
    content = content.toDomain(),
    reactionSummaries = reactionSummary.map { it.toDomain() },
)

fun FfiRoomMessageRecordV2.toDomainDto(): RoomMessageDto {
    val domainAuthor = author.toDomain()
    return RoomMessageDto(
        id = id.toMc1Uuid(),
        roomMembershipID = roomMembershipId.toMc1Uuid(),
        author = domainAuthor,
        text = text,
        timestamp = timestamp.toLong(),
        createdAt = msToSecs(createdAtMs),
        deduplicationKey = RoomMessageDedup.generateDeduplicationKey(
            timestamp = timestamp,
            authorKeyPrefix = domainAuthor.remotePrefix ?: ByteArray(0),
            text = text,
        ),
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
}

fun FfiConversationListSnapshot.toDomainSnapshot(): ConversationListSnapshot {
    val lastMessages = HashMap<Uuid, MessageDto>(previews.size)
    val lastRoomMessages = HashMap<Uuid, RoomMessageDto>(rooms.size)
    for (preview in previews) {
        when (val key = preview.conversation) {
            is FfiConversationKey.Direct ->
                preview.message?.let { lastMessages[key.contactId.toMc1Uuid()] = it.toDomainDto() }
            is FfiConversationKey.Channel ->
                preview.message?.let { lastMessages[key.channelId.toMc1Uuid()] = it.toDomainDto() }
            is FfiConversationKey.Room ->
                preview.roomMessage?.let { lastRoomMessages[key.roomMembershipId.toMc1Uuid()] = it.toDomainDto() }
        }
    }
    return ConversationListSnapshot(
        contacts = contacts.map { it.toDomainDto() },
        channels = channels.map { it.toDomainDto() },
        rooms = rooms.map { it.toDomainDto() },
        lastMessages = lastMessages,
        lastRoomMessages = lastRoomMessages,
        failedSendKeys = FailedSendConversationKeys(
            contactIDs = failedSendKeys.contactIds.mapTo(mutableSetOf()) { it.toMc1Uuid() },
            channelIDs = failedSendKeys.channelIds.mapTo(mutableSetOf()) { it.toMc1Uuid() },
            roomMembershipIDs = failedSendKeys.roomMembershipIds.mapTo(mutableSetOf()) { it.toMc1Uuid() },
            unseenFailedDMCount = failedSendKeys.unseenFailedDmCount.toInt(),
            newestFailedDMRepeatsHeard = failedSendKeys.newestFailedDmRepeatsHeard.toInt(),
            newestFailedDMContactID = failedSendKeys.newestFailedDmContactId?.toMc1Uuid(),
        ),
        totalUnreadCounts = UnreadCounts(
            contacts = totalUnreadCounts.contacts.toInt(),
            channels = totalUnreadCounts.channels.toInt(),
            rooms = totalUnreadCounts.rooms.toInt(),
        ),
    )
}

private fun MessagePageCursor.toFfiCursorV2() = FfiMessagePageCursorV2(
    sortDateMs = secsToMs(sortDate),
    timestamp = timestamp.coerceAtLeast(0L).toUInt(),
    createdAtMs = secsToMs(createdAt),
    id = id.toFfiBytes(),
)

private fun FfiMessagePageCursorV2.toDomain() = MessagePageCursor(
    sortDate = msToSecs(sortDateMs),
    timestamp = timestamp.toLong(),
    createdAt = msToSecs(createdAtMs),
    id = id.toMc1Uuid(),
)

private fun RustMessagePageCursor.toDomain() =
    MessagePageCursor(msToSecs(sortDateMs), timestamp.toLong(), msToSecs(createdAtMs), id.toMc1Uuid())

private fun FfiMessageWindowPageV2.toDomainCursorPage(newer: Boolean) = MessageCursorPage(
    messages = messages.map { it.toDomainDto() },
    hasMore = hasMore,
    boundaryCursor = if (newer) newestCursor?.toDomain() else oldestCursor?.toDomain(),
)

private fun FfiConversationSearchHitV2.toDomainHit() = ConversationSearchHit(
    id = id.toMc1Uuid(),
    sortDate = msToSecs(sortDateMs),
    timestamp = timestamp.toLong(),
    text = text,
    senderName = senderName,
    authorKeyPrefix = authorKeyPrefix,
    isOutgoing = isOutgoing,
)

private fun FfiGlobalMessageSearchHitV2.toDomainHit(): GlobalMessageSearchHit {
    val kind = when (conversationKind) {
        RustSearchConversationKind.DIRECT -> SearchConversationKind.DIRECT
        RustSearchConversationKind.CHANNEL -> SearchConversationKind.CHANNEL
        RustSearchConversationKind.ROOM -> SearchConversationKind.ROOM
    }
    return GlobalMessageSearchHit(
        id = id.toMc1Uuid(),
        conversationID = conversationId.toMc1Uuid(),
        conversationKind = kind,
        conversationTitle = conversationTitle,
        senderName = senderName,
        authorKeyPrefix = authorKeyPrefix,
        isOutgoing = isOutgoing,
        text = text,
        sortDate = msToSecs(sortDateMs),
        timestamp = timestamp.toLong(),
    )
}

internal suspend fun RustRuntimeHostProvider.searchConversation(
    radioId: Uuid,
    target: FfiConversationTarget,
    query: ChatSearchQuery,
    limit: Int,
): List<ConversationSearchHit> {
    if (query.isEmpty || limit <= 0) return emptyList()
    val page = awaitHost().runCancellableIo { rt, cancel ->
        rt.searchConversationPage(
            radioId = radioId.toFfiRadioId(),
            target = target,
            query = FfiMessageSearchFilter(
                rawQuery = query.rawQuery,
                locale = deviceMecpLanguage(),
            ),
            cursor = null,
            limit = limit.toUInt(),
            cancel = cancel,
        )
    }
    return page.hits.map { it.toDomainHit() }
}

@Suppress("TooManyFunctions")
class RustChatThreadStore(
    private val radioIDProvider: () -> Uuid?,
    private val hostProvider: RustRuntimeHostProvider,
) : ChatThreadStore {
    override suspend fun fetchMessage(id: Uuid): MessageDto? =
        hostProvider.io { it.fetchMessageById(id.toFfiBytes())?.toDomainDto() }

    fun observeMessages(conversation: ChatConversationID, limit: Int): Flow<List<MessageDto>> {
        val rid = conversation.radioID.toFfiRadioId()
        val key = conversation.toFfiConversationKey()
        return hostProvider.observeConversationDistinct(rid, key) { rt ->
            if (limit <= 0) {
                emptyList()
            } else {
                rt.fetchMessageWindowPage(
                    target = key,
                    direction = FfiMessagePageDirection.BEFORE,
                    cursor = null,
                    offset = 0u,
                    limit = limit.toUInt(),
                    cancel = null,
                ).messages.map { it.toDomainDto() }
            }
        }
    }

    private suspend fun offsetPage(target: FfiConversationKey, limit: Int, offset: Int): List<MessageDto> {
        if (limit <= 0) return emptyList()
        val safeOffset = offset.coerceAtLeast(0)
        return hostProvider.awaitHost().runCancellableIo { rt, cancel ->
            rt.fetchMessageWindowPage(
                target = target,
                direction = FfiMessagePageDirection.BEFORE,
                cursor = null,
                offset = safeOffset.toUInt(),
                limit = limit.toUInt(),
                cancel = cancel,
            )
        }.messages.map { it.toDomainDto() }
    }

    private suspend fun cursorPage(
        target: FfiConversationKey,
        cursor: MessagePageCursor,
        newer: Boolean,
        limit: Int,
    ): MessageCursorPage = if (limit <= 0) {
        EMPTY_CURSOR_PAGE
    } else {
        val direction = if (newer) FfiMessagePageDirection.AFTER else FfiMessagePageDirection.BEFORE
        hostProvider.awaitHost().runCancellableIo { rt, cancel ->
            rt.fetchMessageWindowPage(
                target = target,
                direction = direction,
                cursor = cursor.toFfiCursorV2(),
                offset = 0u,
                limit = limit.toUInt(),
                cancel = cancel,
            )
        }.toDomainCursorPage(newer = newer)
    }

    override suspend fun fetchDirectMessages(contactID: Uuid, limit: Int, offset: Int): List<MessageDto> {
        val rid = radioIDProvider() ?: return emptyList()
        return offsetPage(dmConversationKey(rid, contactID), limit, offset)
    }

    override suspend fun fetchDirectMessagesBefore(contactID: Uuid, cursor: MessagePageCursor, limit: Int) =
        fetchDirectMessagesBeforePage(contactID, cursor, limit).messages

    override suspend fun fetchDirectMessagesBeforePage(
        contactID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ): MessageCursorPage {
        val rid = radioIDProvider() ?: return EMPTY_CURSOR_PAGE
        return cursorPage(dmConversationKey(rid, contactID), cursor, newer = false, limit = limit)
    }

    override suspend fun fetchDirectMessagesAfter(
        contactID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ): MessageCursorPage {
        val rid = radioIDProvider() ?: return EMPTY_CURSOR_PAGE
        return cursorPage(dmConversationKey(rid, contactID), cursor, newer = true, limit = limit)
    }

    override suspend fun fetchChannelMessages(radioID: Uuid, channelID: Uuid, limit: Int, offset: Int) =
        offsetPage(channelConversationKey(radioID, channelID), limit, offset)

    override suspend fun fetchChannelMessagesBefore(
        radioID: Uuid,
        channelID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ) = fetchChannelMessagesBeforePage(radioID, channelID, cursor, limit).messages

    override suspend fun fetchChannelMessagesBeforePage(
        radioID: Uuid,
        channelID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ) = cursorPage(channelConversationKey(radioID, channelID), cursor, newer = false, limit = limit)

    override suspend fun fetchChannelMessagesAfter(
        radioID: Uuid,
        channelID: Uuid,
        cursor: MessagePageCursor,
        limit: Int,
    ) = cursorPage(channelConversationKey(radioID, channelID), cursor, newer = true, limit = limit)

    override suspend fun fetchCenteredMessageWindow(
        conversation: ChatConversationID,
        targetMessageID: Uuid,
        olderCount: Int,
        newerCount: Int,
    ): CenteredMessageWindow? = hostProvider.io { rt ->
        rt.fetchCenteredMessageWindow(
            conversation.toFfiConversationKey(),
            targetMessageID.toFfiBytes(),
            olderCount.coerceAtLeast(0).toUInt(),
            newerCount.coerceAtLeast(0).toUInt(),
        )
    }?.let { w ->
        CenteredMessageWindow(
            messages = w.messages.map { it.toDomainDto() },
            hasMoreOlder = w.hasMoreOlder,
            hasMoreNewer = w.hasMoreNewer,
            oldestCursor = w.oldestCursor?.toDomain(),
            newestCursor = w.newestCursor?.toDomain(),
        )
    }

    override suspend fun fetchMessageWindow(
        conversation: ChatConversationID,
        anchorSortDate: Double?,
        floorLimit: Int,
    ): MessageWindow {
        if (floorLimit <= 0) return MessageWindow(emptyList(), hasMore = false)
        val page = hostProvider.io { rt ->
            rt.fetchMessageWindow(conversation.toFfiConversationKey(), anchorSortDate, floorLimit.toUInt())
        }
        return MessageWindow(page.messages.map { it.toDomainDto() }, page.hasMore)
    }

    override suspend fun fetchMessageRepeats(messageID: Uuid): List<MessageRepeatDto> = hostProvider.io { rt ->
        rt.fetchMessageRepeats(messageID.toFfiBytes()).map { r ->
            MessageRepeatDto(
                r.id.toMc1Uuid(),
                r.messageId.toMc1Uuid(),
                msToSecs(r.receivedAtMs),
                r.pathNodes,
                r.pathLength.toInt(),
                r.snr,
                r.rssi?.toInt(),
                r.rxLogEntryId?.toMc1Uuid(),
            )
        }
    }

    override suspend fun deleteMessage(id: Uuid) =
        hostProvider.engineMutate(EngineStoreMutation.DeleteMessage(id.toFfiBytes()))
    override suspend fun hasPendingSend(messageID: Uuid): Boolean =
        hostProvider.io { it.hasPendingSend(messageID.toFfiBytes()) }

    override suspend fun markMentionSeen(id: Uuid) =
        hostProvider.pureMutate(PureStoreMutation.MarkMentionSeen(id.toFfiBytes()))
    override suspend fun markConversationMentionsSeen(conversation: ChatConversationID): List<Uuid> =
        hostProvider.awaitHost().runBlockingWrite { it.markMentionsSeen(conversation.toDirectOrChannelTarget()) }
            .map { it.toMc1Uuid() }
    override suspend fun markFailedSendsSeen(conversation: ChatConversationID) =
        hostProvider.pureMutate(PureStoreMutation.MarkFailedSendsSeen(conversation.toFfiMutationKey()))

    override suspend fun fetchReadState(conversation: ChatConversationID): ConversationReadState? =
        hostProvider.io { rt ->
            val rid = conversation.radioID.toFfiRadioId()
            when (val key = conversation.conversation) {
                is ChatConversationID.ConversationKey.Dm ->
                    rt.fetchContact(FfiContactQuery.ById(rid, key.contactID.toFfiBytes()))?.let {
                        ConversationReadState(
                            unreadCount = it.unreadCount.toInt(),
                            lastReadWatermark = null,
                            hasUnreadReminder = it.hasUnreadReminder,
                        )
                    }
                is ChatConversationID.ConversationKey.Channel ->
                    rt.fetchChannel(FfiChannelQuery.ById(key.channelID.toFfiChannelId()))?.let {
                        ConversationReadState(
                            unreadCount = it.unreadCount.toInt(),
                            lastReadWatermark = null,
                            hasUnreadReminder = it.hasUnreadReminder,
                        )
                    }
            }
        }

    override suspend fun fetchUnreadCount(conversation: ChatConversationID): Int? =
        fetchReadState(conversation)?.unreadCount

    override suspend fun clearUnread(conversation: ChatConversationID) {
        val host = hostProvider.awaitHost()
        when (val key = conversation.conversation) {
            is ChatConversationID.ConversationKey.Dm -> host.applyPureStoreMutation(
                PureStoreMutation.ClearConversationUnread(
                    RustSearchConversationKind.DIRECT,
                    key.contactID.toFfiBytes(),
                ),
            )
            is ChatConversationID.ConversationKey.Channel -> host.applyPureStoreMutation(
                PureStoreMutation.ClearConversationUnread(
                    RustSearchConversationKind.CHANNEL,
                    key.channelID.toFfiBytes(),
                ),
            )
        }
    }

    override suspend fun searchDirectMessages(radioID: Uuid, contactID: Uuid, query: ChatSearchQuery, limit: Int) =
        hostProvider.searchConversation(
            radioID,
            FfiConversationTarget.Direct(contactID.toFfiContactId()),
            query,
            limit,
        )

    override suspend fun searchChannelMessages(radioID: Uuid, channelID: Uuid, query: ChatSearchQuery, limit: Int) =
        hostProvider.searchConversation(
            radioID,
            FfiConversationTarget.Channel(channelID.toFfiChannelId()),
            query,
            limit,
        )
}

internal class RustMessageStore(
    private val hostProvider: RustRuntimeHostProvider,
    private val devices: RustDeviceStore = RustDeviceStore(hostProvider),
) : MessageStore {
    override suspend fun fetchMessage(id: Uuid): MessageDto? =
        hostProvider.io { it.fetchMessageById(id.toFfiBytes())?.toDomainDto() }
    override suspend fun fetchDeviceNodeName(radioID: Uuid): String? = devices.fetchDeviceByRadioId(radioID)?.nodeName
    override suspend fun fetchDevice(radioID: Uuid): DeviceDto? = devices.fetchDeviceByRadioId(radioID)
}

class RustReactionStore(private val hostProvider: RustRuntimeHostProvider) : ReactionStore {
    override suspend fun fetchReactions(messageID: Uuid, limit: Int): List<ReactionDto> {
        if (limit <= 0) return emptyList()
        return hostProvider.io { rt ->
            rt.fetchReactions(messageID.toFfiBytes(), limit.toUInt()).map { it.toDomainDto() }
        }
    }

    override suspend fun fetchReactionSummary(messageID: Uuid): List<ReactionSummary> = hostProvider.io { rt ->
        rt.fetchReactionSummary(messageID.toFfiBytes()).map { it.toDomain() }
    }

    override suspend fun fetchActiveOutgoingReactions(radioID: Uuid): List<OutgoingReactionRow> =
        hostProvider.io { rt ->
            rt.fetchActiveOutgoingReactions(radioID.toFfiRadioId()).map { OutgoingReactionRow.from(it.toDomainDto()) }
        }

    override suspend fun reactionExists(messageID: Uuid, senderName: String, emoji: String): Boolean =
        hostProvider.io { it.reactionExists(messageID.toFfiBytes(), senderName, emoji) }
}

@Suppress("TooManyFunctions")
class RustContactStore(private val hostProvider: RustRuntimeHostProvider) : ContactStore {
    override fun observeContacts(radioID: Uuid): Flow<List<ContactDto>> = radioID.toFfiRadioId().let { rid ->
        hostProvider.observeRadioDistinct(rid, { it.contacts }) { rt ->
            rt.fetchContacts(rid, FfiContactListFilter.ALL).map { it.toDomainDto() }
        }
    }

    override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> = hostProvider.io { rt ->
        rt.fetchContacts(radioID.toFfiRadioId(), FfiContactListFilter.ALL).map { it.toDomainDto() }
    }

    override suspend fun countContacts(radioID: Uuid): Int = hostProvider.io { rt ->
        rt.fetchContactIds(radioID.toFfiRadioId()).size
    }

    override suspend fun fetchBlockedContacts(radioID: Uuid): List<ContactDto> = hostProvider.io { rt ->
        rt.fetchContacts(radioID.toFfiRadioId(), FfiContactListFilter.BLOCKED).map { it.toDomainDto() }
    }

    override suspend fun fetchConversations(radioID: Uuid): List<ContactDto> = hostProvider.io { rt ->
        rt.fetchContacts(radioID.toFfiRadioId(), FfiContactListFilter.CONVERSATIONS).map { it.toDomainDto() }
    }

    override suspend fun fetchContact(id: Uuid): ContactDto? = hostProvider.io {
        it.fetchContact(FfiContactQuery.ById(null, id.toFfiBytes()))?.toDomainDto()
    }

    override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = hostProvider.io {
        it.fetchContact(FfiContactQuery.ByPublicKey(radioID.toFfiRadioId(), publicKey))?.toDomainDto()
    }

    override suspend fun fetchContactByPrefix(radioID: Uuid, publicKeyPrefix: ByteArray): PrefixMatch =
        hostProvider.io {
            it.fetchContactByPrefix(radioID.toFfiRadioId(), publicKeyPrefix).toDomain()
        }

    override suspend fun updateContactAvatar(contactID: Uuid, imageData: ByteArray?): ContactDto? {
        val host = hostProvider.awaitHost()
        val bytes = imageData?.takeIf { it.isNotEmpty() }
        val updatedAtMs = host.nowUnixSecs().toLong() * MILLIS_PER_SECOND_LONG
        return host.runBlockingWrite { rt ->
            rt.updateContactAvatarReturning(contactID.toFfiContactId(), bytes, updatedAtMs)
        }?.toDomainDto(avatarImageData = bytes)
    }

    override suspend fun updateContactLocalFields(id: Uuid, patch: ContactLocalFieldsPatch): Boolean = try {
        val host = hostProvider.awaitHost()
        val updated = host.runBlockingWrite { rt ->
            rt.updateContactLocalFieldsReturning(
                contactId = id.toFfiContactId(),
                nickname = patch.nickname.toFfiStringPatch(),
                isBlocked = patch.isBlocked,
                isFavorite = patch.isFavorite,
                clearRemoteCli = patch.clearRemoteCli,
                isPinned = patch.isPinned,
                isMuted = patch.isMuted,
                ocv = patch.ocv.toFfiOcvPatch(),
                clock = host.currentClock(),
            )
        }
        updated != null
    } catch (_: FfiException.NotFound) {
        false
    }

    override suspend fun deleteContact(id: Uuid) =
        hostProvider.engineMutate(EngineStoreMutation.DeleteContact(id.toFfiBytes()))

    override suspend fun deleteContacts(
        radioID: Uuid,
        publicKeys: Collection<ByteArray>,
        skippingPublicKeys: suspend () -> Set<String>,
    ): List<Uuid> {
        if (publicKeys.isEmpty()) return emptyList()
        val requestedHex = publicKeys.mapTo(HashSet(publicKeys.size)) { it.toUppercaseHex() }
        val skipped = skippingPublicKeys()
        val candidates = fetchContacts(radioID).filter { contact ->
            val hex = contact.publicKey.toUppercaseHex()
            hex in requestedHex && hex !in skipped
        }
        if (candidates.isEmpty()) return emptyList()
        val finalSkipped = skippingPublicKeys()
        val contactIds = candidates
            .filter { it.publicKey.toUppercaseHex() !in finalSkipped }
            .map { it.id.toFfiContactId() }
        if (contactIds.isEmpty()) return emptyList()
        val result = hostProvider.write { rt ->
            rt.removeContacts(radioID.toFfiRadioId(), contactIds)
        }
        return result.removedIds.map { it.toMc1Uuid() }
    }

    override suspend fun deleteMessagesForContact(contactID: Uuid) = hostProvider.clearDirectConversation(contactID)

    override suspend fun clearDirectConversation(radioID: Uuid, contactID: Uuid) {
        val host = hostProvider.awaitHost()
        host.runBlockingWrite { rt ->
            rt.clearConversation(
                radioId = radioID.toFfiRadioId(),
                target = FfiConversationTarget.Direct(contactID.toFfiContactId()),
                clock = host.currentClock(),
            )
        }
    }
    override suspend fun clearUnreadCount(contactID: Uuid) = hostProvider.pureMutate(
        PureStoreMutation.ClearConversationUnread(RustSearchConversationKind.DIRECT, contactID.toFfiBytes()),
    )
    override suspend fun clearUnreadMentionCount(contactID: Uuid) =
        hostProvider.pureMutate(PureStoreMutation.ClearContactUnreadMentions(contactID.toFfiBytes()))

    override suspend fun removeFromWatchlist(contactID: Uuid, radioID: Uuid): ContactDto {
        try {
            hostProvider.engineMutate(
                EngineStoreMutation.RemoveContactFromWatchlist(radioID.toFfiRadioId(), contactID.toFfiBytes()),
            )
        } catch (error: FfiException.NotFound) {
            throw ContactStoreError.ContactNotFound().apply { initCause(error) }
        } catch (error: FfiException.InvalidArgument) {
            throw ContactStoreError.InvalidData().apply { initCause(error) }
        }
        return fetchContact(contactID) ?: throw ContactStoreError.ContactNotFound()
    }

    override suspend fun touchContactHeard(radioID: Uuid, publicKey: ByteArray, atEpochSeconds: Long): Boolean {
        val host = hostProvider.awaitHost()
        return host.runBlockingWrite {
            it.touchContactHeard(
                radioID.toFfiRadioId(),
                publicKey.toFfiPublicKey(),
                atEpochSeconds.toDouble(),
                host.nowUnixSecs(),
            )
        }
    }
}

private suspend fun RustRuntimeHostProvider.clearDirectConversation(contactID: Uuid) {
    val host = awaitHost()
    val contact = host.runBlockingIo { rt ->
        rt.fetchContact(FfiContactQuery.ById(null, contactID.toFfiBytes()))
    } ?: return
    host.runBlockingWrite { rt ->
        rt.clearConversation(
            radioId = contact.radioId.toMc1Uuid().toFfiRadioId(),
            target = FfiConversationTarget.Direct(contactID.toFfiContactId()),
            clock = host.currentClock(),
        )
    }
}

@Suppress("TooManyFunctions")
class RustConversationListStore(private val hostProvider: RustRuntimeHostProvider) :
    ConversationListStore,
    ConversationListWrites,
    ChannelStore {
    override fun observeConversationListSnapshot(radioID: Uuid): Flow<ConversationListSnapshot> =
        radioID.toFfiRadioId().let { rid ->
            hostProvider.observeRadioDistinct(
                rid,
                { it.contacts + it.channels + it.rooms + it.messages },
            ) { rt ->
                rt.fetchConversationListSnapshot(rid, null).toDomainSnapshot()
            }
        }

    override suspend fun fetchConversationListSnapshot(radioID: Uuid): ConversationListSnapshot =
        hostProvider.awaitHost().runCancellableIo { rt, cancel ->
            rt.fetchConversationListSnapshot(radioID.toFfiRadioId(), cancel)
        }.toDomainSnapshot()

    override fun observeConversationContacts(radioID: Uuid): Flow<List<ContactDto>> =
        radioID.toFfiRadioId().let { rid ->
            hostProvider.observeRadioDistinct(rid, { it.contacts }) { rt ->
                rt.fetchContacts(rid, FfiContactListFilter.CONVERSATIONS).map { it.toDomainDto() }
            }
        }

    override fun observeChannels(radioID: Uuid): Flow<List<ChannelDto>> = radioID.toFfiRadioId().let { rid ->
        hostProvider.observeRadioDistinct(rid, { it.channels }) { rt ->
            rt.fetchChannels(rid).map { it.toDomainDto() }
        }
    }

    override fun observeRoomMemberships(radioID: Uuid): Flow<List<RoomMembershipDto>> =
        radioID.toFfiRadioId().let { rid ->
            hostProvider.observeRadioDistinct(rid, { it.rooms }) { rt ->
                rt.fetchRoomMemberships(FfiRoomMembershipQuery.ByRadio(rid, connectedOnly = false))
                    .map { it.toDomainDto() }
            }
        }

    override suspend fun fetchConversationContacts(radioID: Uuid): List<ContactDto> = hostProvider.io { rt ->
        rt.fetchContacts(radioID.toFfiRadioId(), FfiContactListFilter.CONVERSATIONS).map { it.toDomainDto() }
    }

    override suspend fun fetchContactIDs(radioID: Uuid): Set<Uuid> = hostProvider.io { rt ->
        rt.fetchContactIds(radioID.toFfiRadioId()).mapTo(mutableSetOf()) { it.toMc1Uuid() }
    }

    override suspend fun fetchChannels(radioID: Uuid): List<ChannelDto> =
        hostProvider.io { rt -> rt.fetchChannels(radioID.toFfiRadioId()).map { it.toDomainDto() } }

    override suspend fun fetchChannel(radioID: Uuid, index: Int): ChannelDto? = hostProvider.io {
        it.fetchChannel(FfiChannelQuery.ByIndex(radioID.toFfiRadioId(), index.toUByte()))?.toDomainDto()
    }

    override suspend fun fetchChannelBySecret(radioID: Uuid, secret: ByteArray): ChannelDto? = hostProvider.io {
        it.fetchChannel(FfiChannelQuery.BySecret(radioID.toFfiRadioId(), secret.toFfiChannelSecret16()))?.toDomainDto()
    }

    override suspend fun fetchRadioChannelSlots(radioID: Uuid): List<RadioChannelSlot> = hostProvider.io { rt ->
        rt.fetchRadioChannelSlots(radioID.toFfiRadioId()).map { binding ->
            RadioChannelSlot(slotIndex = binding.slotIndex.toInt(), channelID = binding.channelId.toMc1Uuid())
        }
    }

    override suspend fun deleteMessagesForChannel(radioID: Uuid, channelID: Uuid) =
        clearChannelConversation(radioID, channelID)

    override suspend fun clearChannelConversation(radioID: Uuid, channelID: Uuid) {
        val host = hostProvider.awaitHost()
        host.runBlockingWrite { rt ->
            rt.clearConversation(
                radioId = radioID.toFfiRadioId(),
                target = FfiConversationTarget.Channel(channelID.toFfiChannelId()),
                clock = host.currentClock(),
            )
        }
    }

    override suspend fun updateChannelFloodScope(channelID: Uuid, scope: ChannelFloodScope) =
        setChannelFloodScope(channelID, scope)

    override suspend fun clearChannelUnreadCount(channelID: Uuid) = hostProvider.pureMutate(
        PureStoreMutation.ClearConversationUnread(RustSearchConversationKind.CHANNEL, channelID.toFfiBytes()),
    )

    override suspend fun fetchRoomMemberships(radioID: Uuid): List<RoomMembershipDto> = hostProvider.io { rt ->
        rt.fetchRoomMemberships(FfiRoomMembershipQuery.ByRadio(radioID.toFfiRadioId(), connectedOnly = false))
            .map { it.toDomainDto() }
    }

    override suspend fun searchGlobalMessages(
        radioID: Uuid,
        query: ChatSearchQuery,
        filter: ChatFilter,
        limit: Int,
    ): List<GlobalMessageSearchHit> {
        if (query.isEmpty || limit <= 0) return emptyList()
        val page = hostProvider.awaitHost().runCancellableIo { rt, cancel ->
            rt.searchGlobalMessagesPage(
                radioId = radioID.toFfiRadioId(),
                query = FfiMessageSearchFilter(
                    rawQuery = query.rawQuery,
                    locale = deviceMecpLanguage(),
                    scope = FfiGlobalSearchScope(
                        includeDirect = filter.includesDirectMessages,
                        includeChannels = filter.includesChannels,
                        includeRooms = filter.includesRooms,
                    ),
                ),
                cursor = null,
                limit = limit.toUInt(),
                cancel = cancel,
            )
        }
        return page.hits.map { it.toDomainHit() }
    }

    override suspend fun fetchFailedSendConversationKeys(radioID: Uuid): FailedSendConversationKeys =
        hostProvider.io { it.fetchFailedSendConversationKeys(radioID.toFfiRadioId()) }.let { k ->
            FailedSendConversationKeys(
                contactIDs = k.contactIds.mapTo(mutableSetOf()) { it.toMc1Uuid() },
                channelIDs = k.channelIds.mapTo(mutableSetOf()) { it.toMc1Uuid() },
                roomMembershipIDs = k.roomMembershipIds.mapTo(mutableSetOf()) { it.toMc1Uuid() },
                unseenFailedDMCount = k.unseenFailedDmCount.toInt(),
                newestFailedDMRepeatsHeard = k.newestFailedDmRepeatsHeard.toInt(),
                newestFailedDMContactID = k.newestFailedDmContactId?.toMc1Uuid(),
            )
        }

    override suspend fun fetchLastContactMessages(
        radioID: Uuid,
        contactIDs: List<Uuid>,
        limit: Int,
    ): Map<Uuid, List<MessageDto>> {
        if (contactIDs.isEmpty() || limit <= 0) return contactIDs.associateWith { emptyList() }
        val entries = hostProvider.io {
            it.fetchLastMessages(
                radioID.toFfiRadioId(),
                contactIDs.distinct().map(Uuid::toFfiBytes),
                emptyList(),
                limit.toUInt(),
            )
        }
        val byId = entries.associate { it.conversationId.toMc1Uuid() to it.messages.map { m -> m.toDomainDto() } }
        return contactIDs.associateWith { byId[it].orEmpty() }
    }

    override suspend fun fetchChannelById(id: Uuid): ChannelDto? =
        hostProvider.io { it.fetchChannel(FfiChannelQuery.ById(id.toFfiChannelId()))?.toDomainDto() }

    suspend fun setChannelFloodScope(channelID: Uuid, scope: FloodScope) {
        hostProvider.write { rt ->
            rt.updateChannelPreferencesReturning(
                channelId = channelID.toFfiChannelId(),
                floodScope = scope.toFfi(),
            )
        }
    }

    override suspend fun setChannelFloodScope(channelID: Uuid, scope: ChannelFloodScope) {
        hostProvider.write { rt ->
            rt.updateChannelPreferencesReturning(
                channelId = channelID.toFfiChannelId(),
                floodScope = scope.toFfiScope(),
            )
        }
    }

    override suspend fun fetchLastChannelMessages(
        channels: List<ChannelPreviewKey>,
        limit: Int,
    ): Map<Uuid, List<MessageDto>> {
        if (channels.isEmpty() || limit <= 0) return channels.associate { it.id to emptyList() }
        val host = hostProvider.awaitHost()
        val byId = HashMap<Uuid, List<MessageDto>>(channels.size)
        for ((radioId, group) in channels.groupBy { it.radioID }) {
            val entries = host.runBlockingIo {
                it.fetchLastMessages(
                    radioId.toFfiRadioId(),
                    emptyList(),
                    group.map { ch -> ch.id.toFfiChannelId() },
                    limit.toUInt(),
                )
            }
            for (entry in entries) byId[entry.conversationId.toMc1Uuid()] = entry.messages.map { it.toDomainDto() }
        }
        return channels.associate { it.id to byId[it.id].orEmpty() }
    }

    override suspend fun setContactMuted(contactID: Uuid, isMuted: Boolean) {
        val host = hostProvider.awaitHost()
        host.runBlockingWrite { rt ->
            rt.updateContactLocalFieldsReturning(
                contactId = contactID.toFfiContactId(),
                nickname = FfiStringPatch.Unchanged,
                isBlocked = null,
                isFavorite = null,
                clearRemoteCli = false,
                isPinned = null,
                isMuted = isMuted,
                ocv = FfiOcvPatch.Unchanged,
                clock = host.currentClock(),
            )
        }
    }

    override suspend fun setChannelNotificationLevel(channelID: Uuid, level: NotificationLevel) {
        hostProvider.write { rt ->
            rt.updateChannelPreferencesReturning(
                channelId = channelID.toFfiChannelId(),
                notificationLevel = level.raw.toUByte(),
            )
        }
    }

    override suspend fun setSessionNotificationLevel(sessionID: Uuid, level: NotificationLevel) {
        hostProvider.write { rt ->
            rt.updateRoomMembershipPreferencesReturning(
                roomMembershipId = sessionID.toFfiBytes(),
                notificationLevel = level.raw.toUByte(),
            )
        }
    }

    override suspend fun setContactPinned(contactID: Uuid, isPinned: Boolean) = hostProvider.pureMutate(
        PureStoreMutation.SetConversationPinned(RustSearchConversationKind.DIRECT, contactID.toFfiBytes(), isPinned),
    )

    override suspend fun setChannelPinned(channelID: Uuid, isPinned: Boolean) {
        hostProvider.write { rt ->
            rt.updateChannelPreferencesReturning(
                channelId = channelID.toFfiChannelId(),
                isPinned = isPinned,
            )
        }
    }

    override suspend fun setSessionPinned(sessionID: Uuid, isPinned: Boolean) {
        hostProvider.write { rt ->
            rt.updateRoomMembershipPreferencesReturning(
                roomMembershipId = sessionID.toFfiBytes(),
                isPinned = isPinned,
            )
        }
    }

    override suspend fun clearDirectConversation(contactID: Uuid) = hostProvider.clearDirectConversation(contactID)

    override suspend fun leaveRoom(room: RoomMembershipDto) =
        hostProvider.awaitHost().execRemoteOp { rt, c -> rt.leaveRoom(room.id.toFfiBytes(), c) }

    override suspend fun setConversationReadState(conversation: Conversation, isRead: Boolean) {
        val kind = when (conversation) {
            is Conversation.Direct -> RustSearchConversationKind.DIRECT
            is Conversation.Channel -> RustSearchConversationKind.CHANNEL
            is Conversation.Room -> RustSearchConversationKind.ROOM
        }
        hostProvider.pureMutate(PureStoreMutation.SetConversationReadState(kind, conversation.id.toFfiBytes(), isRead))
    }
}

private fun FieldPatch<String>.toFfiStringPatch(): FfiStringPatch = when (this) {
    FieldPatch.Unchanged -> FfiStringPatch.Unchanged
    FieldPatch.Clear -> FfiStringPatch.Clear
    is FieldPatch.Set -> value.trim().takeIf { it.isNotEmpty() }?.let { FfiStringPatch.Set(it) } ?: FfiStringPatch.Clear
}

private fun FieldPatch<ContactOcvPatchValue>.toFfiOcvPatch(): FfiOcvPatch = when (this) {
    FieldPatch.Unchanged -> FfiOcvPatch.Unchanged
    FieldPatch.Clear -> FfiOcvPatch.Clear
    is FieldPatch.Set -> FfiOcvPatch.Set(preset = value.preset, customArray = value.customArray)
}
