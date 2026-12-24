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
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessageRepeatDto
import one.meshcore.backup.ReactionDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.channel.ChannelStore
import one.meshcore.chat.CenteredMessageWindow
import one.meshcore.chat.ChannelPreviewKey
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatFilter
import one.meshcore.chat.ChatSearchQuery
import one.meshcore.chat.ChatThreadStore
import one.meshcore.chat.Conversation
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.ConversationListWrites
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
import one.meshcore.contact.ContactStore
import one.meshcore.contact.ContactStoreError
import one.meshcore.model.ChannelFloodScope
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.NotificationLevel
import one.meshcore.model.RouteType
import one.meshcore.model.TextType
import one.meshcore.model.Uuid
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.observeDistinct
import one.meshcore.rustffi.toFfiBytes
import one.meshcore.rustffi.toMc1Uuid
import uniffi.mc1_ffi.FfiChannelQuery
import uniffi.mc1_ffi.FfiContactListFilter
import uniffi.mc1_ffi.FfiContactQuery
import uniffi.mc1_ffi.FfiConversationKey
import uniffi.mc1_ffi.FfiConversationMutationKey
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiGlobalSearchScope
import uniffi.mc1_ffi.FfiRemoteSessionQuery
import uniffi.mc1_ffi.FfiStoreMutation
import uniffi.mc1_store.ChannelFloodScope as RustChannelFloodScope
import uniffi.mc1_store.ChannelWithLocalMeta as RustChannelRow
import uniffi.mc1_store.ContactWithAvatarMeta as RustContactRow
import uniffi.mc1_store.ConversationSearchHit as RustConversationSearchHit
import uniffi.mc1_store.MessagePageCursor as RustMessagePageCursor
import uniffi.mc1_store.MessageSummaryCursorPage as RustMessageCursorPage
import uniffi.mc1_store.MessageSummaryRow as RustMessageRow
import uniffi.mc1_store.SearchConversationKind as RustSearchConversationKind

private const val MECP_CANDIDATE_FLOOR = 200
private val EMPTY_CURSOR_PAGE = MessageCursorPage(emptyList(), hasMore = false, boundaryCursor = null)

internal fun dmConversationKey(radioId: Uuid, contactId: Uuid) =
    FfiConversationKey.Direct(radioId.toFfiBytes(), contactId.toFfiBytes())

internal fun channelConversationKey(radioId: Uuid, channelIndex: Int) =
    FfiConversationKey.Channel(radioId.toFfiBytes(), channelIndex.toUByte())

internal fun roomConversationKey(radioId: ByteArray, sessionId: Uuid) =
    FfiConversationKey.Room(radioId, sessionId.toFfiBytes())

internal fun ChatConversationID.toFfiConversationKey(): FfiConversationKey = when (val k = conversation) {
    is ChatConversationID.ConversationKey.Dm -> dmConversationKey(radioID, k.contactID)
    is ChatConversationID.ConversationKey.Channel -> channelConversationKey(radioID, k.channelIndex)
}

internal fun ChatConversationID.toFfiMutationKey(): FfiConversationMutationKey = when (val k = conversation) {
    is ChatConversationID.ConversationKey.Dm -> FfiConversationMutationKey.Direct(k.contactID.toFfiBytes())
    is ChatConversationID.ConversationKey.Channel ->
        FfiConversationMutationKey.Channel(radioID.toFfiBytes(), k.channelIndex.toUByte())
}

fun RustContactRow.toDomainDto(avatarImageData: ByteArray? = null): ContactDto {
    val c = contact
    return ContactDto(
        id = c.id.toMc1Uuid(),
        radioID = c.radioId.toMc1Uuid(),
        publicKey = c.publicKey,
        name = c.name,
        typeRawValue = c.typeRawValue.toInt(),
        flags = c.flags.toInt(),
        outPathLength = c.outPathLength.toInt(),
        outPath = c.outPath,
        lastAdvertTimestamp = c.lastAdvertTimestamp.toLong(),
        latitude = c.latitude,
        longitude = c.longitude,
        lastModified = c.lastModified.toLong(),
        lastHeardTimestamp = c.lastHeardTimestamp?.toLong(),
        isBlocked = c.isBlocked,
        isMuted = c.isMuted,
        isFavorite = c.isFavorite,
        isPinned = c.isPinned,
        unreadCount = c.unreadCount.toInt(),
        unreadMentionCount = c.unreadMentionCount.toInt(),
        nickname = c.nickname,
        lastMessageDate = c.lastMessageDate,
        ocvPreset = c.ocvPreset,
        customOCVArrayString = c.customOcvArrayString,
        avatarImageData = avatarImageData,
        isMyNode = c.isMyNode,
        myNodeFirmwareVersion = c.myNodeFirmwareVersion,
        textRulesId = c.id.toMc1Uuid(),
        textRulesOverride = textRulesOverride.toDomainOverride(),
        avatarCacheKey = avatarImageData?.takeIf { it.isNotEmpty() }?.let(::avatarMemoryCacheKey)
            ?: if (hasAvatar) rustAvatarCacheKey(c.publicKey, avatarUpdatedAt) else null,
    )
}

