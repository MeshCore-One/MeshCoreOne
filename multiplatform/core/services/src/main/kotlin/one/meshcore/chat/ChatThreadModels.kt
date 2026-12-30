package one.meshcore.chat

import androidx.compose.runtime.Immutable
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageContent
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessageRepeatDto
import one.meshcore.backup.OutgoingReactionRow
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.chat.linkpreview.LinkPreviewController
import one.meshcore.chat.linkpreview.LinkPreviewUrlExtractor
import one.meshcore.chat.linkpreview.detectUrl
import one.meshcore.chat.linkpreview.inlineImageBytes
import one.meshcore.chat.linkpreview.inlineImageIsGIF
import one.meshcore.chat.linkpreview.loadedPreview
import one.meshcore.chat.linkpreview.previewIconBytes
import one.meshcore.chat.linkpreview.previewImageBytes
import one.meshcore.chat.linkpreview.previewState
import one.meshcore.chat.linkpreview.routesToInlineImage
import one.meshcore.chat.text.ChannelSenderDisplay
import one.meshcore.chat.text.MessageTextLinkifier
import one.meshcore.map.MapSnapshotRequest
import one.meshcore.map.MapSnapshotStore
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.mcoimg.MCOImageContent
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.meshseq.ParsedMeshSeqMessage
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid

interface ActiveConversationSink {
    suspend fun setActive(conversation: ChatConversationID)

    // Thread scope is already cancelled on leave; dispatch on a longer-lived scope with ownership.
    fun clearActiveAsync(conversation: ChatConversationID)

    companion object {
        val NONE: ActiveConversationSink = object : ActiveConversationSink {
            override suspend fun setActive(conversation: ChatConversationID) = Unit
            override fun clearActiveAsync(conversation: ChatConversationID) = Unit
        }
    }
}

object ChatThreadConstants {
    const val NEW_MESSAGES_DIVIDER_THRESHOLD: Int = 0

    const val NEAR_TOP_PREFETCH_DISTANCE: Int = 10

    const val NEAR_BOTTOM_ITEM_THRESHOLD: Int = 2
}

interface ChatThreadStore :
    ChatCoordinatorStore,
    ChatThreadUnreadStore {
    suspend fun fetchMessageRepeats(messageID: Uuid): List<MessageRepeatDto> = emptyList()

    suspend fun deleteMessage(id: Uuid)

    suspend fun hasPendingSend(messageID: Uuid): Boolean = false

    suspend fun markMentionSeen(id: Uuid) {}

    suspend fun markConversationMentionsSeen(conversation: ChatConversationID): List<Uuid> = emptyList()

    suspend fun markFailedSendsSeen(conversation: ChatConversationID) {}

    suspend fun searchDirectMessages(
        radioID: Uuid,
        contactID: Uuid,
        query: ChatSearchQuery,
        limit: Int = 200,
    ): List<ConversationSearchHit> = emptyList()

    suspend fun searchChannelMessages(
        radioID: Uuid,
        channelID: Uuid,
        query: ChatSearchQuery,
        limit: Int = 200,
    ): List<ConversationSearchHit> = emptyList()
}

fun interface SenderNameResolver {
    fun resolve(message: MessageDto): NodeNameResolution
}

sealed interface ScrollCommand {
    val token: Int

    data class ToBottom(override val token: Int) : ScrollCommand

    data class ToMessage(val messageID: Uuid, override val token: Int, val animated: Boolean = true) : ScrollCommand
}

data class ChatThreadRenderState(
    val items: List<MessageItem>,
    val phase: ChatRenderState.LoadPhase,
    val hasMoreMessages: Boolean,
    val isLoadingOlder: Boolean,
    val newMessagesDividerMessageID: Uuid?,
    val isAtBottom: Boolean,
    val unreadWhileScrolledUp: Int,
    val scrollCommand: ScrollCommand?,
    val contactRefreshSignal: Int,
    val completedInitialLoadGeneration: ULong? = null,
    val errorMessage: String?,
    val sendErrorMessage: String?,
    val errorBannerMessage: String? = null,
    val firstSnapshot: ChatInitialScrollPolicy.FirstSnapshotDecision =
        ChatInitialScrollPolicy.FirstSnapshotDecision.Present(null),
    val channelSenders: List<ChannelSenderDisplay> = emptyList(),
    val channelSenderOrder: Map<String, UInt> = emptyMap(),
    val hasNewerMessages: Boolean = false,
    val isLoadingNewer: Boolean = false,
    val itemIndexByID: Map<Uuid, Int> = emptyMap(),
    val failedOutgoingReactionsByMessageID: Map<Uuid, List<OutgoingReactionRow>> = emptyMap(),
) {
    val isLoaded: Boolean get() = phase == ChatRenderState.LoadPhase.LOADED

    val isInitialLoading: Boolean get() = phase == ChatRenderState.LoadPhase.LOADING && items.isEmpty()

    val awaitsOpenAnchor: Boolean
        get() = (firstSnapshot as? ChatInitialScrollPolicy.FirstSnapshotDecision.Present)?.target != null

    companion object {
        val EMPTY = ChatThreadRenderState(
            items = emptyList(),
            phase = ChatRenderState.LoadPhase.UNINITIALIZED,
            hasMoreMessages = true,
            isLoadingOlder = false,
            newMessagesDividerMessageID = null,
            isAtBottom = true,
            unreadWhileScrolledUp = 0,
            scrollCommand = null,
            contactRefreshSignal = 0,
            errorMessage = null,
            sendErrorMessage = null,
            errorBannerMessage = null,
        )
    }
}

