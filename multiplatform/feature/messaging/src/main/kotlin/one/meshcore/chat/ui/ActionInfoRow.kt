package one.meshcore.chat.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.chat.pathdetail.MessagePathArrivals
import one.meshcore.chat.pathdetail.MessagePathDisplay
import one.meshcore.chat.pathdetail.MessagePathNameResolution
import one.meshcore.chat.pathdetail.MessagePathResolution
import one.meshcore.chat.pathdetail.loadContacts
import one.meshcore.chat.pathdetail.loadDiscoveredRepeaters
import one.meshcore.chat.pathdetail.loadMessageForPath
import one.meshcore.chat.pathdetail.loadRepeatDetails
import one.meshcore.chat.pathdetail.pathReceiverLocation
import one.meshcore.chat.pathdetail.repeaterContacts
import one.meshcore.chat.pathdetail.resolveSenderLocation
import one.meshcore.contact.UserLocation
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.contact.distanceLabel
import one.meshcore.contact.hasLocation
import one.meshcore.contact.relativeAgeLabel
import one.meshcore.contact.ui.ContactAvatar
import one.meshcore.contact.ui.kindLabel
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.model.toSpacedUppercaseHex
import one.meshcore.model.toUppercaseHex
import one.meshcore.remotenode.LPPDisplay
import one.meshcore.remotenode.ui.NeighborPrefixResolver
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McMenuItem

@Composable
fun MessageDetailsCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.medium,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = DETAILS_CARD_H_PADDING, vertical = DETAILS_CARD_V_PADDING),
    ) {
        Column(
            modifier = Modifier.padding(DETAILS_CARD_INNER_PADDING),
            verticalArrangement = Arrangement.spacedBy(DETAILS_CARD_ROW_GAP),
            content = content,
        )
    }
}

@Composable
fun ActionInfoRow(text: String, @DrawableRes icon: Int? = null, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .semantics { contentDescription = text },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(ACTION_INFO_ICON_DP.dp),
            )
            Spacer(Modifier.width(ACTION_INFO_ICON_GAP))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private val DETAILS_CARD_H_PADDING = 16.dp
private val DETAILS_CARD_V_PADDING = 8.dp
private val DETAILS_CARD_INNER_PADDING = 16.dp
private val DETAILS_CARD_ROW_GAP = 8.dp
internal const val ACTION_INFO_ICON_DP = 18
private val ACTION_INFO_ICON_GAP = 12.dp

internal data class BubbleSurfaceColors(val container: Color, val content: Color)

@Composable
internal fun bubbleSurfaceColors(fill: BubbleFillRole): BubbleSurfaceColors {
    val scheme = MaterialTheme.colorScheme
    return when (fill) {
        BubbleFillRole.FAILED -> BubbleSurfaceColors(scheme.error, scheme.onError)
        BubbleFillRole.OUTGOING -> BubbleSurfaceColors(scheme.primary, scheme.onPrimary)
        BubbleFillRole.INCOMING -> BubbleSurfaceColors(scheme.surfaceContainerHigh, scheme.onSurface)
    }
}

@Composable
internal fun regionSpokenText(region: String?, matchNames: List<String>): String? =
    when (regionSpokenKind(region, matchNames.size)) {
        RegionSpokenKind.NONE -> null
        RegionSpokenKind.AMBIGUOUS -> stringResource(
            R.string.chats_message_region_ambiguous_accessibility_label,
            matchNames.joinToString(", "),
        )
        RegionSpokenKind.NAMED -> stringResource(
            R.string.chats_message_region_accessibility_label,
            region.orEmpty(),
        )
    }

@Composable
internal fun RegionAmbiguousDialog(visible: Boolean, matchNames: List<String>, onDismiss: () -> Unit) {
    if (visible) {
        val listBody = "\n" + matchNames.joinToString("\n")
        AcknowledgedAlertDialog(
            title = stringResource(R.string.chats_message_region_ambiguous_popover_title),
            message = stringResource(R.string.chats_message_region_ambiguous_popover_body, listBody),
            confirmLabel = stringResource(R.string.chats_common_ok),
            onDismiss = onDismiss,
        )
    }
}