fun RustChannelRow.toDomainDto(): ChannelDto {
    val c = channel
    return ChannelDto(
        id = c.id.toMc1Uuid(),
        radioID = c.radioId.toMc1Uuid(),
        index = c.index.toInt(),
        name = c.name,
        secret = c.secret,
        isEnabled = c.isEnabled,
        unreadCount = c.unreadCount.toInt(),
        unreadMentionCount = c.unreadMentionCount.toInt(),
        notificationLevel = NotificationLevel.fromRaw(c.notificationLevel.toInt()) ?: NotificationLevel.ALL,
        isPinned = c.isPinned,
        floodScopeModeRawValue = c.floodScopeModeRawValue,
        regionScope = c.regionScope,
        lastMessageDate = c.lastMessageDate,
        textRulesId = c.id.toMc1Uuid(),
        textRulesOverride = textRulesOverride.toDomainOverride(),
    )
}

fun RustMessageRow.toDomainDto(): MessageDto {
    val m = message
    return MessageDto(
        id = m.id.toMc1Uuid(),
        radioID = m.radioId.toMc1Uuid(),
        text = m.text,
        timestamp = m.timestamp.toLong(),
        createdAt = m.createdAt,
        direction = MessageDirection.fromRaw(m.direction.toInt()) ?: MessageDirection.OUTGOING,
        status = MessageStatus.fromRaw(m.status.toInt()) ?: MessageStatus.PENDING,
        textType = TextType.fromRaw(m.textType.toInt()) ?: TextType.PLAIN,
        pathLength = m.pathLength.toInt(),
        isRead = m.isRead,
        heardRepeats = m.heardRepeats.toInt(),
        sendCount = m.sendCount.toInt(),
        retryAttempt = m.retryAttempt.toInt(),
        maxRetryAttempts = m.maxRetryAttempts.toInt(),
        linkPreviewFetched = m.linkPreviewFetched,
        containsSelfMention = m.containsSelfMention,
        mentionSeen = m.mentionSeen,
        failureSeen = m.failureSeen,
        timestampCorrected = m.timestampCorrected,
        contactID = m.contactId?.toMc1Uuid(),
        channelIndex = m.channelIndex?.toInt(),
        sortDateRaw = m.sortDate,
        ackCode = m.ackCode?.toLong(),
        snr = m.snr,
        pathNodes = m.pathNodes,
        senderKeyPrefix = m.senderKeyPrefix,
        senderNodeName = m.senderNodeName,
        replyToID = m.replyToId?.toMc1Uuid(),
        roundTripTime = m.roundTripTime?.toLong(),
        deduplicationKey = m.deduplicationKey,
        linkPreviewURL = m.linkPreviewUrl,
        linkPreviewTitle = m.linkPreviewTitle,
        linkPreviewImageData = null,
        linkPreviewIconData = null,
        senderTimestamp = m.senderTimestamp?.toLong(),
        reactionSummary = m.reactionSummary,
        routeType = m.routeType?.let { RouteType.fromRaw(it.toInt()) },
        regionScope = m.regionScope,
        regionScopeMatches = m.regionScopeMatches,
        reactionTargetMessageID = m.reactionTargetMessageId?.toMc1Uuid(),
        reactionSenderName = m.reactionSenderName,
        rssi = m.rssi?.toInt(),
    )
}

private fun ChannelFloodScope.toFfiScope(): RustChannelFloodScope = when (this) {
    ChannelFloodScope.Inherit -> RustChannelFloodScope.Inherit
    ChannelFloodScope.AllRegions -> RustChannelFloodScope.AllRegions
    is ChannelFloodScope.Region -> RustChannelFloodScope.Region(name)
}

