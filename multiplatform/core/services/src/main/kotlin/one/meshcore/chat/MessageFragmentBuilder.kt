package one.meshcore.chat

import androidx.compose.runtime.Immutable
import one.meshcore.backup.MessageContent
import one.meshcore.backup.MessageDto
import one.meshcore.chat.linkpreview.LinkPreviewController
import one.meshcore.chat.reactions.ReactionParser
import one.meshcore.chat.text.FormattedText
import one.meshcore.chat.text.channelSenderNamesMatch
import one.meshcore.map.MapSnapshotStore
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.mcoimg.MCOImageContent
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.meshseq.MeshSeqContent
import one.meshcore.meshseq.ParsedMeshSeqMessage
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid

object MessageFragmentBuilder {
    private const val BLANK_URL = "about:blank"

    fun makeItem(message: MessageDto, inputs: MessageBuildInputs, envInputs: EnvInputs): MessageItem = MessageItem(
        id = message.id,
        envelope = makeEnvelope(message, inputs),
        content = makeFragments(message, inputs, envInputs),
        footer = makeFooter(message, inputs, envInputs),
        grouping = makeGrouping(inputs),
        shouldRequestPreviewFetch = shouldRequestPreviewFetch(message, inputs),
        actionAvailability = MessageActionAvailability.of(message),
    )

    fun makeFragments(message: MessageDto, inputs: MessageBuildInputs, envInputs: EnvInputs): List<MessageFragment> {
        val fragments = mutableListOf<MessageFragment>()
        val isTerminalMedia = appendPrimaryFragments(fragments, message, inputs, envInputs)
        if (isTerminalMedia) return fragments

        val url = inputs.cachedURL
        if (inputs.previewState == PreviewLoadState.MALWARE_WARNING && url != null) {
            fragments += MessageFragment.MalwareWarning(url)
            appendMapPreviewIfPresent(fragments, inputs, envInputs)
            return fragments
        }

        if (envInputs.previewsEnabled) {
            if (inputs.isInlineImageURL) {
                fragments += MessageFragment.InlineImage(makeInlineImage(url, inputs, envInputs))
            } else {
                fragments += MessageFragment.LinkPreview(makeLinkPreview(message, url, inputs))
            }
        }

        appendMapPreviewIfPresent(fragments, inputs, envInputs)
        return fragments
    }

    private fun appendPrimaryFragments(
        fragments: MutableList<MessageFragment>,
        message: MessageDto,
        inputs: MessageBuildInputs,
        envInputs: EnvInputs,
    ): Boolean = when (val content = message.resolvedContent) {
        is MessageContent.McoImageBytes -> {
            val image = inputs.decodedMcoImage ?: MCOImageCodec.decodeBytes(content.bytes)
            fragments += MessageFragment.McoImage(image)
            appendReactionSummary(fragments, message)
            true
        }
        is MessageContent.MeshSeqBytes -> {
            val parsed = inputs.parsedMeshSeq
                ?: MeshSeqCodec.content(content.bytes)?.let { ParsedMeshSeqMessage("", listOf(it)) }
            if (parsed != null) {
                for (sequenceContent in parsed.contents) {
                    fragments += MessageFragment.MeshSeq(sequenceContent)
                }
            } else {
                fragments += MessageFragment.Text(makeText(message.text, message, inputs, envInputs))
            }
            appendReactionSummary(fragments, message)
            true
        }
        is MessageContent.Text -> appendTextFragments(fragments, content, message, inputs, envInputs)
    }