internal enum class BubbleFillRole {
    FAILED,
    OUTGOING,
    INCOMING,
}

internal data class ChatBubblePlacement(
    val outgoing: Boolean,
    val showSenderAbove: Boolean,
    val showIncomingAvatarColumn: Boolean,
    val fill: BubbleFillRole,
    val siblingIndentDp: Int,
)

internal fun chatBubblePlacement(
    outgoing: Boolean,
    isChannelMessage: Boolean,
    senderName: String,
    showSenderName: Boolean,
    hasFailed: Boolean,
): ChatBubblePlacement {
    val incomingChannel = !outgoing && isChannelMessage
    val fill = when {
        outgoing && hasFailed -> BubbleFillRole.FAILED
        outgoing -> BubbleFillRole.OUTGOING
        else -> BubbleFillRole.INCOMING
    }
    return ChatBubblePlacement(
        outgoing = outgoing,
        showSenderAbove = showSenderName && incomingChannel && senderName.isNotEmpty(),
        showIncomingAvatarColumn = incomingChannel,
        fill = fill,
        siblingIndentDp = if (incomingChannel) INCOMING_AVATAR_COLUMN_WIDTH_DP else 0,
    )
}

internal enum class TranslationSpokenKind {
    ORIGINAL,
}

internal fun translationSpokenKind(): TranslationSpokenKind = TranslationSpokenKind.ORIGINAL

internal enum class RegionSpokenKind {
    NONE,
    AMBIGUOUS,
    NAMED,
}

internal fun regionSpokenKind(region: String?, matchCount: Int): RegionSpokenKind = when {
    region == null -> RegionSpokenKind.NONE
    footerCaptionIsInteractive(matchCount) -> RegionSpokenKind.AMBIGUOUS
    else -> RegionSpokenKind.NAMED
}

