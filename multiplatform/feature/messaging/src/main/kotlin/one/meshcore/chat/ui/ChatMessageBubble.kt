package one.meshcore.chat.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import one.meshcore.avatar.ContactAvatarKey
import one.meshcore.backup.OutgoingReactionRow
import one.meshcore.chat.FragmentLayout
import one.meshcore.chat.GroupingFlags
import one.meshcore.chat.IncomingAvatarIdentity
import one.meshcore.chat.InlineImage
import one.meshcore.chat.MessageEnvelope
import one.meshcore.chat.MessageFooter
import one.meshcore.chat.MessageFragment
import one.meshcore.chat.MessageItem
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.chat.NodeNameResolution
import one.meshcore.chat.fragmentLayout
import one.meshcore.chat.mcoimg.MCOImageView
import one.meshcore.chat.mcoimg.accessibilityLabelRes
import one.meshcore.chat.text.FormattedText
import one.meshcore.chat.text.LinkKind
import one.meshcore.chat.text.LinkTarget
import one.meshcore.chat.text.TextSpan
import one.meshcore.chat.translation.MessageTranslationPhase
import one.meshcore.contact.ui.toComposeColor
import one.meshcore.core.resources.R
import one.meshcore.map.MapSnapshotRequest
import one.meshcore.mcoimg.MCOImageContent
import one.meshcore.mecp.MECPCatalog
import one.meshcore.mecp.currentMecpLanguage
import one.meshcore.meshseq.MeshSeqContent
import one.meshcore.meshseq.MeshSeqPlaybackScope
import one.meshcore.meshseq.MeshSeqPlaybackTarget
import one.meshcore.model.BroadcastDeliveryStatus
import one.meshcore.model.DmDeliveryStatus
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.theme.AppTheme
import one.meshcore.theme.LocalAppTheme
import one.meshcore.theme.LocalUseDarkTheme
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.LocalHighContrast
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.meshseq.MeshSeqBubble
import one.meshcore.ui.meshseq.accessibilitySummary
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.rememberReduceMotion