private fun MessagePageCursor.toFfiCursor() =
    RustMessagePageCursor(sortDate, timestamp.coerceAtLeast(0L).toUInt(), createdAt, id.toFfiBytes())

private fun RustMessagePageCursor.toDomain() =
    MessagePageCursor(sortDate, timestamp.toLong(), createdAt, id.toMc1Uuid())

private fun RustMessageCursorPage.toDomainCursorPage() = MessageCursorPage(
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
    val includeMecp = query.matchesAnyMecpPhrase
    val fetchLimit = if (includeMecp) maxOf(limit, MECP_CANDIDATE_FLOOR) else limit
    val raw: List<RustConversationSearchHit> = awaitHost().runCancellableIo { rt, cancel ->
        rt.searchConversationMessages(target, query.rawQuery, includeMecp, fetchLimit.toUInt(), cancel)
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
class RustChatThreadStore(private val radioIDProvider: () -> Uuid, private val hostProvider: RustRuntimeHostProvider) :
    ChatThreadStore {
    override suspend fun fetchMessage(id: Uuid): MessageDto? =
        hostProvider.io { it.fetchMessageById(id.toFfiBytes())?.toDomainDto() }

    private suspend fun offsetPage(target: FfiConversationKey, limit: Int, offset: Int): List<MessageDto> {
        if (limit <= 0) return emptyList()
        val page = hostProvider.io {
            it.fetchMessagePage(target, limit.toUInt(), offset.coerceAtLeast(0).toUInt())
        }
        return page.messages.map { it.toDomainDto() }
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

    override suspend fun fetchDirectMessages(contactID: Uuid, limit: Int, offset: Int) =
        offsetPage(dmConversationKey(radioIDProvider(), contactID), limit, offset)

    override suspend fun fetchDirectMessagesBefore(contactID: Uuid, cursor: MessagePageCursor, limit: Int) =
        fetchDirectMessagesBeforePage(contactID, cursor, limit).messages

    override suspend fun fetchDirectMessagesBeforePage(contactID: Uuid, cursor: MessagePageCursor, limit: Int) =
        cursorPage(dmConversationKey(radioIDProvider(), contactID), cursor, newer = false, limit = limit)

    override suspend fun fetchDirectMessagesAfter(contactID: Uuid, cursor: MessagePageCursor, limit: Int) =
        cursorPage(dmConversationKey(radioIDProvider(), contactID), cursor, newer = true, limit = limit)

    override suspend fun fetchChannelMessages(radioID: Uuid, channelIndex: Int, limit: Int, offset: Int) =
        offsetPage(channelConversationKey(radioID, channelIndex), limit, offset)

    override suspend fun fetchChannelMessagesBefore(
        radioID: Uuid,
        channelIndex: Int,
        cursor: MessagePageCursor,
        limit: Int,
    ) = fetchChannelMessagesBeforePage(radioID, channelIndex, cursor, limit).messages

    override suspend fun fetchChannelMessagesBeforePage(
        radioID: Uuid,
        channelIndex: Int,
        cursor: MessagePageCursor,
        limit: Int,
    ) = cursorPage(channelConversationKey(radioID, channelIndex), cursor, newer = false, limit = limit)

    override suspend fun fetchChannelMessagesAfter(
        radioID: Uuid,
        channelIndex: Int,
        cursor: MessagePageCursor,
        limit: Int,
    ) = cursorPage(channelConversationKey(radioID, channelIndex), cursor, newer = true, limit = limit)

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

    override suspend fun deleteMessage(id: Uuid) = hostProvider.mutate(FfiStoreMutation.DeleteMessage(id.toFfiBytes()))
    override suspend fun markMessageFailedUnlessDelivered(id: Uuid): Boolean =
        hostProvider.awaitHost().runBlockingWrite { it.markMessageFailedUnlessDelivered(id.toFfiBytes()) }
    override suspend fun hasPendingSend(messageID: Uuid): Boolean =
        hostProvider.io { it.hasPendingSend(messageID.toFfiBytes()) }

    override suspend fun markMentionSeen(id: Uuid) =
        hostProvider.mutate(FfiStoreMutation.MarkMentionSeen(id.toFfiBytes()))
    override suspend fun markConversationMentionsSeen(conversation: ChatConversationID): List<Uuid> =
        hostProvider.awaitHost().runBlockingWrite { it.markMentionsSeen(conversation.toFfiMutationKey()) }
            .map { it.toMc1Uuid() }
    override suspend fun markFailedSendsSeen(conversation: ChatConversationID) =
        hostProvider.mutate(FfiStoreMutation.MarkFailedSendsSeen(conversation.toFfiMutationKey()))

    override suspend fun fetchUnreadCount(conversation: ChatConversationID): Int? = hostProvider.io { rt ->
        val radioBytes = conversation.radioID.toFfiBytes()
        when (val key = conversation.conversation) {
            is ChatConversationID.ConversationKey.Dm ->
                rt.fetchContact(FfiContactQuery.ById(radioBytes, key.contactID.toFfiBytes()))
                    ?.contact?.unreadCount?.toInt()
            is ChatConversationID.ConversationKey.Channel ->
                rt.fetchChannel(FfiChannelQuery.ByIndex(radioBytes, key.channelIndex.toUByte()))
                    ?.channel?.unreadCount?.toInt()
        }
    }

    override suspend fun clearUnread(conversation: ChatConversationID) {
        val host = hostProvider.awaitHost()
        when (val key = conversation.conversation) {
            is ChatConversationID.ConversationKey.Dm -> host.applyMutation(
                FfiStoreMutation.ClearConversationUnread(RustSearchConversationKind.DIRECT, key.contactID.toFfiBytes()),
            )
            is ChatConversationID.ConversationKey.Channel -> {
                val ch = host.runBlockingIo {
                    it.fetchChannel(
                        FfiChannelQuery.ByIndex(conversation.radioID.toFfiBytes(), key.channelIndex.toUByte()),
                    )
                } ?: return
                host.applyMutation(
                    FfiStoreMutation.ClearConversationUnread(RustSearchConversationKind.CHANNEL, ch.channel.id),
                )
            }
        }
    }

    override suspend fun markMessageAsRead(id: Uuid) =
        hostProvider.mutate(FfiStoreMutation.MarkMessageAsRead(id.toFfiBytes()))

    override suspend fun searchDirectMessages(radioID: Uuid, contactID: Uuid, query: ChatSearchQuery, limit: Int) =
        hostProvider.searchConversation(dmConversationKey(radioID, contactID), query, limit)

    override suspend fun searchChannelMessages(radioID: Uuid, channelIndex: Int, query: ChatSearchQuery, limit: Int) =
        hostProvider.searchConversation(channelConversationKey(radioID, channelIndex), query, limit)
}

internal class RustMessageStore(
    private val hostProvider: RustRuntimeHostProvider,
    private val devices: RustDeviceStore = RustDeviceStore(hostProvider),
) : MessageStore {
    override suspend fun fetchMessage(id: Uuid): MessageDto? =
        hostProvider.io { it.fetchMessageById(id.toFfiBytes())?.toDomainDto() }
    override suspend fun fetchDeviceNodeName(radioID: Uuid): String? = devices.fetchDeviceByRadioId(radioID)?.nodeName
    override suspend fun fetchDevice(radioID: Uuid): DeviceDto? = devices.fetchDeviceByRadioId(radioID)
    override suspend fun updateMessageText(id: Uuid, text: String) =
        hostProvider.mutate(FfiStoreMutation.UpdateMessageText(id.toFfiBytes(), text))
}

class RustReactionStore(private val hostProvider: RustRuntimeHostProvider) : ReactionStore {
    override suspend fun fetchReactions(messageID: Uuid, limit: Int): List<ReactionDto> {
        if (limit <= 0) return emptyList()
        return hostProvider.io { rt ->
            rt.fetchReactions(messageID.toFfiBytes(), limit.toUInt()).map { r ->
                ReactionDto(
                    r.id.toMc1Uuid(), r.messageId.toMc1Uuid(), r.emoji, r.senderName, r.messageHash,
                    r.rawText, r.receivedAt, r.radioId.toMc1Uuid(), r.channelIndex?.toInt(), r.contactId?.toMc1Uuid(),
                )
            }
        }
    }

    override suspend fun reactionExists(messageID: Uuid, senderName: String, emoji: String): Boolean =
        hostProvider.io { it.reactionExists(messageID.toFfiBytes(), senderName, emoji) }
}

@Suppress("TooManyFunctions")
class RustContactStore(private val hostProvider: RustRuntimeHostProvider) : ContactStore {
    override fun observeContacts(radioID: Uuid): Flow<List<ContactDto>> = radioID.toFfiBytes().let { radioBytes ->
        hostProvider.observeDistinct({ it.contacts }) { rt ->
            rt.fetchContacts(radioBytes, FfiContactListFilter.ALL).map { it.toDomainDto() }
        }
    }

    override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> = hostProvider.io { rt ->
        rt.fetchContacts(radioID.toFfiBytes(), FfiContactListFilter.ALL).map { it.toDomainDto() }
    }

    override suspend fun countContacts(radioID: Uuid): Int = hostProvider.io { rt ->
        rt.fetchContactIds(radioID.toFfiBytes()).size
    }

    override suspend fun fetchBlockedContacts(radioID: Uuid): List<ContactDto> = hostProvider.io { rt ->
        rt.fetchContacts(radioID.toFfiBytes(), FfiContactListFilter.BLOCKED).map { it.toDomainDto() }
    }

    override suspend fun fetchConversations(radioID: Uuid): List<ContactDto> = hostProvider.io { rt ->
        rt.fetchContacts(radioID.toFfiBytes(), FfiContactListFilter.CONVERSATIONS).map { it.toDomainDto() }
    }

    override suspend fun fetchContact(id: Uuid): ContactDto? = hostProvider.io {
        it.fetchContact(FfiContactQuery.ById(null, id.toFfiBytes()))?.toDomainDto()
    }

    override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = hostProvider.io {
        it.fetchContact(FfiContactQuery.ByPublicKey(radioID.toFfiBytes(), publicKey))?.toDomainDto()
    }

    override suspend fun updateContactAvatar(contactID: Uuid, imageData: ByteArray?): ContactDto? {
        val host = hostProvider.awaitHost()
        val bytes = imageData?.takeIf { it.isNotEmpty() }
        host.applyMutation(
            FfiStoreMutation.UpdateContactAvatar(contactID.toFfiBytes(), bytes, host.nowUnixSecs().toDouble()),
        )
        return fetchContact(contactID)
    }

    override suspend fun updateContactLocalFields(id: Uuid, patch: ContactLocalFieldsPatch): Boolean = try {
        hostProvider.mutate(
            FfiStoreMutation.UpdateContactLocalFields(
                id.toFfiBytes(),
                patch.updateNickname,
                if (patch.updateNickname) patch.nickname?.trim()?.ifEmpty { null } else null,
                patch.isBlocked,
                patch.isFavorite,
                patch.clearRemoteCli,
                patch.isPinned,
                patch.isMuted,
                patch.updateOcv,
                if (patch.updateOcv) patch.ocvPreset else null,
                if (patch.updateOcv) patch.customOCVArrayString else null,
            ),
        )
        true
    } catch (_: FfiException.NotFound) {
        false
    }

    override suspend fun deleteContact(id: Uuid) = hostProvider.mutate(FfiStoreMutation.DeleteContact(id.toFfiBytes()))
    override suspend fun deleteMessagesForContact(contactID: Uuid) = hostProvider.deleteDirectConversation(contactID)
    override suspend fun clearUnreadCount(contactID: Uuid) = hostProvider.mutate(
        FfiStoreMutation.ClearConversationUnread(RustSearchConversationKind.DIRECT, contactID.toFfiBytes()),
    )
    override suspend fun clearUnreadMentionCount(contactID: Uuid) =
        hostProvider.mutate(FfiStoreMutation.ClearContactUnreadMentions(contactID.toFfiBytes()))

    override suspend fun removeFromWatchlist(contactID: Uuid, radioID: Uuid): ContactDto {
        try {
            hostProvider.mutate(
                FfiStoreMutation.RemoveContactFromWatchlist(radioID.toFfiBytes(), contactID.toFfiBytes()),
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
            it.touchContactHeard(radioID.toFfiBytes(), publicKey, atEpochSeconds.toDouble(), host.nowUnixSecs())
        }
    }
}

private suspend fun RustRuntimeHostProvider.deleteDirectConversation(contactID: Uuid) =
    mutate(FfiStoreMutation.DeleteConversationMessages(FfiConversationMutationKey.Direct(contactID.toFfiBytes())))

@Suppress("TooManyFunctions")
class RustConversationListStore(private val hostProvider: RustRuntimeHostProvider) :
    ConversationListStore,
    ConversationListWrites,
    ChannelStore {
    override fun observeConversationContacts(radioID: Uuid): Flow<List<ContactDto>> = radioID.toFfiBytes().let { rb ->
        hostProvider.observeDistinct({ it.contacts }) { rt ->
            rt.fetchContacts(rb, FfiContactListFilter.CONVERSATIONS).map { it.toDomainDto() }
        }
    }

    override fun observeChannels(radioID: Uuid): Flow<List<ChannelDto>> = radioID.toFfiBytes().let { rb ->
        hostProvider.observeDistinct({ it.channels }) { rt -> rt.fetchChannels(rb).map { it.toDomainDto() } }
    }

    override fun observeRooms(radioID: Uuid): Flow<List<RemoteNodeSessionDto>> = radioID.toFfiBytes().let { rb ->
        hostProvider.observeDistinct({ it.rooms }) { rt ->
            rt.fetchRemoteNodeSessions(FfiRemoteSessionQuery.ByRadio(rb, connectedOnly = false))
                .map { it.toDomainDto() }
        }
    }

    override suspend fun fetchConversationContacts(radioID: Uuid): List<ContactDto> = hostProvider.io { rt ->
        rt.fetchContacts(radioID.toFfiBytes(), FfiContactListFilter.CONVERSATIONS).map { it.toDomainDto() }
    }

    override suspend fun fetchContactIDs(radioID: Uuid): Set<Uuid> = hostProvider.io { rt ->
        rt.fetchContactIds(radioID.toFfiBytes()).mapTo(mutableSetOf()) { it.toMc1Uuid() }
    }

    override suspend fun fetchChannels(radioID: Uuid): List<ChannelDto> =
        hostProvider.io { rt -> rt.fetchChannels(radioID.toFfiBytes()).map { it.toDomainDto() } }

    override suspend fun fetchChannel(radioID: Uuid, index: Int): ChannelDto? = hostProvider.io {
        it.fetchChannel(FfiChannelQuery.ByIndex(radioID.toFfiBytes(), index.toUByte()))?.toDomainDto()
    }

    override suspend fun deleteMessagesForChannel(radioID: Uuid, channelIndex: Int) = hostProvider.mutate(
        FfiStoreMutation.DeleteConversationMessages(
            FfiConversationMutationKey.Channel(radioID.toFfiBytes(), channelIndex.toUByte()),
        ),
    )

    override suspend fun updateChannelFloodScope(channelID: Uuid, scope: ChannelFloodScope) =
        setChannelFloodScope(channelID, scope)

    override suspend fun clearChannelUnreadCount(channelID: Uuid) = hostProvider.mutate(
        FfiStoreMutation.ClearConversationUnread(RustSearchConversationKind.CHANNEL, channelID.toFfiBytes()),
    )

    override suspend fun fetchRooms(radioID: Uuid): List<RemoteNodeSessionDto> = hostProvider.io { rt ->
        rt.fetchRemoteNodeSessions(FfiRemoteSessionQuery.ByRadio(radioID.toFfiBytes(), connectedOnly = false))
            .map { it.toDomainDto() }
    }

    override suspend fun searchGlobalMessages(
        radioID: Uuid,
        query: ChatSearchQuery,
        filter: ChatFilter,
        limit: Int,
    ): List<GlobalMessageSearchHit> {
        if (query.isEmpty || limit <= 0) return emptyList()
        val includeMecp = query.matchesAnyMecpPhrase
        val fetchLimit = if (includeMecp) maxOf(limit, MECP_CANDIDATE_FLOOR) else limit
        val rawHits = hostProvider.awaitHost().runCancellableIo { rt, cancel ->
            rt.searchGlobalMessages(
                radioID.toFfiBytes(),
                query.rawQuery,
                FfiGlobalSearchScope(
                    includeDirect = filter.includesDirectMessages,
                    includeChannels = filter.includesChannels,
                    includeRooms = filter.includesRooms,
                ),
                includeMecp,
                fetchLimit.toUInt(),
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
                    channelIndex = h.channelIndex?.toInt(),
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
        hostProvider.io { it.fetchFailedSendConversationKeys(radioID.toFfiBytes()) }.let { k ->
            FailedSendConversationKeys(
                k.contactIds.mapTo(mutableSetOf()) { it.toMc1Uuid() },
                k.channelIds.mapTo(mutableSetOf()) { it.toMc1Uuid() },
                k.roomSessionIds.mapTo(mutableSetOf()) { it.toMc1Uuid() },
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
                radioID.toFfiBytes(),
                contactIDs.distinct().map(Uuid::toFfiBytes),
                ByteArray(0),
                emptyList(),
                limit.toUInt(),
            )
        }
        val byId = entries.associate { it.conversationId.toMc1Uuid() to it.messages.map { m -> m.toDomainDto() } }
        return contactIDs.associateWith { byId[it].orEmpty() }
    }

    override suspend fun fetchChannelById(id: Uuid): ChannelDto? =
        hostProvider.io { it.fetchChannel(FfiChannelQuery.ById(id.toFfiBytes()))?.toDomainDto() }

    override suspend fun setChannelFloodScope(channelID: Uuid, scope: ChannelFloodScope) =
        hostProvider.mutate(FfiStoreMutation.SetChannelFloodScope(channelID.toFfiBytes(), scope.toFfiScope()))

    override suspend fun fetchLastChannelMessages(
        channels: List<ChannelPreviewKey>,
        limit: Int,
    ): Map<Uuid, List<MessageDto>> {
        if (channels.isEmpty() || limit <= 0) return channels.associate { it.id to emptyList() }
        val host = hostProvider.awaitHost()
        val byId = HashMap<Uuid, List<MessageDto>>(channels.size)
        for ((radioId, group) in channels.groupBy { it.radioID }) {
            val indices = ByteArray(group.size) { group[it].channelIndex.toByte() }
            val entries = host.runBlockingIo {
                it.fetchLastMessages(
                    radioId.toFfiBytes(),
                    emptyList(),
                    indices,
                    group.map { ch -> ch.id.toFfiBytes() },
                    limit.toUInt(),
                )
            }
            for (entry in entries) byId[entry.conversationId.toMc1Uuid()] = entry.messages.map { it.toDomainDto() }
        }
        return channels.associate { it.id to byId[it.id].orEmpty() }
    }

    override suspend fun setContactMuted(contactID: Uuid, isMuted: Boolean) = hostProvider.mutate(
        FfiStoreMutation.UpdateContactLocalFields(
            contactID.toFfiBytes(), false, null, null, null, false, null, isMuted, false, null, null,
        ),
    )

    override suspend fun setChannelNotificationLevel(channelID: Uuid, level: NotificationLevel) =
        hostProvider.mutate(FfiStoreMutation.SetChannelNotificationLevel(channelID.toFfiBytes(), level.raw.toUByte()))

    override suspend fun setSessionNotificationLevel(sessionID: Uuid, level: NotificationLevel) =
        hostProvider.mutate(FfiStoreMutation.SetRoomNotificationLevel(sessionID.toFfiBytes(), level.raw.toUByte()))

    override suspend fun setContactPinned(contactID: Uuid, isPinned: Boolean) = hostProvider.mutate(
        FfiStoreMutation.SetConversationPinned(RustSearchConversationKind.DIRECT, contactID.toFfiBytes(), isPinned),
    )

    override suspend fun setChannelPinned(channelID: Uuid, isPinned: Boolean) = hostProvider.mutate(
        FfiStoreMutation.SetConversationPinned(RustSearchConversationKind.CHANNEL, channelID.toFfiBytes(), isPinned),
    )

    override suspend fun setSessionPinned(sessionID: Uuid, isPinned: Boolean) = hostProvider.mutate(
        FfiStoreMutation.SetConversationPinned(RustSearchConversationKind.ROOM, sessionID.toFfiBytes(), isPinned),
    )

    override suspend fun clearDirectConversation(contactID: Uuid) = hostProvider.deleteDirectConversation(contactID)

    override suspend fun leaveRoom(session: RemoteNodeSessionDto) =
        hostProvider.mutate(FfiStoreMutation.MarkSessionDisconnected(session.id.toFfiBytes()))

    override suspend fun setConversationReadState(conversation: Conversation, isRead: Boolean) {
        val kind = when (conversation) {
            is Conversation.Direct -> RustSearchConversationKind.DIRECT
            is Conversation.Channel -> RustSearchConversationKind.CHANNEL
            is Conversation.Room -> RustSearchConversationKind.ROOM
        }
        hostProvider.mutate(FfiStoreMutation.SetConversationReadState(kind, conversation.id.toFfiBytes(), isRead))
    }
}