@Immutable
sealed interface Conversation {
    val id: Uuid
    val displayName: String

    val lastMessageDate: Double?
    val unreadCount: Int
    val notificationLevel: NotificationLevel
    val isPinned: Boolean

    val isMuted: Boolean
        get() = notificationLevel == NotificationLevel.MUTED

    val isUnread: Boolean
        get() = when (this) {
            is Direct -> contact.unreadCount > 0 || contact.unreadMentionCount > 0 || contact.hasUnreadReminder
            is Channel -> channel.unreadCount > 0 || channel.unreadMentionCount > 0 || channel.hasUnreadReminder
            is Room -> session.unreadCount > 0 || session.hasUnreadReminder
        }

    val requiresDeleteConfirmation: Boolean
        get() = this is Room

    data class Direct(val contact: ContactDto) : Conversation {
        override val id: Uuid get() = contact.id

        override val displayName: String get() = contact.nickname ?: contact.name
        override val lastMessageDate: Double? get() = contact.lastMessageDate
        override val unreadCount: Int get() = contact.unreadCount

        override val notificationLevel: NotificationLevel
            get() = if (contact.isMuted) NotificationLevel.MUTED else NotificationLevel.ALL
        override val isPinned: Boolean get() = contact.isPinned
    }

    data class Channel(val channel: ChannelDto) : Conversation {
        override val id: Uuid get() = channel.id
        override val displayName: String get() = channel.name
        override val lastMessageDate: Double? get() = channel.lastMessageDate
        override val unreadCount: Int get() = channel.unreadCount
        override val notificationLevel: NotificationLevel get() = channel.notificationLevel
        override val isPinned: Boolean get() = channel.isPinned
    }

    data class Room(val session: RemoteNodeSessionDto) : Conversation {
        override val id: Uuid get() = session.id
        override val displayName: String get() = session.name
        override val lastMessageDate: Double? get() = session.lastMessageDate
        override val unreadCount: Int get() = session.unreadCount
        override val notificationLevel: NotificationLevel get() = session.notificationLevel
        override val isPinned: Boolean get() = session.isPinned
    }
}

fun buildThreadInputs(
    messages: List<MessageDto>,
    dividerMessageID: Uuid?,
    resolveSender: SenderNameResolver,
    context: MessageBuildContext = MessageBuildContext(),
): List<Pair<MessageDto, MessageBuildInputs>> = messages.mapIndexed { index, message ->
    val previous = messages.getOrNull(index - 1)
    val next = messages.getOrNull(index + 1)
    val flags = computeDisplayFlags(message, previous, next)
    message to buildInputsForMessage(
        message = message,
        flags = flags,
        dividerMessageID = dividerMessageID,
        resolveSender = resolveSender,
        context = context,
    )
}