@Composable
internal fun ChatMessageBubble(
    item: MessageItem,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    onLinkTap: (LinkTarget) -> Unit = {},
    imageBytesResolver: PreviewImageBytesResolver = { null },
    previews: MessagePreviewActions = MessagePreviewActions(),
    mapSnapshotBytesResolver: MapSnapshotBytesResolver = { null },
    onRequestMapSnapshot: (MapSnapshotRequest) -> Unit = {},
    onRetryMapSnapshot: (MapSnapshotRequest) -> Unit = {},
    onTapReaction: (String) -> Unit = {},
    onOpenReactionDetails: () -> Unit = {},
    failedOutgoingReactions: List<OutgoingReactionRow> = emptyList(),
    onRetryReaction: (Uuid) -> Unit = {},
    onDeleteReaction: (Uuid) -> Unit = {},
    translationPhase: MessageTranslationPhase? = null,
    translationOffer: TranslationOfferConfig = TranslationOfferConfig(),
    onTranslate: () -> Unit = {},
    playbackScope: MeshSeqPlaybackScope? = null,
    searchTokens: List<String> = emptyList(),
    isSearchFocused: Boolean = false,
    searchPulseCount: Int = 0,
) {
    val onManualPreviewFetch = previews.onManualPreviewFetch
    val onRetryPreviewFetch = previews.onRetryPreviewFetch
    val onInlineImageLoadFailed = previews.onInlineImageLoadFailed
    val onRequestPreviewFetch = previews.onRequestPreviewFetch
    val layout = remember(item.content) { fragmentLayout(item.content) }
    val originalBody = layout.textPayload?.raw.orEmpty()
    val mecpLanguage = currentMecpLanguage()
    val presented = remember(originalBody, mecpLanguage) { MECPCatalog.presentedReading(originalBody, mecpLanguage) }
    val mcoImage = layout.mcoImage
    val isPureMeshSeq = layout.meshSeqs.isNotEmpty() && layout.textPayload == null
    val nonTextReplacement = mcoImage != null || presented.reading != null || isPureMeshSeq
    val resolvedPhase = rememberResolvedTranslationPhase(
        text = originalBody,
        canOffer = !item.envelope.isOutgoing && !nonTextReplacement && originalBody.isNotBlank(),
        explicitPhase = translationPhase,
        offer = translationOffer,
    )
    val visiblePhase = if (nonTextReplacement) null else resolvedPhase
    val resources = LocalResources.current
    val meshSeqSpoken = remember(layout.meshSeqs, resources) {
        layout.meshSeqs.takeIf { it.isNotEmpty() }?.joinToString(", ") { it.accessibilitySummary(resources) }
    }
    val spokenBody = resolveMessageSpokenBody(
        mcoImage = mcoImage,
        readingDisplay = presented.display.takeIf { presented.reading != null },
        meshSeqSpoken = meshSeqSpoken,
        proseText = originalBody,
    )
    val accessibilityStrings = rememberMessageAccessibilityStrings(item)
    val spokenLabel = remember(item, accessibilityStrings, spokenBody) {
        messageAccessibilityLabel(item, accessibilityStrings, spokenBody)
    }
    val manualFetchAction = remember(item.id, onManualPreviewFetch) { { onManualPreviewFetch(item.id) } }
    val retryFetchAction = remember(item.id, onRetryPreviewFetch) { { onRetryPreviewFetch(item.id) } }
    val inlineImageLoadFailedAction = remember(item.id, onInlineImageLoadFailed) {
        { onInlineImageLoadFailed(item.id) }
    }
    val placement = remember(
        item.envelope.isOutgoing,
        item.footer.isChannelMessage,
        item.envelope.senderName,
        item.grouping.showSenderName,
        item.envelope.hasFailed,
    ) {
        chatBubblePlacement(
            outgoing = item.envelope.isOutgoing,
            isChannelMessage = item.footer.isChannelMessage,
            senderName = item.envelope.senderName,
            showSenderName = item.grouping.showSenderName,
            hasFailed = item.envelope.hasFailed,
        )
    }
    val trustKind = remember(item.envelope.senderResolution) {
        senderLabelTrust(item.envelope.senderResolution)
    }
    var showingTrustExplanation by remember { mutableStateOf(false) }
    var showingRegionHelp by remember { mutableStateOf(false) }
    val openTrustInfoAction: (() -> Unit)? = remember(placement.showSenderAbove, trustKind) {
        if (placement.showSenderAbove && trustKind != SenderLabelTrust.PLAIN) {
            { showingTrustExplanation = true }
        } else {
            null
        }
    }
    val regionAmbiguous = remember(placement.outgoing, item.footer.regionMatchNames.size) {
        !placement.outgoing && footerCaptionIsInteractive(item.footer.regionMatchNames.size)
    }
    val openRegionHelpAction: (() -> Unit)? = remember(regionAmbiguous) {
        if (regionAmbiguous) {
            { showingRegionHelp = true }
        } else {
            null
        }
    }
    val actions = messageAccessibilityActions(
        item = item,
        onRetry = onRetry,
        onOpenReactionDetails = onOpenReactionDetails,
        onManualPreviewFetch = manualFetchAction,
        onRetryPreviewFetch = retryFetchAction,
        onLinkTap = onLinkTap,
        translationPhase = visiblePhase,
        onTranslate = onTranslate,
        onOpenTrustInfo = openTrustInfoAction,
        onOpenRegionHelp = openRegionHelpAction,
    )
    LaunchedEffect(item.previewFetchTaskID) {
        val id = item.previewFetchTaskID ?: return@LaunchedEffect
        onRequestPreviewFetch(id)
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = spokenLabel
                customActions = actions
            },
    ) {
        if (item.grouping.showDayDivider) DayDivider(item.envelope.dateEpochSeconds)
        if (item.grouping.showNewMessagesDivider) NewMessagesDividerRow()

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = bubbleRowPaddingTop(item.grouping).dp),
            horizontalAlignment = if (placement.outgoing) Alignment.End else Alignment.Start,
        ) {
            if (placement.showSenderAbove) {
                BubbleSenderAboveHeader(
                    envelope = item.envelope,
                    onOpenTrustInfo = openTrustInfoAction,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = if (placement.outgoing) Arrangement.End else Arrangement.Start,
                verticalAlignment = Alignment.Bottom,
            ) {
                if (placement.showIncomingAvatarColumn) {
                    IncomingBubbleAvatarColumn(
                        avatar = item.envelope.incomingAvatar,
                        showAvatar = item.grouping.isClusterEnd,
                        fallbackSenderName = item.envelope.senderResolution.displayName
                            .ifEmpty { item.envelope.senderName },
                    )
                }
                val colors = bubbleSurfaceColors(placement.fill)
                val (focusScale, focusBorder) = rememberSearchFocusScaleAndBorder(
                    isFocused = isSearchFocused,
                    pulseCount = searchPulseCount,
                )
                Surface(
                    color = colors.container,
                    contentColor = colors.content,
                    shape = RoundedCornerShape(BUBBLE_CORNER_DP.dp),
                    border = focusBorder,
                    modifier = Modifier
                        .widthIn(max = BUBBLE_MAX_WIDTH_DP.dp)
                        .searchFocusScale(focusScale)
                        .semantics { hideFromAccessibility() },
                ) {
                    BubbleContent(
                        item = item,
                        layout = layout,
                        outgoing = placement.outgoing,
                        translationPhase = visiblePhase,
                        reading = presented.reading,
                        onTranslate = onTranslate,
                        onRetry = onRetry,
                        onLinkTap = onLinkTap,
                        imageBytesResolver = imageBytesResolver,
                        onManualPreviewFetch = manualFetchAction,
                        onRetryPreviewFetch = retryFetchAction,
                        onInlineImageLoadFailed = inlineImageLoadFailedAction,
                        onOpenRegionHelp = openRegionHelpAction,
                        playbackScope = playbackScope,
                        searchTokens = searchTokens,
                    )
                }
            }
            layout.siblings.forEach { fragment ->
                BubbleSiblingFragment(
                    fragment = fragment,
                    onLinkTap = onLinkTap,
                    imageBytesResolver = imageBytesResolver,
                    onManualPreviewFetch = manualFetchAction,
                    mapSnapshotBytesResolver = mapSnapshotBytesResolver,
                    onRequestMapSnapshot = onRequestMapSnapshot,
                    onRetryMapSnapshot = onRetryMapSnapshot,
                    onTapReaction = onTapReaction,
                    onOpenReactionDetails = onOpenReactionDetails,
                    modifier = Modifier.padding(start = placement.siblingIndentDp.dp),
                )
            }
            if (failedOutgoingReactions.isNotEmpty()) {
                FailedOutgoingReactionsRow(
                    reactions = failedOutgoingReactions,
                    onRetry = onRetryReaction,
                    onDelete = onDeleteReaction,
                    modifier = Modifier.padding(
                        start = placement.siblingIndentDp.dp,
                        top = SIBLING_CARD_GAP_DP.dp,
                    ),
                )
            }
        }
    }
    MessageTrustAndRegionDialogs(
        showingTrustExplanation = showingTrustExplanation,
        trustKind = trustKind,
        onDismissTrust = { showingTrustExplanation = false },
        showingRegionHelp = showingRegionHelp,
        regionMatchNames = item.footer.regionMatchNames,
        onDismissRegionHelp = { showingRegionHelp = false },
    )
}

@Composable
private fun BubbleSenderAboveHeader(envelope: MessageEnvelope, onOpenTrustInfo: (() -> Unit)?) {
    val theme = LocalAppTheme.current
    val dark = LocalUseDarkTheme.current
    val highContrast = LocalHighContrast.current
    val senderColor = remember(envelope.senderName, theme, dark, highContrast) {
        senderIdentityColor(
            name = envelope.senderName,
            theme = theme,
            useDark = dark,
            highContrast = highContrast,
        )
    }
    SenderNameLabel(
        resolution = envelope.senderResolution,
        nameColor = senderColor,
        onOpenTrustInfo = onOpenTrustInfo,
        modifier = Modifier
            .padding(
                start = senderNameAboveBubbleStartDp(reserveAvatarColumn = true).dp,
                bottom = senderNameAboveBubbleBottomDp().dp,
            )
            .semantics { hideFromAccessibility() },
    )
}

@Composable
private fun IncomingBubbleAvatarColumn(
    avatar: IncomingAvatarIdentity?,
    showAvatar: Boolean,
    fallbackSenderName: String,
) {
    val matchedContactId = avatar?.matchedContactID
    val avatarHash = avatar?.avatarHash
    val avatarKey = if (matchedContactId != null && !avatarHash.isNullOrEmpty()) {
        ContactAvatarKey(matchedContactId, avatarHash, avatar.publicKeyHex)
    } else {
        null
    }
    IncomingAvatarGutter(
        showAvatar = showAvatar,
        name = avatar?.name ?: fallbackSenderName,
        avatarKey = avatarKey,
    )
}