    private fun appendTextFragments(
        fragments: MutableList<MessageFragment>,
        content: MessageContent.Text,
        message: MessageDto,
        inputs: MessageBuildInputs,
        envInputs: EnvInputs,
    ): Boolean {
        if (!content.hasInlineMedia) {
            fragments += MessageFragment.Text(makeText(content.text, message, inputs, envInputs))
            appendReactionSummary(fragments, message)
            return false
        }
        val image = inputs.decodedMcoImage ?: MCOImageCodec.content(text = content.text)
        if (image != null) {
            fragments += MessageFragment.McoImage(image)
            appendReactionSummary(fragments, message)
            return true
        }
        val parsedSequence = inputs.parsedMeshSeq ?: MeshSeqCodec.parsedSequenceMessage(content.text)
        if (parsedSequence != null) {
            if (!parsedSequence.isPureSequenceMessage && parsedSequence.proseText.isNotEmpty()) {
                fragments += MessageFragment.Text(makeText(parsedSequence.proseText, message, inputs, envInputs))
            }
            for (sequenceContent in parsedSequence.contents) {
                fragments += MessageFragment.MeshSeq(sequenceContent)
            }
            appendReactionSummary(fragments, message)
            return parsedSequence.isPureSequenceMessage
        }
        fragments += MessageFragment.Text(makeText(content.text, message, inputs, envInputs))
        appendReactionSummary(fragments, message)
        return false
    }

    private fun appendReactionSummary(fragments: MutableList<MessageFragment>, message: MessageDto) {
        val structured = message.reactionSummaries
        if (structured.isNotEmpty()) {
            val raw = message.reactionSummary?.takeIf { it.isNotEmpty() }
                ?: structured.joinToString(",") { "${it.emoji}:${it.count}" }
            fragments += MessageFragment.ReactionSummary(entries = structured, summary = raw)
            return
        }
        val summary = message.reactionSummary
        if (!summary.isNullOrEmpty()) {
            fragments += MessageFragment.ReactionSummary(summary)
        }
    }

    private fun appendMapPreviewIfPresent(
        fragments: MutableList<MessageFragment>,
        inputs: MessageBuildInputs,
        envInputs: EnvInputs,
    ) {
        if (!envInputs.showMapPreviews) return
        val latitude = inputs.mapPreviewLatitude ?: return
        val longitude = inputs.mapPreviewLongitude ?: return
        fragments += MessageFragment.MapPreview(
            MapPreviewFragmentState(
                latitude = latitude,
                longitude = longitude,
                isDark = envInputs.mapBasemapIsDark,
                isOffline = envInputs.isOffline,
                isReady = inputs.isMapPreviewReady,
            ),
        )
    }

    private fun makeInlineImage(url: String?, inputs: MessageBuildInputs, envInputs: EnvInputs): InlineImage {
        val loadState: InlineImage.LoadState = when (inputs.previewState) {
            PreviewLoadState.LOADED ->
                if (inputs.hasInlineImageRef) {
                    InlineImage.LoadState.Loaded(
                        ImageReference(inputs.messageID, ImageReference.Role.INLINE),
                        isGIF = inputs.imageIsGIF,
                    )
                } else if (url != null) {
                    InlineImage.LoadState.Loading(url)
                } else {
                    InlineImage.LoadState.Failed(BLANK_URL)
                }

            PreviewLoadState.LOADING ->
                if (url != null) InlineImage.LoadState.Loading(url) else InlineImage.LoadState.Failed(BLANK_URL)

            PreviewLoadState.NO_PREVIEW ->
                if (url != null) InlineImage.LoadState.Failed(url) else InlineImage.LoadState.Failed(BLANK_URL)

            PreviewLoadState.DISABLED ->
                if (url != null) InlineImage.LoadState.Disabled(url) else InlineImage.LoadState.Failed(BLANK_URL)

            PreviewLoadState.IDLE, PreviewLoadState.MALWARE_WARNING ->
                if (url != null) InlineImage.LoadState.Pending else InlineImage.LoadState.Failed(BLANK_URL)
        }
        return InlineImage(
            state = loadState,
            autoPlayGIFs = envInputs.autoPlayGIFs,
            cachedAspect = inputs.inlineImageAspect,
        )
    }

