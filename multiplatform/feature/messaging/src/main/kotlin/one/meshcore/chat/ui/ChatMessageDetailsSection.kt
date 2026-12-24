@file:OptIn(ExperimentalMaterial3Api::class)

package one.meshcore.chat.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.unit.dp
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessageRepeatDto
import one.meshcore.chat.ChatMessageActionDetails
import one.meshcore.chat.ImageReference
import one.meshcore.chat.MessageFragment
import one.meshcore.chat.MessageItem
import one.meshcore.chat.NodeNameResolution
import one.meshcore.chat.RegionMatchResult
import one.meshcore.chat.pathdetail.MessagePathDisplay
import one.meshcore.chat.reactions.RecentEmojisStore
import one.meshcore.chat.text.FormattedText
import one.meshcore.chat.text.LinkTarget
import one.meshcore.chat.text.MessageLinkAccessibility
import one.meshcore.chat.text.TextSpan
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.UserLocation
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.snrQuality
import one.meshcore.meshseq.MeshSeqSummary
import one.meshcore.model.Uuid
import one.meshcore.ui.ExpressiveSheetContent
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.LocalActionSheetDismiss
import one.meshcore.ui.menu.McActionSheetDivider
import one.meshcore.ui.menu.McActionSheetItem
import one.meshcore.ui.menu.McActionSheetSectionHeader
import one.meshcore.ui.menu.McMenuRole
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.rememberReduceMotion

@Composable
fun ChatMessageDetailsSection(
    message: MessageDto?,
    modifier: Modifier = Modifier,
    pathPresentation: MessagePathPresentation? = null,
    selectedPathArrivalID: Uuid? = null,
    onSelectPathArrival: (Uuid) -> Unit = {},
    isNetworkOffline: Boolean = false,
    onOpenPathMap: ((Uuid?) -> Unit)? = null,
    outgoing: Boolean = false,
    onPathDetailsExpand: (() -> Unit)? = null,
) {
    var pathExpanded by remember { mutableStateOf(false) }
    val pathIntoView = remember { BringIntoViewRequester() }
    LaunchedEffect(pathExpanded) {
        if (pathExpanded) {
            onPathDetailsExpand?.invoke()
            withFrameNanos { }
            pathIntoView.bringIntoView()
        }
    }
    Column(modifier) {
        if (onOpenPathMap != null) {
            McActionSheetItem(
                text = stringResource(
                    if (outgoing) {
                        R.string.chats_message_action_repeat_details
                    } else {
                        R.string.chats_message_action_path_and_details
                    },
                ),
                leadingIcon = if (outgoing) REPEAT_DETAILS_ICON else PATH_DETAILS_ICON,
                trailingIcon = AppIcons.ChevronRight,
                trailingRotationDegrees = if (pathExpanded) 90f else 0f,
                stateDescription = stringResource(
                    if (pathExpanded) {
                        R.string.android_chats_message_action_expanded
                    } else {
                        R.string.android_chats_message_action_collapsed
                    },
                ),
                dismissOnClick = false,
                onClick = { pathExpanded = !pathExpanded },
            )
            if (pathExpanded) {
                PathArrivalExpanded(
                    modifier = Modifier.fillMaxWidth().bringIntoViewRequester(pathIntoView),
                    outgoing = outgoing,
                    pathPresentation = pathPresentation,
                    selectedPathArrivalID = selectedPathArrivalID,
                    onSelectPathArrival = onSelectPathArrival,
                    isNetworkOffline = isNetworkOffline,
                    onOpenPathMap = onOpenPathMap,
                )
            }
        }
        if (message != null) {
            McActionSheetSectionHeader(stringResource(R.string.chats_message_action_details))
            MessageDetailsCard {
                for (line in ChatMessageActionDetails.lines(message)) {
                    DetailRow(line)
                }
            }
        }
    }
}