@Composable
private fun MessageTrustAndRegionDialogs(
    showingTrustExplanation: Boolean,
    trustKind: SenderLabelTrust,
    onDismissTrust: () -> Unit,
    showingRegionHelp: Boolean,
    regionMatchNames: List<String>,
    onDismissRegionHelp: () -> Unit,
) {
    if (showingTrustExplanation) {
        val (trustTitle, trustMessage) = when (trustKind) {
            SenderLabelTrust.UNVERIFIED_NICKNAME ->
                stringResource(R.string.chats_message_sender_unverified_nickname) to
                    stringResource(R.string.chats_message_sender_unverified_nickname_explanation)
            SenderLabelTrust.POSSIBLE_MATCH ->
                stringResource(R.string.chats_path_hop_possible_match_title) to
                    stringResource(R.string.chats_path_hop_possible_match_explanation)
            SenderLabelTrust.PLAIN -> "" to ""
        }
        if (trustTitle.isNotEmpty()) {
            AcknowledgedAlertDialog(
                title = trustTitle,
                message = trustMessage,
                confirmLabel = stringResource(R.string.chats_common_ok),
                onDismiss = onDismissTrust,
            )
        }
    }
    RegionAmbiguousDialog(
        visible = showingRegionHelp,
        matchNames = regionMatchNames,
        onDismiss = onDismissRegionHelp,
    )
}

@Composable
private fun BubbleContent(
    item: MessageItem,
    layout: FragmentLayout,
    outgoing: Boolean,
    translationPhase: MessageTranslationPhase?,
    reading: String?,
    onTranslate: () -> Unit,
    onRetry: () -> Unit,
    onLinkTap: (LinkTarget) -> Unit,
    imageBytesResolver: PreviewImageBytesResolver,
    onManualPreviewFetch: () -> Unit,
    onRetryPreviewFetch: () -> Unit,
    onInlineImageLoadFailed: () -> Unit,
    onOpenRegionHelp: (() -> Unit)? = null,
    playbackScope: MeshSeqPlaybackScope? = null,
    searchTokens: List<String> = emptyList(),
) {
    val image = layout.inlineImage
    val edgeImage = image?.takeUnless { it.state is InlineImage.LoadState.Disabled }
    Column {
        Column(
            modifier = Modifier.padding(
                horizontal = BUBBLE_CONTENT_HORIZONTAL,
                vertical = BUBBLE_CONTENT_VERTICAL,
            ),
        ) {
            MessageBubblePrimaryContent(
                messageId = item.id,
                outgoing = outgoing,
                translationPhase = translationPhase,
                mcoImage = layout.mcoImage,
                reading = reading.takeIf { layout.textPayload != null },
                formattedText = layout.textPayload?.formattedText,
                rawText = layout.textPayload?.raw,
                meshSeqs = layout.meshSeqs,
                playbackScope = playbackScope,
                onTranslate = onTranslate,
                onLinkTap = onLinkTap,
                searchTokens = searchTokens,
            )
            if (image != null && edgeImage == null) {
                InlineImageFragment(
                    image = image,
                    onManualFetch = onManualPreviewFetch,
                    onRetryFetch = onRetryPreviewFetch,
                    onLoadFailed = onInlineImageLoadFailed,
                    imageBytesResolver = imageBytesResolver,
                    modifier = Modifier.padding(top = FRAGMENT_GAP_DP.dp),
                )
            }
            if (outgoing) {
                OutgoingBubbleFooter(item = item, onRetry = onRetry, modifier = Modifier.align(Alignment.End))
            } else {
                IncomingBubbleFooter(
                    item = item,
                    onOpenRegionHelp = onOpenRegionHelp,
                    modifier = Modifier.align(Alignment.Start),
                )
            }
        }
        if (edgeImage != null) {
            InlineImageFragment(
                image = edgeImage,
                onManualFetch = onManualPreviewFetch,
                onRetryFetch = onRetryPreviewFetch,
                onLoadFailed = onInlineImageLoadFailed,
                imageBytesResolver = imageBytesResolver,
            )
        }
    }
}

@Composable
private fun BubbleSiblingFragment(
    fragment: MessageFragment,
    onLinkTap: (LinkTarget) -> Unit,
    imageBytesResolver: PreviewImageBytesResolver,
    onManualPreviewFetch: () -> Unit,
    mapSnapshotBytesResolver: MapSnapshotBytesResolver,
    onRequestMapSnapshot: (MapSnapshotRequest) -> Unit,
    onRetryMapSnapshot: (MapSnapshotRequest) -> Unit,
    onTapReaction: (String) -> Unit,
    onOpenReactionDetails: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when (fragment) {
        is MessageFragment.ReactionSummary ->
            ReactionBadgesRow(
                entries = fragment.entries,
                modifier = modifier
                    .offset(y = (-REACTION_OVERLAP_DP).dp),
                onTapReaction = onTapReaction,
                onOpenDetails = onOpenReactionDetails,
            )
        is MessageFragment.LinkPreview ->
            LinkPreviewFragment(
                state = fragment.state,
                imageBytesResolver = imageBytesResolver,
                onManualPreviewFetch = onManualPreviewFetch,
                modifier = modifier.padding(top = SIBLING_CARD_GAP_DP.dp),
            )
        is MessageFragment.MalwareWarning ->
            MalwareWarningCard(url = fragment.url, modifier = modifier.padding(top = SIBLING_CARD_GAP_DP.dp))
        is MessageFragment.MapPreview ->
            MapPreviewFragment(
                state = fragment.state,
                onOpenMap = { coordinate -> onLinkTap(coordinate) },
                modifier = modifier.padding(top = SIBLING_CARD_GAP_DP.dp),
                snapshotBytesResolver = mapSnapshotBytesResolver,
                onRequestSnapshot = onRequestMapSnapshot,
                onRetry = onRetryMapSnapshot,
            )
        is MessageFragment.Text,
        is MessageFragment.InlineImage,
        is MessageFragment.McoImage,
        is MessageFragment.MeshSeq,
        -> Unit
    }
}

@Composable
private fun DayDivider(epochSeconds: Double) {
    val text = chatDayLabel(epochSeconds, formatter = LocalTimestampFormatter.current).absolute
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            shape = RoundedCornerShape(DIVIDER_CHIP_CORNER_DP.dp),
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
            )
        }
    }
}

@Composable
private fun NewMessagesDividerRow() {
    val spoken = stringResource(R.string.chats_divider_new_messages_accessibility)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .semantics(mergeDescendants = true) { contentDescription = spoken },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val dividerTint = MaterialTheme.colorScheme.primary
        HorizontalDivider(modifier = Modifier.weight(1f), color = dividerTint)
        Text(
            text = stringResource(R.string.chats_divider_new_messages),
            style = MaterialTheme.typography.labelSmall,
            color = dividerTint,
        )
        HorizontalDivider(modifier = Modifier.weight(1f), color = dividerTint)
    }
}