    private fun makeLinkPreview(
        message: MessageDto,
        url: String?,
        inputs: MessageBuildInputs,
    ): LinkPreviewFragmentState {
        val imageRef = if (inputs.hasPreviewImageRef) {
            ImageReference(inputs.messageID, ImageReference.Role.LINK_PREVIEW_IMAGE)
        } else {
            null
        }
        val iconRef = if (inputs.hasPreviewIconRef) {
            ImageReference(inputs.messageID, ImageReference.Role.LINK_PREVIEW_ICON)
        } else {
            null
        }

        val mode: LinkPreviewFragmentState.Mode = when (inputs.previewState) {
            PreviewLoadState.LOADED -> {
                val preview = inputs.loadedPreview
                if (preview != null) {
                    LinkPreviewFragmentState.Mode.Loaded(preview, image = imageRef, icon = iconRef)
                } else {
                    LinkPreviewFragmentState.Mode.NoPreview
                }
            }

            PreviewLoadState.LOADING ->
                if (url != null) LinkPreviewFragmentState.Mode.Loading(url) else LinkPreviewFragmentState.Mode.Idle

            PreviewLoadState.NO_PREVIEW -> LinkPreviewFragmentState.Mode.NoPreview

            PreviewLoadState.DISABLED ->
                if (url != null) LinkPreviewFragmentState.Mode.Disabled(url) else LinkPreviewFragmentState.Mode.Idle

            PreviewLoadState.IDLE -> {
                val legacyURL = message.linkPreviewURL
                if (legacyURL != null) {
                    LinkPreviewFragmentState.Mode.Legacy(
                        url = legacyURL,
                        title = message.linkPreviewTitle,
                        image = imageRef,
                        icon = iconRef,
                    )
                } else if (url != null) {
                    LinkPreviewFragmentState.Mode.Loading(url)
                } else {
                    LinkPreviewFragmentState.Mode.Idle
                }
            }

            PreviewLoadState.MALWARE_WARNING -> LinkPreviewFragmentState.Mode.Idle
        }
        return LinkPreviewFragmentState(mode)
    }

    private fun shouldRequestPreviewFetch(message: MessageDto, inputs: MessageBuildInputs): Boolean {
        if (inputs.decodedMcoImage != null) return false
        when (val content = message.resolvedContent) {
            is MessageContent.McoImageBytes, is MessageContent.MeshSeqBytes -> return false
            is MessageContent.Text -> if (content.hasInlineMedia) {
                if (MCOImageCodec.content(content.text) != null) return false
                val parsedSequence = inputs.parsedMeshSeq ?: MeshSeqCodec.parsedSequenceMessage(content.text)
                if (parsedSequence?.isPureSequenceMessage == true) return false
            }
        }
        return inputs.previewState == PreviewLoadState.IDLE &&
            inputs.cachedURL != null &&
            message.linkPreviewURL == null
    }

    private fun makeText(
        rawText: String,
        message: MessageDto,
        inputs: MessageBuildInputs,
        envInputs: EnvInputs,
    ): MessageTextPayload = MessageTextPayload(
        raw = rawText,
        formattedText = inputs.formattedText,
        baseColor = inputs.baseColor,
        isOutgoing = message.isOutgoing,
        currentUserName = envInputs.currentUserName,
    )

    private fun makeEnvelope(message: MessageDto, inputs: MessageBuildInputs): MessageEnvelope = MessageEnvelope(
        messageID = message.id,
        isOutgoing = message.isOutgoing,
        senderName = inputs.senderResolution.displayName,
        senderResolution = inputs.senderResolution,
        status = message.status,
        dateEpochSeconds = message.senderDateEpochSeconds,
        containsSelfMention = message.containsSelfMention,
        mentionSeen = message.mentionSeen,
        incomingAvatar = inputs.incomingAvatar,
    )