@Composable
private fun PathArrivalExpanded(
    outgoing: Boolean,
    pathPresentation: MessagePathPresentation?,
    selectedPathArrivalID: Uuid?,
    onSelectPathArrival: (Uuid) -> Unit,
    isNetworkOffline: Boolean,
    onOpenPathMap: (Uuid?) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        when {
            pathPresentation == null -> PathArrivalProgress()
            outgoing && pathPresentation.arrivals.isEmpty() -> PathArrivalEmptyRepeats()
            else -> PathArrivalDetail(
                pathPresentation = pathPresentation,
                selectedPathArrivalID = selectedPathArrivalID,
                onSelectPathArrival = onSelectPathArrival,
                isNetworkOffline = isNetworkOffline,
                onOpenPathMap = onOpenPathMap,
            )
        }
    }
}

@Composable
private fun PathArrivalProgress() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator()
    }
}

@Composable
private fun PathArrivalEmptyRepeats() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(
            text = stringResource(R.string.chats_repeats_empty_state_title),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            text = stringResource(R.string.chats_repeats_empty_state_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PathArrivalDetail(
    pathPresentation: MessagePathPresentation,
    selectedPathArrivalID: Uuid?,
    onSelectPathArrival: (Uuid) -> Unit,
    isNetworkOffline: Boolean,
    onOpenPathMap: (Uuid?) -> Unit,
) {
    val selectedID = selectedPathArrivalID ?: pathPresentation.arrivals.firstOrNull()?.arrival?.id
    val display = pathPresentation.displayFor(selectedID)
    MessagePathArrivalCapsules(
        arrivals = pathPresentation.arrivals,
        selectedID = selectedID,
        onSelect = onSelectPathArrival,
    )
    MessagePathCompactPreview(
        presentation = pathPresentation,
        selectedArrivalID = selectedID,
        isOffline = isNetworkOffline,
        onExpand = { onOpenPathMap(selectedID) },
    )
    if (display.available) {
        MessagePathHopList(
            display = display,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    } else {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Text(
                text = stringResource(R.string.chats_path_unavailable_title),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = stringResource(R.string.chats_path_unavailable_description),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DetailRow(line: ChatMessageActionDetails.Line) {
    when (line) {
        is ChatMessageActionDetails.Line.Sent -> SentDetailRow(line)
        is ChatMessageActionDetails.Line.OriginalSendTime -> ActionInfoRow(
            text = "${stringResource(R.string.chats_message_detail_label_original_send_time)}: " +
                formatMessageDetailDateTime(
                    line.epochSeconds,
                    formatter = LocalTimestampFormatter.current,
                    clock = MessageDetailClock.WITH_SECONDS,
                ),
        )
        is ChatMessageActionDetails.Line.Received -> ActionInfoRow(
            text = "${stringResource(R.string.chats_message_detail_label_received)}: " +
                formatMessageDetailDateTime(
                    line.epochSeconds,
                    formatter = LocalTimestampFormatter.current,
                    clock = MessageDetailClock.WITH_SECONDS,
                ),
        )
        is ChatMessageActionDetails.Line.RoundTrip -> ActionInfoRow(
            text = "${stringResource(R.string.chats_message_detail_label_round_trip)}: " +
                stringResource(R.string.chats_message_detail_value_round_trip_ms, line.milliseconds.toInt()),
        )
        is ChatMessageActionDetails.Line.HeardRepeats -> HeardRepeatsDetailRow(line)
        is ChatMessageActionDetails.Line.Hops -> HopsDetailRow(line)
        is ChatMessageActionDetails.Line.PathHash -> ActionInfoRow(
            text = "${stringResource(R.string.chats_message_detail_label_path_hash)}: " +
                stringResource(R.string.chats_message_detail_value_path_hash_bytes, line.hashSizeBytes),
        )
        is ChatMessageActionDetails.Line.FloodRegion -> FloodRegionDetailRow(line)
        ChatMessageActionDetails.Line.UnscopedFlood -> ActionInfoRow(
            text = "${stringResource(R.string.chats_channel_info_region)}: " +
                stringResource(R.string.chats_channel_info_region_all_regions),
            icon = AppIcons.Public,
        )
        is ChatMessageActionDetails.Line.Snr -> ActionInfoRow(
            text = "${stringResource(R.string.chats_message_detail_label_snr)}: ${snrLabel(line.decibels)}",
        )
        is ChatMessageActionDetails.Line.Rssi -> ActionInfoRow(
            text = "${stringResource(R.string.tools_live_map_detail_rssi)}: " +
                stringResource(R.string.tools_live_map_detail_rssi_value, line.dbm),
        )
        is ChatMessageActionDetails.Line.Mecp -> ActionInfoRow(
            text = "${stringResource(R.string.chats_message_detail_label_mecp)}: ${line.storedText}",
        )
        is ChatMessageActionDetails.Line.MeshSeq -> MeshSeqDetailRows(
            summary = line.summary,
            isChannelDatagram = line.isChannelDatagram,
        )
    }
}

@Composable
internal fun MeshSeqDetailRows(summary: MeshSeqSummary, isChannelDatagram: Boolean?) {
    val title = summary.message?.trim()?.ifEmpty { null }
    if (title != null) {
        ActionInfoRow(text = "${stringResource(R.string.chats_meshseq_detail_title_message)}: $title")
    }
    ActionInfoRow(
        text = "${stringResource(R.string.chats_meshseq_detail_duration)}: ${summary.formattedDuration}",
    )
    ActionInfoRow(
        text = "${stringResource(R.string.chats_meshseq_detail_tempo)}: " +
            stringResource(R.string.chats_meshseq_detail_tempo_value, summary.bpm, summary.meterLabel),
    )
    val partsText = if (summary.hasDrums) {
        stringResource(R.string.chats_meshseq_detail_parts_with_drums, summary.voiceCount)
    } else {
        stringResource(R.string.chats_meshseq_detail_parts_voices_only, summary.voiceCount)
    }
    ActionInfoRow(text = "${stringResource(R.string.chats_meshseq_detail_parts)}: $partsText")
    if (isChannelDatagram != null) {
        val transportText = stringResource(
            if (isChannelDatagram) {
                R.string.chats_meshseq_detail_transport_datagram
            } else {
                R.string.chats_meshseq_detail_transport_text
            },
        )
        ActionInfoRow(text = "${stringResource(R.string.chats_meshseq_detail_transport)}: $transportText")
    }
    ActionInfoRow(
        text = "${stringResource(R.string.chats_meshseq_detail_payload_size)}: " +
            stringResource(R.string.chats_meshseq_detail_payload_bytes, summary.payloadByteCount),
    )
}

@Composable
private fun SentDetailRow(line: ChatMessageActionDetails.Line.Sent) {
    val sentTime = formatMessageDetailDateTime(
        line.epochSeconds,
        formatter = LocalTimestampFormatter.current,
        clock = MessageDetailClock.WITH_SECONDS,
    )
    val sentText = "${stringResource(R.string.chats_message_detail_label_sent)}: $sentTime"
    val adjustedSuffix = if (line.adjusted) {
        " (${stringResource(R.string.chats_message_detail_value_adjusted)})"
    } else {
        ""
    }
    ActionInfoRow(text = sentText + adjustedSuffix)
}

@Composable
private fun HeardRepeatsDetailRow(line: ChatMessageActionDetails.Line.HeardRepeats) {
    val repeatsText = if (line.count == 1) {
        stringResource(R.string.chats_message_detail_summary_heard_repeats_singular)
    } else {
        stringResource(R.string.chats_message_detail_summary_heard_repeats_plural, line.count)
    }
    ActionInfoRow(
        text = "${stringResource(R.string.chats_message_detail_label_heard_repeats)}: $repeatsText",
    )
}

@Composable
private fun HopsDetailRow(line: ChatMessageActionDetails.Line.Hops) {
    val hopText = when {
        line.isDirect -> stringResource(R.string.chats_message_hops_direct)
        line.hopCount == 1 -> stringResource(R.string.chats_message_detail_summary_hop_singular)
        else -> stringResource(R.string.chats_message_detail_summary_hop_plural, line.hopCount)
    }
    ActionInfoRow(
        text = "${stringResource(R.string.chats_message_detail_label_hops)}: $hopText",
        icon = AppIcons.Route,
    )
}

@Composable
private fun FloodRegionDetailRow(line: ChatMessageActionDetails.Line.FloodRegion) {
    ActionInfoRow(
        text = when (val match = line.match) {
            RegionMatchResult.None ->
                "${stringResource(R.string.chats_channel_info_region)}: " +
                    stringResource(R.string.chats_message_detail_value_region_unknown)
            is RegionMatchResult.Unique ->
                "${stringResource(R.string.chats_channel_info_region)}: ${match.name}"
            is RegionMatchResult.Ambiguous ->
                "${stringResource(R.string.chats_message_detail_label_region_ambiguous)}: " +
                    match.names.joinToString(", ")
        },
        icon = AppIcons.Public,
    )
}

@Composable
private fun snrLabel(decibels: Double): String {
    val quality = snrQualityLabel(snrQuality(decibels))
    return messageDetailsSnrVisibleText(
        snrFormatted = formatSnrDb(decibels),
        unit = stringResource(R.string.remotenodes_remote_nodes_status_snr_badge_unit),
        quality = quality,
    )
}

internal fun messageDetailsSnrVisibleText(snrFormatted: String, unit: String, quality: String): String =
    "$snrFormatted $unit ($quality)"

internal val PATH_DETAILS_ICON get() = AppIcons.Route

internal val REPEAT_DETAILS_ICON get() = AppIcons.Repeat

internal fun shouldPresentPathMap(actionsSheetOpen: Boolean, display: MessagePathDisplay?): Boolean =
    !actionsSheetOpen && display != null

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun MessageActionsSheet(
    item: MessageItem,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    replyWithQuote: Boolean = false,
    onReply: (() -> Unit)? = null,
    onSendAgain: (() -> Unit)? = null,
    onBlockSender: (() -> Unit)? = null,
    onSendDm: (() -> Unit)? = null,
    onOpenPathMap: ((Uuid?) -> Unit)? = null,
    onTranslate: (() -> Unit)? = null,
    translateLabel: String? = null,
    recentEmojis: List<String> = RecentEmojisStore.DEFAULT_EMOJIS,
    onReact: ((String) -> Unit)? = null,
    onOpenEmojiPicker: (() -> Unit)? = null,
    messageDetails: MessageDto? = null,
    pathPresentation: MessagePathPresentation? = null,
    isNetworkOffline: Boolean = false,
    onPathDetailsExpand: (() -> Unit)? = null,
    quickReplyStrip: (@Composable (selectedArrivalID: Uuid?) -> Unit)? = null,
) {
    var selectedPathArrivalID by remember(item.id) { mutableStateOf<Uuid?>(null) }
    val accessibilitySize = isAccessibilityDynamicType(LocalDensity.current.fontScale)
    val reduceMotion = rememberReduceMotion()
    val pathDetailsBringIntoView = remember(reduceMotion) { PathDetailsBringIntoViewSpec(reduceMotion) }

    McModalBottomSheet(
        onDismiss = onDismiss,
        modifier = modifier,
    ) { sheetDismiss ->
        CompositionLocalProvider(
            LocalActionSheetDismiss provides sheetDismiss,
            LocalBringIntoViewSpec provides pathDetailsBringIntoView,
        ) {
            ExpressiveSheetContent(modifier = Modifier.fillMaxWidth()) {
                if (onReact != null && !accessibilitySize) {
                    EmojiPickerRow(
                        emojis = recentEmojis,
                        onSelect = { emoji ->
                            onReact(emoji)
                            sheetDismiss.dismiss()
                        },
                        onOpenMore = {
                            onOpenEmojiPicker?.invoke()
                            sheetDismiss.dismiss()
                        },
                        modifier = Modifier.padding(vertical = EMOJI_ROW_V_PADDING),
                    )
                    McActionSheetDivider()
                }
                if (quickReplyStrip != null && !accessibilitySize) {
                    quickReplyStrip(selectedPathArrivalID)
                }
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(bottom = 16.dp),
                ) {
                    if (onReact != null && accessibilitySize) {
                        EmojiPickerRow(
                            emojis = recentEmojis,
                            onSelect = { emoji ->
                                onReact(emoji)
                                sheetDismiss.dismiss()
                            },
                            onOpenMore = {
                                onOpenEmojiPicker?.invoke()
                                sheetDismiss.dismiss()
                            },
                            modifier = Modifier.padding(vertical = EMOJI_ROW_V_PADDING),
                        )
                        McActionSheetDivider()
                    }
                    if (quickReplyStrip != null && accessibilitySize) {
                        quickReplyStrip(selectedPathArrivalID)
                    }
                    MessageActionsRows(
                        replyWithQuote = replyWithQuote,
                        onReply = onReply,
                        onSendDm = onSendDm,
                        onCopy = onCopy,
                        onTranslate = onTranslate,
                        translateLabel = translateLabel,
                        onSendAgain = onSendAgain,
                        messageDetails = messageDetails,
                        pathPresentation = pathPresentation,
                        selectedPathArrivalID = selectedPathArrivalID,
                        onSelectPathArrival = { selectedPathArrivalID = it },
                        isNetworkOffline = isNetworkOffline,
                        onOpenPathMap = onOpenPathMap,
                        outgoing = item.envelope.isOutgoing,
                        onPathDetailsExpand = onPathDetailsExpand,
                        onBlockSender = onBlockSender,
                        onDelete = onDelete,
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageActionsRows(
    replyWithQuote: Boolean,
    onReply: (() -> Unit)?,
    onSendDm: (() -> Unit)?,
    onCopy: () -> Unit,
    onTranslate: (() -> Unit)?,
    translateLabel: String?,
    onSendAgain: (() -> Unit)?,
    messageDetails: MessageDto?,
    pathPresentation: MessagePathPresentation?,
    selectedPathArrivalID: Uuid?,
    onSelectPathArrival: (Uuid) -> Unit,
    isNetworkOffline: Boolean,
    onOpenPathMap: ((Uuid?) -> Unit)?,
    outgoing: Boolean,
    onPathDetailsExpand: (() -> Unit)?,
    onBlockSender: (() -> Unit)?,
    onDelete: () -> Unit,
) {
    val haptics = rememberAppHaptics()
    if (onReply != null) {
        McActionSheetItem(
            text = if (replyWithQuote) {
                stringResource(R.string.chats_message_action_reply)
            } else {
                stringResource(R.string.chats_message_action_mention)
            },
            leadingIcon = AppIcons.Reply,
            onClick = onReply,
        )
    }
    if (onSendDm != null) {
        McActionSheetItem(
            text = stringResource(R.string.chats_message_action_send_dm),
            leadingIcon = SEND_DM_ICON,
            onClick = onSendDm,
        )
    }
    McActionSheetItem(
        text = stringResource(R.string.chats_message_action_copy),
        leadingIcon = AppIcons.ContentCopy,
        onClick = onCopy,
    )
    if (onTranslate != null) {
        McActionSheetItem(
            text = translateLabel ?: stringResource(R.string.chats_message_action_translate),
            leadingIcon = AppIcons.Translate,
            onClick = onTranslate,
        )
    }
    if (onSendAgain != null) {
        McActionSheetItem(
            text = stringResource(R.string.chats_message_action_send_again),
            leadingIcon = SEND_AGAIN_ICON,
            onClick = onSendAgain,
        )
    }
    ChatMessageDetailsSection(
        message = messageDetails,
        pathPresentation = pathPresentation,
        selectedPathArrivalID = selectedPathArrivalID,
        onSelectPathArrival = onSelectPathArrival,
        isNetworkOffline = isNetworkOffline,
        onOpenPathMap = onOpenPathMap,
        outgoing = outgoing,
        onPathDetailsExpand = onPathDetailsExpand,
    )
    McActionSheetDivider()
    if (onBlockSender != null) {
        McActionSheetItem(
            text = stringResource(R.string.chats_message_action_block_sender),
            leadingIcon = BLOCK_SENDER_ICON,
            role = McMenuRole.Destructive,
            onClick = {
                haptics.warning()
                onBlockSender()
            },
        )
    }
    McActionSheetItem(
        text = stringResource(R.string.chats_message_action_delete),
        leadingIcon = AppIcons.Delete,
        role = McMenuRole.Destructive,
        onClick = {
            haptics.warning()
            onDelete()
        },
    )
}

private val EMOJI_ROW_V_PADDING = 8.dp

internal val SEND_AGAIN_ICON get() = AppIcons.Redo

internal val SEND_DM_ICON get() = AppIcons.Forum

internal val BLOCK_SENDER_ICON get() = AppIcons.FrontHand

@Composable
internal fun messageLinkActions(item: MessageItem, onLinkTap: (LinkTarget) -> Unit): List<CustomAccessibilityAction> =
    linkActions(messageLinkActionTargets(item), onLinkTap)

@Composable
internal fun formattedTextLinkActions(
    formatted: FormattedText?,
    onLinkTap: (LinkTarget) -> Unit,
): List<CustomAccessibilityAction> = linkActions(formattedTextLinkActionTargets(formatted), onLinkTap)

internal fun messageLinkActionTargets(item: MessageItem): List<Pair<MessageLinkAccessibility.Label, LinkTarget>> {
    val previewURL = item.content.filterIsInstance<MessageFragment.LinkPreview>().firstOrNull()?.state?.primaryURL
    val spans = item.content.filterIsInstance<MessageFragment.Text>()
        .firstOrNull()?.payload?.formattedText?.spans.orEmpty()
    return linkActionTargets(previewUrl = previewURL, spans = spans)
}

internal fun formattedTextLinkActionTargets(
    formatted: FormattedText?,
    previewUrl: String? = null,
): List<Pair<MessageLinkAccessibility.Label, LinkTarget>> =
    linkActionTargets(previewUrl = previewUrl, spans = formatted?.spans.orEmpty())

private fun linkActionTargets(
    previewUrl: String?,
    spans: List<TextSpan>,
): List<Pair<MessageLinkAccessibility.Label, LinkTarget>> =
    MessageLinkAccessibility.actions(previewUrl = previewUrl, spans = spans)
        .mapNotNull { action -> LinkTarget.parse(action.url)?.let { action.label to it } }

@Composable
private fun linkActions(
    targets: List<Pair<MessageLinkAccessibility.Label, LinkTarget>>,
    onLinkTap: (LinkTarget) -> Unit,
): List<CustomAccessibilityAction> {
    val labels = targets.map { (label, _) -> linkActionLabel(label) }
    return remember(targets, labels, onLinkTap) {
        targets.indices.map { index ->
            val target = targets[index].second
            CustomAccessibilityAction(labels[index]) {
                onLinkTap(target)
                true
            }
        }
    }
}

@Composable
private fun linkActionLabel(label: MessageLinkAccessibility.Label): String = when (label) {
    MessageLinkAccessibility.Label.OpenLink -> stringResource(R.string.chats_message_action_open_link)
    is MessageLinkAccessibility.Label.OpenWebLink ->
        stringResource(R.string.chats_message_action_open_web_link, label.host)

    MessageLinkAccessibility.Label.OpenMapLink -> stringResource(R.string.chats_message_action_open_map_link)
    is MessageLinkAccessibility.Label.AddContact ->
        stringResource(R.string.chats_message_action_add_contact, label.name)

    is MessageLinkAccessibility.Label.OpenChannel ->
        stringResource(R.string.chats_message_action_open_channel, label.name)

    is MessageLinkAccessibility.Label.OpenMention ->
        stringResource(R.string.chats_message_action_open_mention, label.name)

    is MessageLinkAccessibility.Label.OpenHashtag ->
        stringResource(R.string.chats_message_action_open_hashtag, label.channel)
}

internal data class ThreadPathFetches(
    val messageId: Uuid,
    val fetchMessage: suspend (Uuid) -> MessageDto?,
    val fetchRepeats: suspend (Uuid) -> List<MessageRepeatDto>,
    val contactService: ContactService?,
    val radioId: Uuid?,
    val fetchDiscoveredRepeaters: suspend (Uuid) -> List<DiscoveredNodeRecord>,
    val contactStore: ContactStore? = contactService?.store,
)

internal data class ThreadPathPlace(
    val userLocation: UserLocation?,
    val nodeCoordinate: LatLng?,
    val currentLocation: LatLng?,
    val localNodeName: String?,
    val youLabel: String,
    val unknownHopLabel: String,
)

data class MessageAccessibilityStrings(
    val unverifiedNicknameSuffix: String,
    val unverifiedNicknameWarning: String,
    val possibleMatch: String,
    val status: String,
    val hopCount: String,
    val path: String,
    val region: String,
)

fun messageAccessibilityLabel(
    item: MessageItem,
    strings: MessageAccessibilityStrings,
    spokenBody: String? = null,
): String {
    val builder = StringBuilder()
    val envelope = item.envelope
    val footer = item.footer
    val incoming = !envelope.isOutgoing
    if (incoming && footer.isChannelMessage && envelope.senderName.isNotEmpty()) {
        builder.append(senderPrefix(envelope.senderResolution, envelope.senderName, strings))
    }
    builder.append(spokenBody ?: messageText(item))
    if (envelope.isOutgoing) {
        builder.append(", ").append(strings.status)
    } else {
        if (footer.showHop) builder.append(", ").append(strings.hopCount)
        if (!footer.formattedPath.isNullOrEmpty()) builder.append(", ").append(strings.path)
        if (!footer.regionToShow.isNullOrEmpty()) builder.append(", ").append(strings.region)
    }
    return builder.toString()
}

private fun messageText(item: MessageItem): String =
    item.content.filterIsInstance<MessageFragment.Text>().firstOrNull()?.payload?.raw.orEmpty()

private fun senderPrefix(
    resolution: NodeNameResolution,
    senderName: String,
    strings: MessageAccessibilityStrings,
): String = when (senderLabelTrust(resolution)) {
    SenderLabelTrust.UNVERIFIED_NICKNAME ->
        "${resolution.unverifiedNickname} ${strings.unverifiedNicknameSuffix}: ${strings.unverifiedNicknameWarning}, "
    SenderLabelTrust.POSSIBLE_MATCH -> "$senderName: ${strings.possibleMatch}, "
    SenderLabelTrust.PLAIN -> "$senderName: "
}

internal const val ACCESSIBILITY_DYNAMIC_TYPE_FONT_SCALE = 1.6f

internal fun isAccessibilityDynamicType(fontScale: Float): Boolean = fontScale >= ACCESSIBILITY_DYNAMIC_TYPE_FONT_SCALE

@androidx.compose.runtime.Immutable
data class MessagePreviewActions(
    val previewImageBytes: (ImageReference) -> ByteArray? = { null },
    val onManualPreviewFetch: (Uuid) -> Unit = {},
    val onRequestPreviewFetch: (Uuid) -> Unit = {},
    val onRetryPreviewFetch: (Uuid) -> Unit = {},
    val onInlineImageLoadFailed: (Uuid) -> Unit = {},
)