private val BUBBLE_CONTENT_HORIZONTAL = 10.dp
private val BUBBLE_CONTENT_VERTICAL = 8.dp

private const val BUBBLE_MAX_WIDTH_DP = 300
private const val BUBBLE_CORNER_DP = 16
private const val DIVIDER_CHIP_CORNER_DP = 10
private const val DIRECTION_GAP_DP = 14
private const val NEW_SENDER_GAP_DP = 8
private const val SAME_CLUSTER_PADDING_TOP_DP = 2

internal const val SENDER_NAME_LEADING_INDENT_DP = 4

internal const val SENDER_NAME_BUBBLE_GAP_DP = 3

internal const val BUBBLE_STACK_SPACING_DP = 2

internal fun senderNameAboveBubbleStartDp(reserveAvatarColumn: Boolean): Int =
    (if (reserveAvatarColumn) INCOMING_AVATAR_COLUMN_WIDTH_DP else 0) + SENDER_NAME_LEADING_INDENT_DP

internal fun senderNameAboveBubbleBottomDp(enclosingStackSpacingDp: Int = BUBBLE_STACK_SPACING_DP): Int =
    SENDER_NAME_BUBBLE_GAP_DP - enclosingStackSpacingDp

private const val TRANSLATION_GAP_DP = 2

private const val FRAGMENT_GAP_DP = 2

private const val SIBLING_CARD_GAP_DP = 2

internal const val REACTION_OVERLAP_DP = 6