fun buildInputsForMessage(
    message: MessageDto,
    flags: DisplayFlags,
    dividerMessageID: Uuid?,
    resolveSender: SenderNameResolver,
    context: MessageBuildContext = MessageBuildContext(),
): MessageBuildInputs {
    var decodedMcoImage: MCOImageContent? = null
    var parsedMeshSeq: ParsedMeshSeqMessage? = null
    var suppressRichPreviews = false
    when (val content = message.resolvedContent) {
        is MessageContent.McoImageBytes -> {
            decodedMcoImage = MCOImageCodec.decodeBytes(content.bytes)
            suppressRichPreviews = true
        }
        is MessageContent.MeshSeqBytes -> {
            parsedMeshSeq = MeshSeqCodec.content(content.bytes)?.let { ParsedMeshSeqMessage("", listOf(it)) }
            suppressRichPreviews = true
        }
        is MessageContent.Text -> if (content.hasInlineMedia) {
            decodedMcoImage = MCOImageCodec.content(content.text)
            if (decodedMcoImage != null) {
                suppressRichPreviews = true
            } else if (content.text.contains(MeshSeqCodec.TEXT_PREFIX)) {
                parsedMeshSeq = MeshSeqCodec.parsedSequenceMessage(content.text)
                suppressRichPreviews = parsedMeshSeq?.isPureSequenceMessage == true
            }
        }
    }
    val proseText = parsedMeshSeq?.proseText ?: message.text
    val linkify = if (suppressRichPreviews) {
        null
    } else {
        MessageTextLinkifier.linkify(proseText, context.currentUserName)
    }
    val formatted = linkify?.formatted?.takeIf { it.spans.isNotEmpty() }
    val mapCoordinate = linkify?.firstCoordinate
    val preview = if (suppressRichPreviews) {
        emptyMessagePreviewInputs()
    } else {
        messagePreviewInputs(message, proseText, context.linkPreviewController, context.inlineImageDimensions)
    }
    val pathLabels = context.envInputs.incomingPathLabels
    val formattedPath = if (pathLabels != null && !message.isOutgoing) {
        MessagePathFormatter.format(message, pathLabels.direct, pathLabels.flood)
    } else {
        null
    }
    val senderResolution = resolveSender.resolve(message)
    val incomingAvatar = if (flags.isClusterEnd) {
        IncomingAvatarIdentity.resolve(
            senderNodeName = message.senderNodeName,
            displayName = senderResolution.displayName,
            table = context.incomingAvatarTable(),
        )
    } else {
        null
    }
    return MessageBuildInputs(
        messageID = message.id,
        baseColor = if (message.isOutgoing) BaseColorSlot.OUTGOING else BaseColorSlot.INCOMING,
        senderResolution = senderResolution,
        showTimestamp = flags.showTimestamp,
        showDirectionGap = flags.showDirectionGap,
        showSenderName = flags.showSenderName,
        showNewMessagesDivider = message.id == dividerMessageID,
        showDayDivider = flags.showDayDivider,
        isClusterEnd = flags.isClusterEnd,
        incomingAvatar = incomingAvatar,
        formattedPath = formattedPath,
        formattedText = formatted,
        decodedMcoImage = decodedMcoImage,
        parsedMeshSeq = parsedMeshSeq,
        cachedURL = preview.cachedURL,
        isInlineImageURL = preview.isInlineImage,
        previewState = preview.previewState,
        loadedPreview = preview.loadedPreview,
        hasPreviewImageRef = preview.hasPreviewImage,
        hasPreviewIconRef = preview.hasPreviewIcon,
        hasInlineImageRef = preview.hasInlineImage,
        imageIsGIF = preview.imageIsGIF,
        inlineImageAspect = preview.imageAspect,
        mapPreviewLatitude = mapCoordinate?.latitude,
        mapPreviewLongitude = mapCoordinate?.longitude,
        isMapPreviewReady = resolveMapPreviewReady(
            latitude = mapCoordinate?.latitude,
            longitude = mapCoordinate?.longitude,
            envInputs = context.envInputs,
            store = context.mapSnapshotStore,
        ),
    )
}

fun resolveMapPreviewReady(
    latitude: Double?,
    longitude: Double?,
    envInputs: EnvInputs,
    store: MapSnapshotStore?,
): Boolean {
    if (!envInputs.showMapPreviews || latitude == null || longitude == null) return false
    if (store == null) return true
    val request = MapSnapshotRequest.rounded(
        latitude = latitude,
        longitude = longitude,
        isDark = envInputs.mapBasemapIsDark,
        isOffline = envInputs.isOffline,
    )
    store.request(request)
    return store.isResolved(request)
}

private fun messagePreviewInputs(
    message: MessageDto,
    proseText: String,
    linkPreviewController: LinkPreviewController?,
    inlineImageDimensions: InlineImageDimensionsStore?,
): MessagePreviewInputs {
    val cachedURL = if (proseText == message.text) {
        linkPreviewController?.detectUrl(message) ?: LinkPreviewUrlExtractor.extractFirst(proseText)
    } else {
        LinkPreviewUrlExtractor.extractFirst(proseText)
    }
    val isInlineImage = cachedURL != null &&
        (linkPreviewController?.routesToInlineImage(cachedURL) ?: ImageURLClassifier.isImageURL(cachedURL))
    val imageUrl = cachedURL?.let { ImageURLClassifier.directImageURL(it) }
    val imageAspect = if (isInlineImage && imageUrl != null) {
        inlineImageDimensions?.aspect(imageUrl)
    } else {
        null
    }
    return MessagePreviewInputs(
        cachedURL = cachedURL,
        isInlineImage = isInlineImage,
        imageAspect = imageAspect,
        previewState = linkPreviewController?.previewState(message.id) ?: PreviewLoadState.IDLE,
        loadedPreview = linkPreviewController?.loadedPreview(message.id),
        hasPreviewImage = linkPreviewController?.previewImageBytes(message.id) != null,
        hasPreviewIcon = linkPreviewController?.previewIconBytes(message.id) != null,
        hasInlineImage = linkPreviewController?.inlineImageBytes(message.id) != null,
        imageIsGIF = linkPreviewController?.inlineImageIsGIF(message.id) == true,
    )
}

private fun emptyMessagePreviewInputs() = MessagePreviewInputs(
    cachedURL = null,
    isInlineImage = false,
    imageAspect = null,
    previewState = PreviewLoadState.IDLE,
    loadedPreview = null,
    hasPreviewImage = false,
    hasPreviewIcon = false,
    hasInlineImage = false,
    imageIsGIF = false,
)

private data class MessagePreviewInputs(
    val cachedURL: String?,
    val isInlineImage: Boolean,
    val imageAspect: Double?,
    val previewState: PreviewLoadState,
    val loadedPreview: LinkPreviewDataDto?,
    val hasPreviewImage: Boolean,
    val hasPreviewIcon: Boolean,
    val hasInlineImage: Boolean,
    val imageIsGIF: Boolean,
)
