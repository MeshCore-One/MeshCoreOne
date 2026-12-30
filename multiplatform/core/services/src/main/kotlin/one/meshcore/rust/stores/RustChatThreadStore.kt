@file:Suppress("TooManyFunctions")

package one.meshcore.rust.stores

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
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
import one.meshcore.channel.ChannelStore
import one.meshcore.channel.RadioChannelSlot
import one.meshcore.chat.CenteredMessageWindow
import one.meshcore.chat.ChannelPreviewKey
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatFilter
import one.meshcore.chat.ChatSearchQuery
import one.meshcore.chat.ChatThreadStore
import one.meshcore.chat.Conversation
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
import one.meshcore.chat.postFilterGlobalSearchHits
import one.meshcore.chat.postFilterSearchHits
import one.meshcore.chat.reactions.ReactionStore
import one.meshcore.contact.ContactLocalFieldsPatch
import one.meshcore.contact.ContactOcvPatchValue
import one.meshcore.contact.ContactStore
import one.meshcore.contact.ContactStoreError
import one.meshcore.contact.FieldPatch
import one.meshcore.contact.PrefixMatch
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
import one.meshcore.model.RouteType
import one.meshcore.model.TextType
import one.meshcore.model.Uuid
import one.meshcore.remotenode.execRemoteOp
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toFfiChannelId
import one.meshcore.rust.ffi.toFfiChannelSecret16
import one.meshcore.rust.ffi.toFfiPublicKey
import one.meshcore.rust.ffi.toFfiRadioId
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.observeDistinct
import uniffi.mc1_ffi.DirectOrChannelTarget
import uniffi.mc1_ffi.EngineStoreMutation
import uniffi.mc1_ffi.FfiChannelQuery
import uniffi.mc1_ffi.FfiContactListFilter
import uniffi.mc1_ffi.FfiContactQuery
import uniffi.mc1_ffi.FfiConversationKey
import uniffi.mc1_ffi.FfiConversationMutationKey
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiGlobalSearchScope
import uniffi.mc1_ffi.FfiMessageContent
import uniffi.mc1_ffi.FfiMessageCursorPage
import uniffi.mc1_ffi.FfiMessageView
import uniffi.mc1_ffi.FfiOcvPatch
import uniffi.mc1_ffi.FfiReactionSummary
import uniffi.mc1_ffi.FfiRoomMembershipQuery
import uniffi.mc1_ffi.FfiStringPatch
import uniffi.mc1_ffi.PureStoreMutation
import uniffi.mc1_store.BroadcastDeliveryStatus as RustBroadcastDeliveryStatus
import uniffi.mc1_store.ChannelDto as RustChannelRow
import uniffi.mc1_store.ChannelKind as RustChannelKind
import uniffi.mc1_store.ContactDto as RustContactRow
import uniffi.mc1_store.ContactNodeType as RustContactNodeType
import uniffi.mc1_store.ConversationSearchHit as RustConversationSearchHit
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
    lastModified = lastModified.toLong(),
    lastHeardTimestamp = lastHeardTimestamp?.toLong(),
    isBlocked = isBlocked,
    isMuted = isMuted,
    isFavorite = isFavorite,
    isPinned = isPinned,
    unreadCount = unreadCount.toInt(),
    unreadMentionCount = unreadMentionCount.toInt(),
    lastReadWatermark = lastReadWatermark,
    hasUnreadReminder = hasUnreadReminder,
    nickname = nickname,
    lastMessageDate = lastMessageDate,
    ocvPreset = ocvPreset,
    customOCVArrayString = customOcvArrayString,
    avatarImageData = avatarImageData,
    isMyNode = isMyNode,
    myNodeFirmwareVersion = myNodeFirmwareVersion,
    isVirtualLocalCli = isVirtualLocalCli,
    textRulesId = id.toMc1Uuid(),
    avatarCacheKey = avatarImageData?.takeIf { it.isNotEmpty() }?.let(::avatarMemoryCacheKey)
        ?: if (hasAvatar) rustAvatarCacheKey(publicKey, avatarUpdatedAt) else null,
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
        isEnabled = isEnabled,
        unreadCount = unreadCount.toInt(),
        unreadMentionCount = unreadMentionCount.toInt(),
        lastReadWatermark = lastReadWatermark,
        hasUnreadReminder = hasUnreadReminder,
        notificationLevel = NotificationLevel.fromRaw(notificationLevel.toInt()) ?: NotificationLevel.ALL,
        isPinned = isPinned,
        floodScopeModeRawValue = modeRaw,
        regionScope = region,
        lastMessageDate = lastMessageDate,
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
    receivedAt = receivedAt,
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
    createdAt = createdAt,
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
    sortDateRaw = sortDate,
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

private fun MessagePageCursor.toFfiCursor() =
    RustMessagePageCursor(sortDate, timestamp.coerceAtLeast(0L).toUInt(), createdAt, id.toFfiBytes())

private fun RustMessagePageCursor.toDomain() =
    MessagePageCursor(sortDate, timestamp.toLong(), createdAt, id.toMc1Uuid())