@Composable
fun ChatShareMenu(
    canShareLocation: Boolean,
    canShareMyInfo: Boolean,
    onShareLocation: () -> Unit,
    onShareContact: () -> Unit,
    onShareMyInfo: () -> Unit,
    modifier: Modifier = Modifier,
    onPaint: (() -> Unit)? = null,
    onQuickMessages: (() -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    val shareLabel = stringResource(R.string.chats_input_share_button_accessibility_label)
    Box(modifier) {
        FilledTonalIconButton(
            onClick = { expanded = true },
            modifier = Modifier.semantics { contentDescription = shareLabel },
        ) {
            Icon(
                painter = painterResource(AppIcons.Add),
                contentDescription = null,
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            McMenuItem(
                text = stringResource(R.string.chats_share_location),
                leadingIcon = AppIcons.LocationOn,
                enabled = canShareLocation,
                onClick = {
                    expanded = false
                    onShareLocation()
                },
            )
            McMenuItem(
                text = stringResource(R.string.chats_share_contact),
                leadingIcon = AppIcons.Person,
                onClick = {
                    expanded = false
                    onShareContact()
                },
            )
            McMenuItem(
                text = stringResource(R.string.chats_share_my_info),
                leadingIcon = AppIcons.PersonAdd,
                enabled = canShareMyInfo,
                onClick = {
                    expanded = false
                    onShareMyInfo()
                },
            )
            if (onPaint != null) {
                McMenuItem(
                    text = stringResource(R.string.chats_mcoimg_title),
                    leadingIcon = AppIcons.Palette,
                    onClick = {
                        expanded = false
                        onPaint()
                    },
                )
            }
            if (onQuickMessages != null) {
                HorizontalDivider()
                McMenuItem(
                    text = stringResource(R.string.chats_quick_reply_quick_messages_menu),
                    leadingIcon = AppIcons.Chat,
                    onClick = {
                        expanded = false
                        onQuickMessages()
                    },
                )
            }
        }
    }
}

internal suspend fun loadThreadPathPresentation(
    fetches: ThreadPathFetches,
    place: ThreadPathPlace,
): MessagePathPresentation {
    val dto = loadMessageForPath { fetches.fetchMessage(fetches.messageId) }
    if (dto == null) {
        return MessagePathPresentation(
            initialDisplay = MessagePathDisplay(
                available = false,
                rows = emptyList(),
                hasIntermediateHops = false,
                pathString = "",
                pathStringForClipboard = "",
            ),
            arrivals = emptyList(),
        )
    }
    val contacts = loadContacts(fetches.contactStore, fetches.radioId)
    val repeaters = repeaterContacts(contacts)
    val discovered = loadDiscoveredRepeaters(fetches.radioId, fetches.fetchDiscoveredRepeaters)
    val senderPrefix = dto.senderKeyPrefix?.takeIf { prefix -> prefix.isNotEmpty() }
    val sender = MessagePathNameResolution.sender(dto, contacts, place.unknownHopLabel)
    fun hop(raw: ByteArray) = NeighborPrefixResolver.resolveLocated(raw, repeaters, discovered, place.userLocation)
    fun hopName(raw: ByteArray) =
        MessagePathNameResolution.repeater(raw, repeaters, discovered, place.userLocation, place.unknownHopLabel)
    fun displayFor(message: MessageDto, receiverRssi: Int?): MessagePathDisplay = MessagePathDisplay.build(
        message = message,
        resolution = MessagePathResolution(
            senderName = sender.displayName,
            senderNodeID = senderPrefix?.let { prefix -> prefix.copyOf(1).toUppercaseHex() },
            receiverName = place.localNodeName?.takeIf { it.isNotEmpty() } ?: place.youLabel,
            resolveRepeaterName = { raw -> hopName(raw).displayName },
            senderLocation = resolveSenderLocation(
                senderPrefix,
                contacts,
                senderNodeName = dto.senderNodeName,
                isChannelMessage = dto.isChannelMessage,
            ),
            receiverLocation = pathReceiverLocation(place.nodeCoordinate, place.currentLocation),
            resolveRepeaterLocation = loc@{ raw ->
                val resolved = hop(raw) ?: return@loc null
                if (resolved.matchKind != one.meshcore.chat.NodeNameMatchKind.EXACT) return@loc null
                val latitude = resolved.latitude
                val longitude = resolved.longitude
                if (latitude != null && longitude != null) LatLng(latitude, longitude) else null
            },
            resolveRepeaterMatchKind = { raw -> hopName(raw).matchKind },
            senderMatchKind = sender.matchKind,
        ),
        receiverRssi = receiverRssi,
    )
    val repeats = loadRepeatDetails { fetches.fetchRepeats(fetches.messageId) }
    val arrivals = MessagePathArrivals.assemble(dto, repeats.orEmpty())
        .map { arrival ->
            val pathNodes = if (arrival.isFirst && dto.pathNodes == null) null else arrival.pathNodes
            ArrivalPathDisplay(
                arrival,
                displayFor(
                    dto.copy(pathNodes = pathNodes, pathLength = arrival.pathLength, snr = arrival.snr),
                    receiverRssi = arrival.rssi,
                ),
            )
        }
    return MessagePathPresentation(
        initialDisplay = arrivals.firstOrNull()?.display ?: displayFor(dto, receiverRssi = null),
        arrivals = arrivals,
        extrasLoadFailed = repeats == null,
    )
}

internal sealed interface ContactMatchSelection {
    data class Toggle(val isSelected: Boolean) : ContactMatchSelection
    data object Tap : ContactMatchSelection
}

internal enum class ContactMatchRowLine { NAME, LAST_ADVERT, CONTACT_TYPE, LOCATION, DISTANCE, PUBLIC_KEY }

internal fun contactMatchRowLines(contact: ContactDto, userLocation: UserLocation?): List<ContactMatchRowLine> =
    buildList {
        add(ContactMatchRowLine.NAME)
        add(ContactMatchRowLine.LAST_ADVERT)
        add(ContactMatchRowLine.CONTACT_TYPE)
        if (contact.hasLocation) {
            add(ContactMatchRowLine.LOCATION)
            if (contact.distanceLabel(userLocation) != null) add(ContactMatchRowLine.DISTANCE)
        }
        add(ContactMatchRowLine.PUBLIC_KEY)
    }

internal fun contactMatchStateDescription(
    selection: ContactMatchSelection,
    selected: String,
    notSelected: String,
): String? = when (selection) {
    is ContactMatchSelection.Toggle -> if (selection.isSelected) selected else notSelected
    ContactMatchSelection.Tap -> null
}

@Composable
internal fun ContactMatchRow(
    contact: ContactDto,
    selection: ContactMatchSelection,
    userLocation: UserLocation?,
    nowSeconds: Long,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spokenName = contact.displayName
    val selectedLabel = stringResource(R.string.chats_contact_match_accessibility_selected)
    val notSelectedLabel = stringResource(R.string.chats_contact_match_accessibility_not_selected)
    val stateSpoken = contactMatchStateDescription(selection, selectedLabel, notSelectedLabel)
    val lines = contactMatchRowLines(contact, userLocation)
    ListItem(
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                lines.filter { it != ContactMatchRowLine.NAME }.forEach { line ->
                    MatchRowLine(line, contact, userLocation, nowSeconds)
                }
            }
        },
        leadingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selection is ContactMatchSelection.Toggle) {
                    Checkbox(
                        checked = selection.isSelected,
                        onCheckedChange = null,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
                ContactAvatar(contact = contact, size = AVATAR_SIZE)
            }
        },
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = spokenName
                when (selection) {
                    is ContactMatchSelection.Toggle -> {
                        role = Role.Switch
                        if (stateSpoken != null) stateDescription = stateSpoken
                    }
                    ContactMatchSelection.Tap -> role = Role.Button
                }
            },
    ) { MatchRowLine(ContactMatchRowLine.NAME, contact, userLocation, nowSeconds) }
}