internal fun bubbleRowPaddingTop(grouping: GroupingFlags): Int = when {
    grouping.showDirectionGap -> DIRECTION_GAP_DP
    grouping.showSenderName -> NEW_SENDER_GAP_DP
    else -> SAME_CLUSTER_PADDING_TOP_DP
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.OutgoingBubbleFooter(item: MessageItem, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val footer = item.footer
    val tint = LocalContentColor.current
    FlowRow(
        modifier = modifier.padding(top = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        outgoingFooterSegments(footer).forEach { segment ->
            when (segment) {
                OutgoingFooterSegment.SEND_COUNT ->
                    FooterCaption(
                        icon = AppIcons.Send,
                        text = outgoingSendCountChipText(footer.sendCount),
                        color = tint,
                    )
                OutgoingFooterSegment.NO_RECEIPT -> BubbleNoReceiptChip(color = tint)
                OutgoingFooterSegment.HEARD -> FooterCaption(
                    icon = AppIcons.Repeat,
                    text = footer.heardRepeats.toString(),
                    color = tint,
                )
                OutgoingFooterSegment.TIME ->
                    footer.sendTimeToShowEpochSeconds?.let { sendTime ->
                        BubbleSendTimeFooter(
                            epochSeconds = sendTime,
                            wasCorrected = footer.sendTimeWasCorrected,
                            color = tint,
                        )
                    }
                OutgoingFooterSegment.STATUS ->
                    MessageStatusGlyph(footer = footer, onRetry = onRetry, tint = tint)
            }
        }
    }
}

@Composable
private fun BubbleSendTimeFooter(
    epochSeconds: Double,
    wasCorrected: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val timeText = chatClockLabel(epochSeconds, formatter = LocalTimestampFormatter.current)
    val spoken = if (wasCorrected) {
        stringResource(R.string.chats_message_send_time_corrected_accessibility_label, timeText)
    } else {
        stringResource(R.string.chats_message_send_time_accessibility_label, timeText)
    }
    Row(
        modifier = modifier.semantics(mergeDescendants = true) { contentDescription = spoken },
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (wasCorrected) {
            Icon(
                painter = painterResource(AppIcons.Warning),
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(CORRECTED_BADGE_ICON_DP.dp),
            )
        }
        Text(
            text = timeText,
            style = MaterialTheme.typography.labelSmall,
            color = color,
        )
    }
}

internal enum class OutgoingFooterSegment { SEND_COUNT, NO_RECEIPT, HEARD, TIME, STATUS }

internal enum class IncomingFooterSegment { TIME, HEARD, HOP, PATH, REGION }

internal fun incomingFooterSegments(footer: one.meshcore.chat.MessageFooter): List<IncomingFooterSegment> = buildList {
    if (footer.sendTimeToShowEpochSeconds != null) add(IncomingFooterSegment.TIME)
    if (footer.showHeardCount) add(IncomingFooterSegment.HEARD)
    if (footer.showHop) add(IncomingFooterSegment.HOP)
    if (!footer.formattedPath.isNullOrEmpty()) add(IncomingFooterSegment.PATH)
    if (!footer.regionToShow.isNullOrEmpty()) add(IncomingFooterSegment.REGION)
}

internal fun outgoingFooterSegments(footer: one.meshcore.chat.MessageFooter): List<OutgoingFooterSegment> = buildList {
    if (footer.sendCount > 1) add(OutgoingFooterSegment.SEND_COUNT)
    if (footer.showsNoReceipt) add(OutgoingFooterSegment.NO_RECEIPT)
    if (footer.heardRepeats > 0) add(OutgoingFooterSegment.HEARD)
    if (footer.sendTimeToShowEpochSeconds != null) add(OutgoingFooterSegment.TIME)
    add(OutgoingFooterSegment.STATUS)
}

internal fun outgoingSendCountChipText(count: Int): String = "${count}x"

@Composable
internal fun IncomingBubbleFooter(
    item: MessageItem,
    modifier: Modifier = Modifier,
    onOpenRegionHelp: (() -> Unit)? = null,
) {
    val segments = incomingFooterSegments(item.footer)
    if (segments.isNotEmpty()) {
        IncomingBubbleFooterContent(
            item = item,
            segments = segments,
            onOpenRegionHelp = onOpenRegionHelp,
            modifier = modifier,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IncomingBubbleFooterContent(
    item: MessageItem,
    segments: List<IncomingFooterSegment>,
    onOpenRegionHelp: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val footer = item.footer
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    var showingRegionHelp by remember { mutableStateOf(false) }
    val regionAmbiguous = footerCaptionIsInteractive(footer.regionMatchNames.size)
    FlowRow(
        modifier = modifier.padding(top = 2.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        segments.forEach { segment ->
            when (segment) {
                IncomingFooterSegment.TIME ->
                    footer.sendTimeToShowEpochSeconds?.let { sendTime ->
                        BubbleSendTimeFooter(
                            epochSeconds = sendTime,
                            wasCorrected = footer.sendTimeWasCorrected,
                            color = tint,
                        )
                    }
                IncomingFooterSegment.HOP -> FooterCaption(
                    icon = AppIcons.Timeline,
                    text = footer.hopCount.toString(),
                    color = tint,
                )
                IncomingFooterSegment.PATH -> FooterCaption(
                    icon = AppIcons.Route,
                    text = footer.formattedPath.orEmpty(),
                    color = tint,
                )
                IncomingFooterSegment.REGION -> FooterCaption(
                    icon = AppIcons.Public,
                    text = footer.regionToShow.orEmpty(),
                    color = tint,
                    onClick = if (regionAmbiguous) {
                        { onOpenRegionHelp?.invoke() ?: run { showingRegionHelp = true } }
                    } else {
                        null
                    },
                    trailingIcon = if (regionAmbiguous) AppIcons.Info else null,
                )
                IncomingFooterSegment.HEARD -> FooterCaption(
                    icon = AppIcons.Hearing,
                    text = footer.incomingHeardTotal.toString(),
                    color = tint,
                )
            }
        }
    }
    if (onOpenRegionHelp == null) {
        RegionAmbiguousDialog(
            visible = showingRegionHelp,
            matchNames = footer.regionMatchNames,
            onDismiss = { showingRegionHelp = false },
        )
    }
}

@Composable
private fun BubbleNoReceiptChip(color: Color) {
    Text(
        text = stringResource(R.string.chats_message_status_no_receipt),
        style = MaterialTheme.typography.labelSmall,
        color = color,
        maxLines = 1,
        modifier = Modifier
            .background(color.copy(alpha = FOOTER_CHIP_TINT_ALPHA), CircleShape)
            .border(
                width = FOOTER_CHIP_STROKE_DP.dp,
                color = color.copy(alpha = FOOTER_CHIP_STROKE_ALPHA),
                shape = CircleShape,
            )
            .padding(
                horizontal = FOOTER_CHIP_HORIZONTAL_PADDING_DP.dp,
                vertical = FOOTER_CHIP_VERTICAL_PADDING_DP.dp,
            ),
    )
}

@Composable
private fun FooterCaption(
    @DrawableRes icon: Int,
    text: String,
    color: Color,
    onClick: (() -> Unit)? = null,
    @DrawableRes trailingIcon: Int? = null,
) {
    val chipOutline = Modifier
        .border(
            width = FOOTER_CHIP_STROKE_DP.dp,
            color = color.copy(alpha = FOOTER_CHIP_STROKE_ALPHA),
            shape = CircleShape,
        )
        .padding(
            horizontal = FOOTER_CHIP_HORIZONTAL_PADDING_DP.dp,
            vertical = FOOTER_CHIP_VERTICAL_PADDING_DP.dp,
        )
    val chipRow: @Composable () -> Unit = {
        Row(
            modifier = chipOutline,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(FOOTER_CAPTION_ICON_DP.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = FOOTER_CAPTION_TEXT_MAX),
            )
            if (trailingIcon != null) {
                Icon(
                    painter = painterResource(trailingIcon),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(FOOTER_CAPTION_ICON_DP.dp),
                )
            }
        }
    }
    if (onClick != null) {
        Box(
            modifier = Modifier
                .sizeIn(minWidth = MIN_TOUCH_TARGET_DP.dp, minHeight = MIN_TOUCH_TARGET_DP.dp)
                .clickable(role = Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            chipRow()
        }
    } else {
        chipRow()
    }
}

internal fun footerCaptionIsInteractive(regionMatchCount: Int): Boolean = regionMatchCount > 1

internal const val FOOTER_CHIP_HORIZONTAL_PADDING_DP = 6
internal const val FOOTER_CHIP_VERTICAL_PADDING_DP = 2
internal const val FOOTER_CHIP_TINT_ALPHA = 0.14f
internal const val FOOTER_CHIP_STROKE_DP = 1
internal const val FOOTER_CHIP_STROKE_ALPHA = 0.35f

private const val CORRECTED_BADGE_ICON_DP = 12
internal const val FOOTER_CAPTION_ICON_DP = 12
private val FOOTER_CAPTION_TEXT_MAX = 160.dp

@Composable
fun ChatFormattedText(
    formatted: FormattedText,
    outgoing: Boolean,
    style: TextStyle,
    onLinkTap: (LinkTarget) -> Unit,
    modifier: Modifier = Modifier,
    searchTokens: List<String> = emptyList(),
) {
    val theme = LocalAppTheme.current
    val dark = LocalUseDarkTheme.current
    val highContrast = LocalHighContrast.current
    val baseColor = LocalContentColor.current
    val uiBridge = LocalActivityUiHost.current
    val highlightBg = MaterialTheme.colorScheme.tertiaryContainer
    val highlightFg = MaterialTheme.colorScheme.onTertiaryContainer
    val currentOnLinkTap by rememberUpdatedState(onLinkTap)
    val annotated = remember(
        formatted,
        outgoing,
        theme,
        dark,
        highContrast,
        baseColor,
        uiBridge,
        searchTokens,
        highlightBg,
        highlightFg,
    ) {
        val palette = ChatSpanPalette(
            outgoing = outgoing,
            theme = theme,
            useDark = dark,
            highContrast = highContrast,
            baseColor = baseColor,
        )
        val formattedAnnotated = buildAnnotatedString {
            append(formatted.displayString)
            for (span in formatted.spans) {
                if (span.start >= span.endExclusive || span.endExclusive > formatted.displayString.length) continue
                addStyle(
                    styledChatSpan(span, palette),
                    span.start,
                    span.endExclusive,
                )
                val url = span.url
                val target = url?.let { LinkTarget.parse(it) }
                if (url != null && target != null) {
                    addLink(
                        LinkAnnotation.Clickable(tag = url, linkInteractionListener = {
                            when (target) {
                                is LinkTarget.Web -> uiBridge.openExternalUrl(target.url)
                                else -> currentOnLinkTap(target)
                            }
                        }),
                        span.start,
                        span.endExclusive,
                    )
                }
            }
        }
        applySearchHighlight(
            annotated = formattedAnnotated,
            tokens = searchTokens,
            highlightBg = highlightBg,
            highlightFg = highlightFg,
        )
    }
    Text(text = annotated, style = style, color = baseColor, modifier = modifier)
}

internal fun styledChatSpan(span: TextSpan, palette: ChatSpanPalette): SpanStyle = when (span.kind) {
    LinkKind.URL, LinkKind.MESHCORE_LINK, LinkKind.COORDINATE, LinkKind.CONTACT_SHARE ->
        SpanStyle(color = palette.baseColor, textDecoration = TextDecoration.Underline)

    LinkKind.HASHTAG -> {
        val hashtagColor = Color(palette.theme.hashtagArgb(palette.useDark, palette.highContrast))
        SpanStyle(
            color = if (palette.outgoing) palette.baseColor else hashtagColor,
            fontWeight = FontWeight.Bold,
        )
    }

    LinkKind.MENTION -> {
        val mentionName = span.mentionName
        val foreground = if (palette.outgoing || mentionName == null) {
            palette.baseColor
        } else {
            palette.theme.identityGamut.colorForName(
                name = mentionName,
                backgroundLuminances = palette.theme.identitySurfaceLuminances(palette.useDark),
                highContrast = palette.highContrast,
            ).toComposeColor()
        }
        val background = if (span.isSelfMention) {
            foreground.copy(
                alpha = if (palette.outgoing) SELF_MENTION_ALPHA_OUTGOING else SELF_MENTION_ALPHA_INCOMING,
            )
        } else {
            Color.Unspecified
        }
        SpanStyle(color = foreground, background = background, textDecoration = TextDecoration.Underline)
    }
}

private const val SELF_MENTION_ALPHA_OUTGOING = 0.3f
private const val SELF_MENTION_ALPHA_INCOMING = 0.15f

@Composable
fun MessageBodyText(
    formatted: FormattedText?,
    raw: String,
    outgoing: Boolean,
    style: TextStyle,
    onLinkTap: (LinkTarget) -> Unit,
    modifier: Modifier = Modifier,
    searchTokens: List<String> = emptyList(),
) {
    if (formatted == null) {
        if (searchTokens.isEmpty()) {
            Text(text = AnnotatedString(raw), style = style, modifier = modifier)
        } else {
            val highlightBg = MaterialTheme.colorScheme.tertiaryContainer
            val highlightFg = MaterialTheme.colorScheme.onTertiaryContainer
            val annotated = remember(raw, searchTokens, highlightBg, highlightFg) {
                applySearchHighlight(
                    annotated = AnnotatedString(raw),
                    tokens = searchTokens,
                    highlightBg = highlightBg,
                    highlightFg = highlightFg,
                )
            }
            Text(text = annotated, style = style, modifier = modifier)
        }
    } else {
        ChatFormattedText(
            formatted = formatted,
            outgoing = outgoing,
            style = style,
            onLinkTap = onLinkTap,
            modifier = modifier,
            searchTokens = searchTokens,
        )
    }
}

@Composable
internal fun rememberMessageAccessibilityStrings(item: MessageItem): MessageAccessibilityStrings {
    val unverifiedNicknameSuffix = stringResource(
        R.string.chats_message_sender_unverified_nickname_format,
        item.envelope.senderResolution.displayName,
    )
    val unverifiedNicknameWarning = stringResource(
        R.string.chats_message_sender_unverified_nickname_accessibility_label,
    )
    val possibleMatch = stringResource(R.string.chats_message_sender_possible_match)
    val status = statusAccessibilityLabel(item.footer)
    val hopCount = stringResource(
        R.string.chats_message_hop_count_accessibility_label,
        item.footer.hopCount,
    )
    val path = stringResource(
        R.string.chats_message_path_accessibility_label,
        item.footer.formattedPath.orEmpty(),
    )
    val region = if (item.footer.regionMatchNames.size > 1) {
        stringResource(
            R.string.chats_message_region_ambiguous_accessibility_label,
            item.footer.regionMatchNames.joinToString(", "),
        )
    } else {
        stringResource(
            R.string.chats_message_region_accessibility_label,
            item.footer.regionToShow.orEmpty(),
        )
    }
    return remember(
        unverifiedNicknameSuffix,
        unverifiedNicknameWarning,
        possibleMatch,
        status,
        hopCount,
        path,
        region,
    ) {
        MessageAccessibilityStrings(
            unverifiedNicknameSuffix = unverifiedNicknameSuffix,
            unverifiedNicknameWarning = unverifiedNicknameWarning,
            possibleMatch = possibleMatch,
            status = status,
            hopCount = hopCount,
            path = path,
            region = region,
        )
    }
}

@Composable
internal fun messageAccessibilityActions(
    item: MessageItem,
    onRetry: () -> Unit,
    onOpenReactionDetails: () -> Unit,
    onManualPreviewFetch: () -> Unit,
    onRetryPreviewFetch: () -> Unit,
    onLinkTap: (LinkTarget) -> Unit,
    translationPhase: MessageTranslationPhase?,
    onTranslate: () -> Unit,
    onOpenTrustInfo: (() -> Unit)? = null,
    onOpenRegionHelp: (() -> Unit)? = null,
): List<CustomAccessibilityAction> {
    val linkActions = messageLinkActions(item, onLinkTap)
    val retry = stringResource(R.string.chats_message_action_retry)
    val viewReactions = stringResource(R.string.chats_message_action_view_reactions)
    val retryImage = stringResource(R.string.chats_message_action_retry_image)
    val loadImage = stringResource(R.string.chats_preview_tap_to_load)
    val translate = stringResource(R.string.chats_message_action_translate)
    val senderTrustInfo = stringResource(R.string.android_chat_action_sender_trust_info)
    val regionHelp = stringResource(R.string.android_chat_action_region_help)
    return remember(
        item,
        translationPhase,
        linkActions,
        retry,
        viewReactions,
        retryImage,
        loadImage,
        translate,
        senderTrustInfo,
        regionHelp,
        onRetry,
        onOpenReactionDetails,
        onManualPreviewFetch,
        onRetryPreviewFetch,
        onTranslate,
        onOpenTrustInfo,
        onOpenRegionHelp,
    ) {
        buildList {
            when (translationPhase) {
                MessageTranslationPhase.Offer ->
                    add(
                        CustomAccessibilityAction(translate) {
                            onTranslate()
                            true
                        },
                    )
                else -> Unit
            }
            if (item.footer.showStatusRow && item.footer.status.hasFailed) {
                add(
                    CustomAccessibilityAction(retry) {
                        onRetry()
                        true
                    },
                )
            }
            if (item.content.any { it is MessageFragment.ReactionSummary }) {
                add(
                    CustomAccessibilityAction(viewReactions) {
                        onOpenReactionDetails()
                        true
                    },
                )
            }
            when (item.content.filterIsInstance<MessageFragment.InlineImage>().firstOrNull()?.image?.state) {
                is InlineImage.LoadState.Failed ->
                    add(
                        CustomAccessibilityAction(retryImage) {
                            onRetryPreviewFetch()
                            true
                        },
                    )
                is InlineImage.LoadState.Disabled ->
                    add(
                        CustomAccessibilityAction(loadImage) {
                            onManualPreviewFetch()
                            true
                        },
                    )
                else -> Unit
            }
            if (onOpenTrustInfo != null) {
                add(
                    CustomAccessibilityAction(senderTrustInfo) {
                        onOpenTrustInfo()
                        true
                    },
                )
            }
            if (onOpenRegionHelp != null) {
                add(
                    CustomAccessibilityAction(regionHelp) {
                        onOpenRegionHelp()
                        true
                    },
                )
            }
            addAll(linkActions)
        }
    }
}

@Composable
fun MessageStatusGlyph(footer: MessageFooter, onRetry: () -> Unit, tint: Color, modifier: Modifier = Modifier) {
    if (!footer.showStatusRow) return
    val label = statusAccessibilityLabel(footer)
    val kind = statusVisualKind(footer)
    val reduceMotion = rememberReduceMotion()
    val spec = if (reduceMotion) snap() else tween<Float>(MESSAGE_STATUS_CROSSFADE_MS)
    AnimatedContent(
        targetState = kind,
        modifier = modifier,
        transitionSpec = { fadeIn(spec) togetherWith fadeOut(spec) },
        label = "messageStatusGlyph",
    ) { shown ->
        if (shown == StatusVisualKind.RETRY) {
            RetryAffordance(label = label, onRetry = onRetry, tint = tint)
        } else {
            Row(
                modifier = Modifier.semantics { contentDescription = label },
                horizontalArrangement = Arrangement.spacedBy(STATUS_ROW_GAP_DP.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusVisual(kind = shown, tint = tint)
                visibleRetryAttemptText(footer)?.let { attempt ->
                    Text(
                        text = attempt,
                        style = MaterialTheme.typography.labelSmall,
                        color = tint,
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusVisual(kind: StatusVisualKind, tint: Color) {
    when (kind) {
        StatusVisualKind.SPINNER -> CircularProgressIndicator(
            modifier = Modifier.size(STATUS_SPINNER_DP.dp).clearAndSetSemantics {},
            color = tint,
            strokeWidth = STATUS_SPINNER_STROKE_DP.dp,
        )
        StatusVisualKind.CHECK -> Icon(
            painter = painterResource(STATUS_SUCCESS_ICON),
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(STATUS_ICON_DP.dp),
        )
        StatusVisualKind.RETRY -> Unit
    }
}

@Composable
private fun RetryAffordance(label: String, onRetry: () -> Unit, tint: Color, modifier: Modifier = Modifier) {
    val haptics = rememberAppHaptics()
    Box(
        modifier = modifier
            .size(MIN_TOUCH_TARGET_DP.dp)
            .clickable(role = Role.Button, onClickLabel = label) {
                haptics.selection()
                onRetry()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(STATUS_RETRY_ICON),
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(STATUS_ICON_DP.dp),
        )
    }
}

internal enum class StatusVisualKind { SPINNER, CHECK, RETRY }

internal fun statusVisualKind(footer: MessageFooter): StatusVisualKind = when (val status = footer.status) {
    MessageStatus.Received -> StatusVisualKind.CHECK
    is MessageStatus.DmOutgoing -> when (status.delivery) {
        DmDeliveryStatus.PENDING, DmDeliveryStatus.SENT -> StatusVisualKind.SPINNER
        DmDeliveryStatus.DELIVERED -> StatusVisualKind.CHECK
        DmDeliveryStatus.FAILED -> StatusVisualKind.RETRY
    }
    is MessageStatus.ChannelOutgoing -> when (status.delivery) {
        BroadcastDeliveryStatus.PENDING -> StatusVisualKind.SPINNER
        BroadcastDeliveryStatus.SENT -> StatusVisualKind.CHECK
        BroadcastDeliveryStatus.FAILED -> StatusVisualKind.RETRY
    }
}

internal fun retryDisplayAttempt(retryAttempt: Int): Int = retryAttempt + 1

internal val STATUS_SUCCESS_ICON get() = AppIcons.CheckCircle
internal val STATUS_RETRY_ICON get() = AppIcons.Refresh

internal enum class StatusLabelKind { SENDING, SENT, SENT_MULTIPLE, DELIVERED, FAILED, RETRYING, RETRYING_ATTEMPT }

private fun pendingLabelKind(footer: MessageFooter): StatusLabelKind = when {
    footer.retryAttempt <= 0 -> StatusLabelKind.SENDING
    footer.maxRetryAttempts > 0 -> StatusLabelKind.RETRYING_ATTEMPT
    else -> StatusLabelKind.RETRYING
}

internal fun statusLabelKind(footer: MessageFooter): StatusLabelKind = when (val status = footer.status) {
    MessageStatus.Received -> StatusLabelKind.SENT
    is MessageStatus.DmOutgoing -> when (status.delivery) {
        DmDeliveryStatus.PENDING -> pendingLabelKind(footer)
        DmDeliveryStatus.SENT -> StatusLabelKind.SENDING
        DmDeliveryStatus.DELIVERED -> StatusLabelKind.DELIVERED
        DmDeliveryStatus.FAILED -> StatusLabelKind.FAILED
    }
    is MessageStatus.ChannelOutgoing -> when (status.delivery) {
        BroadcastDeliveryStatus.PENDING -> pendingLabelKind(footer)
        BroadcastDeliveryStatus.SENT ->
            if (footer.sendCount > 1) StatusLabelKind.SENT_MULTIPLE else StatusLabelKind.SENT
        BroadcastDeliveryStatus.FAILED -> StatusLabelKind.FAILED
    }
}

@Composable
internal fun statusAccessibilityLabel(footer: MessageFooter): String = when (statusLabelKind(footer)) {
    StatusLabelKind.SENDING -> stringResource(R.string.chats_message_status_sending)
    StatusLabelKind.SENT -> stringResource(R.string.chats_message_status_sent)
    StatusLabelKind.SENT_MULTIPLE ->
        stringResource(R.string.chats_message_status_sent_multiple, footer.sendCount)
    StatusLabelKind.DELIVERED -> stringResource(R.string.chats_message_status_delivered)
    StatusLabelKind.FAILED -> failedStatusAccessibilityLabel(footer)
    StatusLabelKind.RETRYING -> stringResource(R.string.chats_message_status_retrying)
    StatusLabelKind.RETRYING_ATTEMPT -> retryingAttemptLabel(footer)
}

@Composable
private fun failedStatusAccessibilityLabel(footer: MessageFooter): String {
    val failed = stringResource(R.string.chats_message_status_failed)
    if (!footer.showsNoReceipt) return failed
    val noReceipt = stringResource(R.string.chats_message_status_no_receipt)
    val repeatWord = if (footer.heardRepeats == 1) {
        stringResource(R.string.chats_message_repeat_singular)
    } else {
        stringResource(R.string.chats_message_repeat_plural)
    }
    return listOf(failed, noReceipt, "${footer.heardRepeats} $repeatWord").joinToString(" • ")
}

@Composable
private fun retryingAttemptLabel(footer: MessageFooter): String = stringResource(
    R.string.chats_message_status_retrying_attempt,
    retryDisplayAttempt(footer.retryAttempt),
    footer.maxRetryAttempts,
)

internal fun visibleRetryAttemptText(footer: MessageFooter): String? {
    if (!footer.status.isPending || footer.retryAttempt <= 0 || footer.maxRetryAttempts <= 0) return null
    return "${retryDisplayAttempt(footer.retryAttempt)}/${footer.maxRetryAttempts}"
}

private const val STATUS_ROW_GAP_DP = 3
internal const val STATUS_ICON_DP = 14
private const val STATUS_SPINNER_DP = 12
private const val STATUS_SPINNER_STROKE_DP = 1.5f

internal const val MESSAGE_STATUS_CROSSFADE_MS = 300

@Composable
fun SenderNameLabel(
    resolution: NodeNameResolution,
    modifier: Modifier = Modifier,
    nameColor: Color = MaterialTheme.colorScheme.primary,
    onOpenTrustInfo: (() -> Unit)? = null,
) {
    val nickname = resolution.unverifiedNickname
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(SENDER_LABEL_SPACING_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = nickname ?: resolution.displayName,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = nameColor,
        )
        when (senderLabelTrust(resolution)) {
            SenderLabelTrust.PLAIN -> Unit

            SenderLabelTrust.UNVERIFIED_NICKNAME -> {
                Text(
                    text = stringResource(
                        R.string.chats_message_sender_unverified_nickname_format,
                        resolution.displayName,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SenderTrustMarker(
                    accessibilityLabel = stringResource(
                        R.string.chats_message_sender_unverified_nickname_accessibility_label,
                    ),
                    title = stringResource(R.string.chats_message_sender_unverified_nickname),
                    explanation = stringResource(R.string.chats_message_sender_unverified_nickname_explanation),
                    onOpenTrustInfo = onOpenTrustInfo,
                )
            }

            SenderLabelTrust.POSSIBLE_MATCH -> SenderTrustMarker(
                accessibilityLabel = stringResource(R.string.chats_message_sender_possible_match),
                title = stringResource(R.string.chats_path_hop_possible_match_title),
                explanation = stringResource(R.string.chats_path_hop_possible_match_explanation),
                onOpenTrustInfo = onOpenTrustInfo,
            )
        }
    }
}

enum class SenderLabelTrust { PLAIN, UNVERIFIED_NICKNAME, POSSIBLE_MATCH }

fun senderLabelTrust(resolution: NodeNameResolution): SenderLabelTrust = when {
    resolution.unverifiedNickname != null -> SenderLabelTrust.UNVERIFIED_NICKNAME
    resolution.matchKind == NodeNameMatchKind.FALLBACK -> SenderLabelTrust.POSSIBLE_MATCH
    else -> SenderLabelTrust.PLAIN
}

@Composable
private fun SenderTrustMarker(
    accessibilityLabel: String,
    title: String,
    explanation: String,
    onOpenTrustInfo: (() -> Unit)? = null,
) {
    var isShowingExplanation by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .size(MIN_TOUCH_TARGET_DP.dp)
            .clickable(role = Role.Button, onClickLabel = accessibilityLabel) {
                if (onOpenTrustInfo != null) {
                    onOpenTrustInfo()
                } else {
                    isShowingExplanation = true
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(AppIcons.Info),
            contentDescription = accessibilityLabel,
            tint = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.size(SENDER_TRUST_MARKER_DP.dp),
        )
    }
    if (onOpenTrustInfo == null && isShowingExplanation) {
        AcknowledgedAlertDialog(
            title = title,
            message = explanation,
            confirmLabel = stringResource(R.string.chats_common_ok),
            onDismiss = { isShowingExplanation = false },
        )
    }
}

internal fun senderIdentityColor(name: String, theme: AppTheme, useDark: Boolean, highContrast: Boolean): Color =
    theme.identityGamut.colorForName(
        name = name,
        backgroundLuminances = theme.identitySurfaceLuminances(useDark),
        highContrast = highContrast,
    ).toComposeColor()

private const val MIN_TOUCH_TARGET_DP = 48
private const val SENDER_TRUST_MARKER_DP = 14
private const val SENDER_LABEL_SPACING_DP = 4

@Composable
internal fun MessageBubblePrimaryContent(
    messageId: Uuid,
    outgoing: Boolean,
    translationPhase: MessageTranslationPhase?,
    mcoImage: MCOImageContent?,
    reading: String?,
    formattedText: FormattedText?,
    rawText: String?,
    meshSeqs: List<MeshSeqContent>,
    playbackScope: MeshSeqPlaybackScope?,
    onTranslate: () -> Unit,
    onLinkTap: (LinkTarget) -> Unit,
    searchTokens: List<String> = emptyList(),
) {
    if (translationPhase != null) {
        BubbleTranslationControl(
            phase = translationPhase,
            onTap = onTranslate,
            modifier = Modifier.padding(bottom = TRANSLATION_GAP_DP.dp),
        )
    }
    mcoImage?.let { MCOImageView(content = it) }
    val bodyRaw = reading ?: rawText
    if (bodyRaw != null) {
        MessageBodyText(
            formatted = if (reading != null) null else formattedText,
            raw = bodyRaw,
            outgoing = outgoing,
            style = MaterialTheme.typography.bodyLarge,
            onLinkTap = onLinkTap,
            searchTokens = searchTokens,
        )
    }
    if (meshSeqs.isNotEmpty()) {
        meshSeqs.forEachIndexed { index, seqContent ->
            if (mcoImage != null || bodyRaw != null || index > 0) {
                Spacer(Modifier.height(FRAGMENT_GAP_DP.dp))
            }
            MeshSeqBubble(
                content = seqContent,
                target = playbackScope?.let { scope ->
                    MeshSeqPlaybackTarget.Message(
                        id = messageId,
                        index = index,
                        scope = scope,
                    )
                },
                isFromSelf = outgoing,
            )
        }
    }
}

@Composable
internal fun resolveMessageSpokenBody(
    mcoImage: MCOImageContent?,
    readingDisplay: String?,
    meshSeqSpoken: String?,
    proseText: String,
): String = when {
    mcoImage != null -> stringResource(mcoImage.accessibilityLabelRes())
    readingDisplay != null -> stringResource(R.string.chats_message_reading_accessibility, readingDisplay)
    meshSeqSpoken != null && proseText.isNotBlank() -> "$proseText, $meshSeqSpoken"
    meshSeqSpoken != null -> meshSeqSpoken
    else -> proseText
}