    private fun makeFooter(message: MessageDto, inputs: MessageBuildInputs, envInputs: EnvInputs): MessageFooter {
        val sendTime = message.senderDateEpochSeconds
        val incomingFloodHop = envInputs.showIncomingHopCount && message.isFloodRouted && !message.isOutgoing
        val showHop = incomingFloodHop && message.hopCount != null
        val regionMatch = if (envInputs.showIncomingRegion && message.isFloodRouted) {
            RegionScopeSemantics.coalesce(message.regionScope, message.regionScopeMatches)
        } else {
            null
        }
        val region = regionMatch?.let { RegionScopeSemantics.chipLabel(it) }
        return MessageFooter(
            showStatusRow = message.isOutgoing,
            status = message.status,
            isChannelMessage = message.isChannelMessage,
            heardRepeats = message.heardRepeats,
            showHeardCount = envInputs.showIncomingHeardCount && !message.isOutgoing && message.heardRepeats > 0,
            retryAttempt = message.retryAttempt,
            maxRetryAttempts = message.maxRetryAttempts,
            sendCount = message.sendCount,
            sendTimeToShowEpochSeconds = sendTime,
            sendTimeWasCorrected = message.timestampCorrected && message.hasWireSendTime,
            showHop = showHop,
            hopCount = message.hopCount ?: 0,
            formattedPath = inputs.formattedPath,
            regionToShow = region,
            regionMatchNames = regionMatch?.let { RegionScopeSemantics.matchNames(it) }.orEmpty(),
        )
    }

    private fun makeGrouping(inputs: MessageBuildInputs): GroupingFlags = GroupingFlags(
        showTimestamp = inputs.showTimestamp,
        showDirectionGap = inputs.showDirectionGap,
        showSenderName = inputs.showSenderName,
        showNewMessagesDivider = inputs.showNewMessagesDivider,
        showDayDivider = inputs.showDayDivider,
        isClusterEnd = inputs.isClusterEnd,
    )
}

data class MessageBuildContext(
    val currentUserName: String? = null,
    val mapSnapshotStore: MapSnapshotStore? = null,
    val inlineImageDimensions: InlineImageDimensionsStore? = null,
    val envInputs: EnvInputs = EnvInputs.DEFAULT,
    val linkPreviewController: LinkPreviewController? = null,
    val incomingAvatarTable: () -> Map<String, IncomingAvatarIdentity> = { emptyMap() },
)

data class MessageBuildInputs(
    val messageID: Uuid,
    val baseColor: BaseColorSlot,
    val senderResolution: NodeNameResolution,
    val showTimestamp: Boolean,
    val showDirectionGap: Boolean,
    val showSenderName: Boolean,
    val showNewMessagesDivider: Boolean,
    val showDayDivider: Boolean = false,
    val isClusterEnd: Boolean = false,
    val incomingAvatar: IncomingAvatarIdentity? = null,
    val formattedText: FormattedText? = null,
    val decodedMcoImage: MCOImageContent? = null,
    val parsedMeshSeq: ParsedMeshSeqMessage? = null,
    val previewState: PreviewLoadState = PreviewLoadState.IDLE,
    val loadedPreview: LinkPreviewDataDto? = null,
    val cachedURL: String? = null,
    val isInlineImageURL: Boolean = false,
    val hasInlineImageRef: Boolean = false,
    val hasPreviewImageRef: Boolean = false,
    val hasPreviewIconRef: Boolean = false,
    val imageIsGIF: Boolean = false,
    val inlineImageAspect: Double? = null,
    val mapPreviewLatitude: Double? = null,
    val mapPreviewLongitude: Double? = null,
    val isMapPreviewReady: Boolean = false,
    val formattedPath: String? = null,
)