@Composable
private fun MatchRowLine(
    line: ContactMatchRowLine,
    contact: ContactDto,
    userLocation: UserLocation?,
    nowSeconds: Long,
) = when (line) {
    ContactMatchRowLine.NAME -> Text(
        text = contact.displayName,
        style = MaterialTheme.typography.bodyLarge,
        fontWeight = FontWeight.Bold,
    )

    ContactMatchRowLine.LAST_ADVERT -> SecondaryLabel(relativeAgeLabel(contact.lastAdvertTimestamp, nowSeconds))

    ContactMatchRowLine.CONTACT_TYPE -> SecondaryLabel(contact.contactType.kindLabel())

    ContactMatchRowLine.LOCATION -> Icon(
        painter = painterResource(AppIcons.LocationOn),
        contentDescription = stringResource(R.string.contacts_row_location),
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(LOCATION_ICON_SIZE),
    )

    ContactMatchRowLine.DISTANCE -> SecondaryLabel(
        stringResource(
            R.string.contacts_row_away,
            contact.distanceLabel(
                userLocation,
                LPPDisplay.currentMeasurementSystem(),
                LPPDisplay.currentLengthSymbols(),
            ).orEmpty(),
        ),
    )

    ContactMatchRowLine.PUBLIC_KEY -> Text(
        text = stringResource(R.string.chats_contact_match_key, contact.publicKey.toSpacedUppercaseHex()),
        style = MaterialTheme.typography.labelSmall,
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = PUBLIC_KEY_MAX_LINES,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun SecondaryLabel(text: String) = Text(
    text = text,
    style = MaterialTheme.typography.labelSmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)

private const val PUBLIC_KEY_MAX_LINES = 2
private val AVATAR_SIZE = 40.dp
private val LOCATION_ICON_SIZE = 16.dp