private fun FfiMessageCursorPage.toDomainCursorPage() = MessageCursorPage(
    messages = messages.map { it.toDomainDto() },
    hasMore = hasMore,
    boundaryCursor = boundaryCursor?.toDomain(),
)

internal suspend fun RustRuntimeHostProvider.searchConversation(
    target: FfiConversationKey,
    query: ChatSearchQuery,
    limit: Int,
): List<ConversationSearchHit> {
    if (query.isEmpty || limit <= 0) return emptyList()
    val raw: List<RustConversationSearchHit> = awaitHost().runCancellableIo { rt, cancel ->
        rt.searchConversationMessages(target, query.rawQuery, limit.toUInt(), cancel)
    }
    return withContext(Dispatchers.Default) {
        raw.map {
            ConversationSearchHit(
                id = it.id.toMc1Uuid(),
                sortDate = it.sortDate,
                timestamp = it.timestamp.toLong(),
                text = it.text,
                senderName = it.senderName,
                authorKeyPrefix = it.authorKeyPrefix,
                isOutgoing = it.isOutgoing,
            )
        }.postFilterSearchHits(query).take(limit)
    }
}

@Suppress("TooManyFunctions")
class RustChatThreadStore(
    private val radioIDProvider: () -> Uuid?,
    private val hostProvider: RustRuntimeHostProvider,
) : ChatThreadStore {
    override suspend fun fetchMessage(id: Uuid): MessageDto? =
        hostProvider.io { it.fetchMessageById(id.toFfiBytes())?.toDomainDto() }

    private suspend fun offsetPage(target: FfiConversationKey, limit: Int, offset: Int): List<MessageDto> {
        if (limit <= 0) return emptyList()
        val safeOffset = offset.coerceAtLeast(0)
        val window = hostProvider.io {
            it.fetchMessageWindow(target, null, (safeOffset + limit).toUInt())
        }
        if (safeOffset == 0) return window.messages.map { it.toDomainDto() }
        val end = (window.messages.size - safeOffset).coerceAtLeast(0)
        val start = (end - limit).coerceAtLeast(0)
        return window.messages.subList(start, end).map { it.toDomainDto() }
    }

    private suspend fun cursorPage(
        target: FfiConversationKey,
        cursor: MessagePageCursor,
        newer: Boolean,
        limit: Int,
    ): MessageCursorPage = if (limit <= 0) {
        EMPTY_CURSOR_PAGE
    } else {
        hostProvider.io {
            it.fetchMessageCursorPage(target, cursor.toFfiCursor(), newer, limit.toUInt())
        }.toDomainCursorPage()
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
                r.receivedAt,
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
                            lastReadWatermark = it.lastReadWatermark,
                            hasUnreadReminder = it.hasUnreadReminder,
                        )
                    }
                is ChatConversationID.ConversationKey.Channel ->
                    rt.fetchChannel(FfiChannelQuery.ById(key.channelID.toFfiChannelId()))?.let {
                        ConversationReadState(
                            unreadCount = it.unreadCount.toInt(),
                            lastReadWatermark = it.lastReadWatermark,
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
        hostProvider.searchConversation(dmConversationKey(radioID, contactID), query, limit)

    override suspend fun searchChannelMessages(radioID: Uuid, channelID: Uuid, query: ChatSearchQuery, limit: Int) =
        hostProvider.searchConversation(channelConversationKey(radioID, channelID), query, limit)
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
        hostProvider.observeDistinct({ it.contacts }) { rt ->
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
        host.applyPureStoreMutation(
            PureStoreMutation.UpdateContactAvatar(contactID.toFfiBytes(), bytes, host.nowUnixSecs().toDouble()),
        )
        return fetchContact(contactID)
    }

    override suspend fun updateContactLocalFields(id: Uuid, patch: ContactLocalFieldsPatch): Boolean = try {
        hostProvider.engineMutate(
            EngineStoreMutation.UpdateContactLocalFields(
                contactId = id.toFfiBytes(),
                nickname = patch.nickname.toFfiStringPatch(),
                isBlocked = patch.isBlocked,
                isFavorite = patch.isFavorite,
                clearRemoteCli = patch.clearRemoteCli,
                isPinned = patch.isPinned,
                isMuted = patch.isMuted,
                ocv = patch.ocv.toFfiOcvPatch(),
            ),
        )
        true
    } catch (_: FfiException.NotFound) {
        false
    }

    override suspend fun deleteContact(id: Uuid) =
        hostProvider.engineMutate(EngineStoreMutation.DeleteContact(id.toFfiBytes()))
    override suspend fun deleteMessagesForContact(contactID: Uuid) = hostProvider.deleteDirectConversation(contactID)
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

private suspend fun RustRuntimeHostProvider.deleteDirectConversation(contactID: Uuid) =
    engineMutate(EngineStoreMutation.DeleteConversationMessages(DirectOrChannelTarget.Direct(contactID.toFfiBytes())))

@Suppress("TooManyFunctions")
class RustConversationListStore(private val hostProvider: RustRuntimeHostProvider) :
    ConversationListStore,
    ConversationListWrites,
    ChannelStore {
    override fun observeConversationContacts(radioID: Uuid): Flow<List<ContactDto>> =
        radioID.toFfiRadioId().let { rid ->
            hostProvider.observeDistinct({ it.contacts }) { rt ->
                rt.fetchContacts(rid, FfiContactListFilter.CONVERSATIONS).map { it.toDomainDto() }
            }
        }

    override fun observeChannels(radioID: Uuid): Flow<List<ChannelDto>> = radioID.toFfiRadioId().let { rid ->
        hostProvider.observeDistinct({ it.channels }) { rt -> rt.fetchChannels(rid).map { it.toDomainDto() } }
    }

    override fun observeRoomMemberships(radioID: Uuid): Flow<List<RoomMembershipDto>> =
        radioID.toFfiRadioId().let { rid ->
            hostProvider.observeDistinct({ it.rooms }) { rt ->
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

    override suspend fun deleteMessagesForChannel(radioID: Uuid, channelID: Uuid) = hostProvider.engineMutate(
        EngineStoreMutation.DeleteConversationMessages(
            DirectOrChannelTarget.Channel(radioID.toFfiRadioId(), channelID.toFfiChannelId()),
        ),
    )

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
        val rawHits = hostProvider.awaitHost().runCancellableIo { rt, cancel ->
            rt.searchGlobalMessages(
                radioID.toFfiRadioId(),
                query.rawQuery,
                FfiGlobalSearchScope(
                    includeDirect = filter.includesDirectMessages,
                    includeChannels = filter.includesChannels,
                    includeRooms = filter.includesRooms,
                ),
                limit.toUInt(),
                cancel,
            )
        }
        return withContext(Dispatchers.Default) {
            rawHits.map { h ->
                val kind = when (h.conversationKind) {
                    RustSearchConversationKind.DIRECT -> SearchConversationKind.DIRECT
                    RustSearchConversationKind.CHANNEL -> SearchConversationKind.CHANNEL
                    RustSearchConversationKind.ROOM -> SearchConversationKind.ROOM
                }
                GlobalMessageSearchHit(
                    id = h.id.toMc1Uuid(),
                    conversationID = h.conversationId.toMc1Uuid(),
                    conversationKind = kind,
                    conversationTitle = h.conversationTitle,
                    senderName = h.senderName,
                    authorKeyPrefix = h.authorKeyPrefix,
                    isOutgoing = h.isOutgoing,
                    text = h.text,
                    sortDate = h.sortDate,
                    timestamp = h.timestamp.toLong(),
                )
            }.postFilterGlobalSearchHits(query).take(limit)
        }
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

    suspend fun setChannelFloodScope(channelID: Uuid, scope: FloodScope) =
        hostProvider.pureMutate(PureStoreMutation.SetChannelFloodScope(channelID.toFfiChannelId(), scope.toFfi()))

    override suspend fun setChannelFloodScope(channelID: Uuid, scope: ChannelFloodScope) =
        hostProvider.pureMutate(PureStoreMutation.SetChannelFloodScope(channelID.toFfiChannelId(), scope.toFfiScope()))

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

    override suspend fun setContactMuted(contactID: Uuid, isMuted: Boolean) = hostProvider.engineMutate(
        EngineStoreMutation.UpdateContactLocalFields(
            contactId = contactID.toFfiBytes(),
            nickname = FfiStringPatch.Unchanged,
            isBlocked = null,
            isFavorite = null,
            clearRemoteCli = false,
            isPinned = null,
            isMuted = isMuted,
            ocv = FfiOcvPatch.Unchanged,
        ),
    )

    override suspend fun setChannelNotificationLevel(channelID: Uuid, level: NotificationLevel) =
        hostProvider.pureMutate(
            PureStoreMutation.SetChannelNotificationLevel(channelID.toFfiChannelId(), level.raw.toUByte()),
        )

    override suspend fun setSessionNotificationLevel(sessionID: Uuid, level: NotificationLevel) =
        hostProvider.pureMutate(PureStoreMutation.SetRoomNotificationLevel(sessionID.toFfiBytes(), level.raw.toUByte()))

    override suspend fun setContactPinned(contactID: Uuid, isPinned: Boolean) = hostProvider.pureMutate(
        PureStoreMutation.SetConversationPinned(RustSearchConversationKind.DIRECT, contactID.toFfiBytes(), isPinned),
    )

    override suspend fun setChannelPinned(channelID: Uuid, isPinned: Boolean) = hostProvider.pureMutate(
        PureStoreMutation.SetConversationPinned(RustSearchConversationKind.CHANNEL, channelID.toFfiBytes(), isPinned),
    )

    override suspend fun setSessionPinned(sessionID: Uuid, isPinned: Boolean) = hostProvider.pureMutate(
        PureStoreMutation.SetConversationPinned(RustSearchConversationKind.ROOM, sessionID.toFfiBytes(), isPinned),
    )

    override suspend fun clearDirectConversation(contactID: Uuid) = hostProvider.deleteDirectConversation(contactID)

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