fun reorderSameSenderClusters(messages: List<MessageDto>): List<MessageDto> {
    if (messages.size <= 1) return messages

    val result = messages.toMutableList()
    var clusterStart = 0

    while (clusterStart < result.size) {
        var clusterEnd = clusterStart + 1
        while (clusterEnd < result.size) {
            val gap = result[clusterEnd].sortDate - result[clusterEnd - 1].sortDate
            if (!isSameSender(result[clusterEnd], result[clusterEnd - 1]) ||
                gap > ChatConstants.SAME_SENDER_REORDER_WINDOW_SECONDS
            ) {
                break
            }
            clusterEnd++
        }

        if (clusterEnd - clusterStart > 1) {
            val sorted = result.subList(clusterStart, clusterEnd)
                .sortedWith(compareBy({ it.timestamp }, { it.createdAt }))
            for (offset in sorted.indices) {
                result[clusterStart + offset] = sorted[offset]
            }
        }

        clusterStart = clusterEnd
    }

    return result
}

private fun isSameSender(a: MessageDto, b: MessageDto): Boolean {
    if (a.direction != b.direction) return false
    if (a.isChannelMessage != b.isChannelMessage) return false

    if (a.isChannelMessage) {
        val nameA = a.senderNodeName ?: return false
        val nameB = b.senderNodeName ?: return false
        return channelSenderNamesMatch(nameA, nameB)
    }

    return true
}

@Immutable
data class MessageEnvelope(
    val messageID: Uuid,
    val isOutgoing: Boolean,
    val senderName: String,
    val senderResolution: NodeNameResolution,
    val status: MessageStatus,
    val dateEpochSeconds: Double,
    val containsSelfMention: Boolean,
    val mentionSeen: Boolean,
    val incomingAvatar: IncomingAvatarIdentity? = null,
) {
    val hasFailed: Boolean get() = status.hasFailed
}

@Immutable
data class MessageFooter(
    val showStatusRow: Boolean,
    val status: MessageStatus,
    val isChannelMessage: Boolean,
    val heardRepeats: Int,
    val showHeardCount: Boolean = false,
    val retryAttempt: Int,
    val maxRetryAttempts: Int,
    val sendCount: Int,
    val sendTimeToShowEpochSeconds: Double?,
    val sendTimeWasCorrected: Boolean,
    val showHop: Boolean,
    val hopCount: Int,
    val formattedPath: String?,
    val regionToShow: String?,
    val regionMatchNames: List<String> = emptyList(),
) {
    val incomingHeardTotal: Int get() = 1 + heardRepeats

    val showsNoReceipt: Boolean
        get() = status.hasFailed && !isChannelMessage && showStatusRow && heardRepeats > 0
}

@Immutable
sealed interface MessageFragment {
    data class Text(val payload: MessageTextPayload) : MessageFragment

    data class ReactionSummary(
        val entries: List<one.meshcore.backup.ReactionSummary>,
        val summary: String = entries.joinToString(",") { "${it.emoji}:${it.count}" },
    ) : MessageFragment {
        constructor(summary: String) : this(
            entries = ReactionParser.parseSummaryEntries(summary),
            summary = summary,
        )
    }

    data class InlineImage(val image: one.meshcore.chat.InlineImage) : MessageFragment

    data class LinkPreview(val state: LinkPreviewFragmentState) : MessageFragment

    data class MapPreview(val state: MapPreviewFragmentState) : MessageFragment

    data class MalwareWarning(val url: String) : MessageFragment

    data class McoImage(val content: MCOImageContent) : MessageFragment

    data class MeshSeq(val content: MeshSeqContent) : MessageFragment
}

const val INGEST_LOG_LABEL_DIRECT = "direct"

const val INGEST_LOG_LABEL_CHANNEL = "channel"

fun skippingDuplicateLine(kind: String): String = "Skipping duplicate $kind message"

fun unknownTextTypeLine(kind: String, textTypeRaw: Int): String =
    "Unknown $kind message textType raw=$textTypeRaw; clamping to .plain"

fun correlatedChannelRxLogLine(pathLength: Int, pathNodeBytes: Int): String =
    "Correlated channel message to RxLogEntry: pathLength=$pathLength, pathNodes=$pathNodeBytes bytes"

fun noChannelRxLogEntryLine(channelIndex: Int, senderTimestamp: Long): String =
    "No RxLogEntry found for channel $channelIndex, senderTimestamp: $senderTimestamp"
