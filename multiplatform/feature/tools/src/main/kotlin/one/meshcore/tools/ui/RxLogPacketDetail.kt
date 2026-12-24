package one.meshcore.tools.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.chat.NodeNameResolution
import one.meshcore.chat.pathdetail.MessagePathArrival
import one.meshcore.chat.pathdetail.MessagePathArrivals
import one.meshcore.chat.pathdetail.MessagePathDisplay
import one.meshcore.chat.pathdetail.MessagePathNameResolution
import one.meshcore.chat.pathdetail.MessagePathResolution
import one.meshcore.chat.pathdetail.MessagePathSender
import one.meshcore.chat.pathdetail.PathHopRow
import one.meshcore.chat.pathdetail.PathHopType
import one.meshcore.chat.pathdetail.assemble
import one.meshcore.chat.pathdetail.loadContacts
import one.meshcore.chat.pathdetail.loadDiscoveredRepeaters
import one.meshcore.chat.pathdetail.pathReceiverLocation
import one.meshcore.chat.pathdetail.repeaterContacts
import one.meshcore.chat.pathdetail.resolveSenderLocation
import one.meshcore.chat.ui.ArrivalPathDisplay
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.chat.ui.MessageDetailClock
import one.meshcore.chat.ui.MessagePathPresentation
import one.meshcore.chat.ui.MessagePathSheet
import one.meshcore.chat.ui.formatMessageDetailDateTime
import one.meshcore.contact.ContactService
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.UserLocation
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.model.Uuid
import one.meshcore.model.toLowercaseHex
import one.meshcore.remotenode.ui.NeighborPrefixResolver
import one.meshcore.tools.DecryptStatus
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.RxLogPathFraming
import one.meshcore.tools.RxLogPayloadType
import one.meshcore.tools.channelHashByte
import one.meshcore.tools.hopCount
import one.meshcore.tools.isUnscopedTransportCode
import one.meshcore.tools.messageBody
import one.meshcore.tools.payloadTypeName
import one.meshcore.tools.rawPayloadHex
import one.meshcore.tools.recipientPrefix
import one.meshcore.tools.rxLogRegionLabel
import one.meshcore.tools.senderPrefix
import one.meshcore.tools.traceTargetHashes
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.icons.CloseIconButton
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.plainTextClipEntry
import one.meshcore.ui.rememberAppHaptics

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RxLogPacketSheet(
    entry: RxLogEntry,
    arrivals: List<RxLogEntry>,
    labels: RxLogHopLabels,
    onDismiss: () -> Unit,
    deps: RxLogPacketSheetDependencies = RxLogPacketSheetDependencies(),
) {
    val hasSources = deps.contactService != null || deps.fetchDiscoveredRepeaters != null
    var resolved by remember(entry.radioID, deps.contactService, deps.fetchDiscoveredRepeaters) {
        mutableStateOf(RxLogResolvedContacts(isLoading = hasSources))
    }
    LaunchedEffect(entry.radioID, deps.contactService, deps.fetchDiscoveredRepeaters) {
        resolved = loadRxLogResolvedContacts(
            radioId = entry.radioID,
            contactService = deps.contactService,
            fetchDiscoveredRepeaters = deps.fetchDiscoveredRepeaters,
        )
    }
    var selectedID by remember(entry.id) { mutableStateOf<Uuid?>(entry.id) }
    val framing = remember(entry) { RxLogPathFraming.from(entry) }
    val currentLocation = deps.locationService?.currentLocation?.collectAsStateWithLifecycle()?.value
    val place = RxLogDetailPlace(
        radioId = entry.radioID,
        localNodeName = deps.localNodeName,
        localPublicKey = deps.localPublicKey,
        nodeCoordinate = deps.nodeCoordinate,
        currentLocation = currentLocation,
        unknownHopLabel = stringResource(R.string.chats_path_hop_unknown),
        youLabel = labels.youLabel,
    )
    val presentation = remember(entry, arrivals, resolved, place) {
        buildRxLogPathPresentation(entry, arrivals, resolved, place)
    }
    val assembledArrivals = presentation.arrivals.map { it.arrival }
    val resolvedSelectedID = MessagePathArrivals.resolvedSelection(selectedID, assembledArrivals)
    val displayedEntry = remember(resolvedSelectedID, arrivals, entry) {
        arrivals.firstOrNull { it.id == resolvedSelectedID } ?: entry
    }
    var showFullMap by remember { mutableStateOf(false) }

    one.meshcore.ui.McModalBottomSheet(onDismiss = onDismiss) { sheetDismiss ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.tools_rx_log_packet_details),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            RxLogCopyMenu(entry = displayedEntry, framing = framing)
            CloseIconButton(onClick = sheetDismiss::dismiss)
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
        ) {
            RxLogPacketDetail(
                entry = entry,
                labels = labels,
                arrivals = arrivals,
                selectedID = resolvedSelectedID,
                onSelectID = { selectedID = it },
                place = place,
                resolved = resolved,
                isOffline = deps.isOffline,
                onShowFullMap = { showFullMap = true },
            )
        }
    }

    if (showFullMap) {
        MessagePathSheet(
            presentation = presentation.copy(initialSelectionID = resolvedSelectedID),
            onDismiss = { showFullMap = false },
            isOffline = deps.isOffline,
            locationService = deps.locationService,
            mapDisplayPreferences = deps.mapDisplayPreferences,
            knownLocation = { currentLocation ?: deps.nodeCoordinate },
        )
    }
}

@Composable
internal fun RxLogPacketDetail(
    entry: RxLogEntry,
    labels: RxLogHopLabels,
    arrivals: List<RxLogEntry> = emptyList(),
    selectedID: Uuid? = entry.id,
    onSelectID: (Uuid) -> Unit = {},
    place: RxLogDetailPlace = RxLogDetailPlace(
        radioId = entry.radioID,
        unknownHopLabel = stringResource(R.string.chats_path_hop_unknown),
        youLabel = labels.youLabel,
    ),
    resolved: RxLogResolvedContacts = RxLogResolvedContacts(),
    isOffline: Boolean = false,
    onShowFullMap: () -> Unit = {},
) {
    val framing = remember(entry) { RxLogPathFraming.from(entry) }
    val presentation = remember(entry, arrivals, resolved, place) {
        buildRxLogPathPresentation(entry, arrivals, resolved, place)
    }
    val assembledArrivals = presentation.arrivals.map { it.arrival }
    val effectiveSelectedID = MessagePathArrivals.resolvedSelection(selectedID, assembledArrivals)
    val displayedEntry = remember(effectiveSelectedID, arrivals, entry) {
        arrivals.firstOrNull { it.id == effectiveSelectedID } ?: entry
    }
    val traceTargets = remember(entry) { entry.traceTargetHashes().orEmpty() }

    RxLogEntryHeaderSection(entry = displayedEntry, framing = framing, labels = labels)
    RxLogEntryPathSection(
        framing = framing,
        presentation = presentation,
        traceTargets = traceTargets,
        selectedID = effectiveSelectedID,
        onSelectID = onSelectID,
        place = place,
        resolved = resolved,
        isOffline = isOffline,
        onShowFullMap = onShowFullMap,
    )
    RxLogEntryPacketSection(entry = displayedEntry)
}

@Composable
internal fun RxLogCopyMenu(entry: RxLogEntry, framing: RxLogPathFraming) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    var menuOpen by remember { mutableStateOf(false) }

    fun copy(text: String) {
        menuOpen = false
        scope.launch {
            clipboard.setClipEntry(plainTextClipEntry(text))
            haptics.success()
        }
    }

    Box {
        AppIconButton(
            icon = AppIcons.ContentCopy,
            contentDescription = stringResource(R.string.tools_rx_log_copy),
            onClick = { menuOpen = true },
        )
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            McMenuItem(
                text = stringResource(R.string.tools_rx_log_copy_hash),
                onClick = { copy(entry.packetHash) },
            )
            framing.clipboardPath(entry)?.let { path ->
                McMenuItem(
                    text = stringResource(R.string.chats_path_copy_button),
                    onClick = { copy(path) },
                )
            }
            McMenuItem(
                text = stringResource(R.string.tools_rx_log_copy_raw_payload),
                onClick = { copy(entry.rawPayloadHex()) },
            )
        }
    }
}

@Composable
private fun RxLogEntryHeaderSection(entry: RxLogEntry, framing: RxLogPathFraming, labels: RxLogHopLabels) {
    val sender = entry.senderPrefix
    val recipient = entry.recipientPrefix
    val showsDirectRoute = framing == RxLogPathFraming.REMAINING &&
        entry.payloadType == RxLogPayloadType.TEXT_MESSAGE
    val titleParts = buildList {
        add(entry.payloadTypeName)
        entry.channelName?.let(::add)
        if (showsDirectRoute && sender != null && recipient != null) {
            add("${labels.resolvedLabel(sender)} → ${labels.resolvedLabel(recipient)}")
        }
    }
    val formattedDate = formatMessageDetailDateTime(
        epochSeconds = entry.receivedAtEpochMs / MS_PER_SECOND,
        formatter = LocalTimestampFormatter.current,
        clock = MessageDetailClock.WITH_SECONDS,
    )
    val routeText = stringResource(if (entry.isFlood) R.string.tools_rx_log_flood else R.string.tools_rx_log_direct)
    val metadataParts = buildList {
        add(formattedDate)
        add(routeText)
        if (framing == RxLogPathFraming.TRAVERSED && entry.hopCount > 0) {
            add(
                pluralStringResource(
                    R.plurals.android_chats_repeats_hop,
                    entry.hopCount,
                    entry.hopCount,
                ),
            )
        }
    }

    PreferenceHubCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(HEADER_ROW_SPACING),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    painter = painterResource(rxLogPayloadTypeIcon(entry.payloadType)),
                    contentDescription = null,
                    modifier = Modifier.size(HEADER_ICON_SIZE),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = titleParts.joinToString(HEADER_SEPARATOR),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            entry.messageBody?.let { body ->
                SelectionContainer {
                    Text(
                        text = body,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = DECODED_TEXT_MAX_LINES,
                    )
                }
            }
            Text(
                text = metadataParts.joinToString(HEADER_SEPARATOR),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RxLogEntryPacketSection(entry: RxLogEntry) {
    var rawExpanded by remember(entry.id) { mutableStateOf(false) }
    val routeText = stringResource(if (entry.isFlood) R.string.tools_rx_log_flood else R.string.tools_rx_log_direct)
    val sizeText = "${entry.rawPayload.size} ${stringResource(R.string.tools_rx_log_bytes)}"
    val regionText = rxLogPacketRegionText(
        entry = entry,
        unscopedLabel = stringResource(R.string.tools_rx_log_region_unscoped),
        unresolvedLabel = stringResource(R.string.tools_rx_log_region_unresolved),
    )
    val channelHashHex = entry.channelHashByte?.let { byteArrayOf(it.toByte()).toLowercaseHex() }

    RxLogSectionHeader(stringResource(R.string.tools_rx_log_packet_section))
    PreferenceHubSegmentedGroup {
        row { PacketDetailRow(stringResource(R.string.tools_rx_log_route_label), routeText) }
        row { PacketDetailRow(stringResource(R.string.tools_rx_log_size_label), sizeText) }
        row {
            PacketDetailRow(
                label = stringResource(R.string.tools_rx_log_hash_label),
                value = entry.packetHash,
                isMonospace = true,
                maxLines = HASH_MAX_LINES,
                overflow = TextOverflow.MiddleEllipsis,
                selectable = true,
            )
        }
        row { PacketDetailRow(stringResource(R.string.tools_rx_log_version_label), entry.payloadVersion.toString()) }
        regionText?.let { region ->
            row(key = "region") { PacketDetailRow(stringResource(R.string.tools_rx_log_region_label), region) }
        }
        channelHashHex?.let { hash ->
            row(key = "channel_hash") {
                PacketDetailRow(
                    label = stringResource(R.string.tools_rx_log_channel_hash_label),
                    value = hash,
                    isMonospace = true,
                    selectable = true,
                )
            }
        }
        row {
            Column(Modifier.fillMaxWidth()) {
                ListItem(
                    trailingContent = {
                        Icon(
                            painter = painterResource(
                                if (rawExpanded) AppIcons.KeyboardArrowUp else AppIcons.ExpandMore,
                            ),
                            contentDescription = null,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { rawExpanded = !rawExpanded },
                ) { Text(stringResource(R.string.tools_rx_log_raw_payload)) }
                if (rawExpanded) {
                    SelectionContainer {
                        Text(
                            text = rxLogHexDump(entry.rawPayload).ifEmpty { EMPTY_RAW_PLACEHOLDER },
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PacketDetailRow(
    label: String,
    value: String,
    isMonospace: Boolean = false,
    maxLines: Int = DETAIL_VALUE_MAX_LINES,
    overflow: TextOverflow = TextOverflow.Ellipsis,
    selectable: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterEnd,
        ) {
            val valueText = @Composable {
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = if (isMonospace) FontFamily.Monospace else FontFamily.Default,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = maxLines,
                    overflow = overflow,
                )
            }
            if (selectable) {
                SelectionContainer { valueText() }
            } else {
                valueText()
            }
        }
    }
}

private const val DECODED_TEXT_MAX_LINES = Int.MAX_VALUE
private const val HASH_MAX_LINES = 1
private const val DETAIL_VALUE_MAX_LINES = 1
private const val MS_PER_SECOND = 1000.0
private const val HEADER_SEPARATOR = " · "
private const val EMPTY_RAW_PLACEHOLDER = "—"
private val HEADER_ROW_SPACING = 6.dp
private val HEADER_ICON_SIZE = 18.dp

internal data class RxLogPacketSheetDependencies(
    val contactService: ContactService? = null,
    val fetchDiscoveredRepeaters: (suspend (Uuid) -> List<DiscoveredNodeRecord>)? = null,
    val localNodeName: String? = null,
    val localPublicKey: ByteArray? = null,
    val nodeCoordinate: LatLng? = null,
    val locationService: LocationService? = null,
    val mapDisplayPreferences: MapDisplayPreferencesStore? = null,
    val isOffline: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RxLogPacketSheetDependencies) return false
        return contactService == other.contactService &&
            fetchDiscoveredRepeaters == other.fetchDiscoveredRepeaters &&
            localNodeName == other.localNodeName &&
            localPublicKey.contentEquals(other.localPublicKey) &&
            nodeCoordinate == other.nodeCoordinate &&
            locationService == other.locationService &&
            mapDisplayPreferences == other.mapDisplayPreferences &&
            isOffline == other.isOffline
    }

    override fun hashCode(): Int {
        var result = contactService?.hashCode() ?: 0
        result = 31 * result + (fetchDiscoveredRepeaters?.hashCode() ?: 0)
        result = 31 * result + (localNodeName?.hashCode() ?: 0)
        result = 31 * result + (localPublicKey?.contentHashCode() ?: 0)
        result = 31 * result + (nodeCoordinate?.hashCode() ?: 0)
        result = 31 * result + (locationService?.hashCode() ?: 0)
        result = 31 * result + (mapDisplayPreferences?.hashCode() ?: 0)
        result = 31 * result + isOffline.hashCode()
        return result
    }
}

@Immutable
internal data class RxLogDetailPlace(
    val radioId: Uuid?,
    val localNodeName: String? = null,
    val localPublicKey: ByteArray? = null,
    val nodeCoordinate: LatLng? = null,
    val currentLocation: LatLng? = null,
    val unknownHopLabel: String,
    val youLabel: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RxLogDetailPlace) return false
        return radioId == other.radioId &&
            localNodeName == other.localNodeName &&
            localPublicKey.contentEquals(other.localPublicKey) &&
            nodeCoordinate == other.nodeCoordinate &&
            currentLocation == other.currentLocation &&
            unknownHopLabel == other.unknownHopLabel &&
            youLabel == other.youLabel
    }

    override fun hashCode(): Int {
        var result = radioId?.hashCode() ?: 0
        result = 31 * result + (localNodeName?.hashCode() ?: 0)
        result = 31 * result + (localPublicKey?.contentHashCode() ?: 0)
        result = 31 * result + (nodeCoordinate?.hashCode() ?: 0)
        result = 31 * result + (currentLocation?.hashCode() ?: 0)
        result = 31 * result + unknownHopLabel.hashCode()
        result = 31 * result + youLabel.hashCode()
        return result
    }
}

@Immutable
internal data class RxLogResolvedContacts(
    val contacts: List<ContactDto> = emptyList(),
    val repeaters: List<ContactDto> = emptyList(),
    val discoveredRepeaters: List<DiscoveredNodeRecord> = emptyList(),
    val isLoading: Boolean = false,
)

internal suspend fun loadRxLogResolvedContacts(
    radioId: Uuid?,
    contactService: ContactService?,
    fetchDiscoveredRepeaters: (suspend (Uuid) -> List<DiscoveredNodeRecord>)?,
): RxLogResolvedContacts {
    if (radioId == null || (contactService == null && fetchDiscoveredRepeaters == null)) {
        return RxLogResolvedContacts(isLoading = false)
    }
    val contacts = loadContacts(contactService, radioId)
    val repeaters = repeaterContacts(contacts)
    val discovered = if (fetchDiscoveredRepeaters != null) {
        loadDiscoveredRepeaters(radioId, fetchDiscoveredRepeaters)
    } else {
        emptyList()
    }
    return RxLogResolvedContacts(
        contacts = contacts,
        repeaters = repeaters,
        discoveredRepeaters = discovered,
        isLoading = false,
    )
}

internal fun resolveRxLogRepeater(
    hash: ByteArray,
    resolved: RxLogResolvedContacts,
    userLocation: UserLocation?,
    unknownLabel: String,
): NodeNameResolution = MessagePathNameResolution.repeater(
    hashBytes = hash,
    repeaters = resolved.repeaters,
    discovered = resolved.discoveredRepeaters,
    userLocation = userLocation,
    unknownLabel = unknownLabel,
)

internal fun buildRxLogPathPresentation(
    entry: RxLogEntry,
    arrivalEntries: List<RxLogEntry>,
    resolved: RxLogResolvedContacts,
    place: RxLogDetailPlace,
): MessagePathPresentation {
    val sender = MessagePathSender.from(entry, place.localPublicKey)
    val receiverName = place.localNodeName?.takeIf { it.isNotEmpty() } ?: place.youLabel
    val userLocation = place.currentLocation?.let { UserLocation(it.latitude, it.longitude) }
    val senderResolution = MessagePathNameResolution.sender(
        sender = sender,
        contacts = resolved.contacts,
        localDeviceName = receiverName,
        unknownLabel = place.unknownHopLabel,
    )
    val senderNodeID = MessagePathNameResolution.senderNodeID(sender)
    val senderLocation = resolveSenderLocation(sender, resolved.contacts)
    val receiverLocation = pathReceiverLocation(place.nodeCoordinate, place.currentLocation)

    fun hopLocation(raw: ByteArray): LatLng? {
        val located = NeighborPrefixResolver.resolveLocated(
            raw,
            resolved.repeaters,
            resolved.discoveredRepeaters,
            userLocation,
        ) ?: return null
        if (located.matchKind != NodeNameMatchKind.EXACT) return null
        val lat = located.latitude
        val lng = located.longitude
        return if (lat != null && lng != null) LatLng(lat, lng) else null
    }

    val resolution = MessagePathResolution(
        senderName = senderResolution.displayName,
        senderNodeID = senderNodeID,
        receiverName = receiverName,
        resolveRepeaterName = { raw ->
            resolveRxLogRepeater(raw, resolved, userLocation, place.unknownHopLabel).displayName
        },
        senderLocation = senderLocation,
        receiverLocation = receiverLocation,
        resolveRepeaterLocation = ::hopLocation,
        resolveRepeaterMatchKind = { raw ->
            resolveRxLogRepeater(raw, resolved, userLocation, place.unknownHopLabel).matchKind
        },
        senderMatchKind = senderResolution.matchKind,
    )
    val arrivals = MessagePathArrivals.assemble(entry, arrivalEntries).map { arrival ->
        ArrivalPathDisplay(
            arrival = arrival,
            display = MessagePathDisplay.build(arrival, resolution),
        )
    }
    return MessagePathPresentation(
        initialDisplay = arrivals.firstOrNull()?.display ?: MessagePathDisplay.build(
            MessagePathArrivals.assemble(entry, emptyList()).single(),
            resolution,
        ),
        arrivals = arrivals,
        initialSelectionID = entry.id,
    )
}

internal fun buildRxLogReceiverRow(receiverName: String, arrival: MessagePathArrival?): PathHopRow = PathHopRow(
    type = PathHopType.Receiver,
    nodeName = receiverName,
    nodeID = null,
    snr = arrival?.snr,
    rssi = arrival?.rssi,
)

internal fun rxLogPacketRegionText(entry: RxLogEntry, unscopedLabel: String, unresolvedLabel: String): String? {
    if (entry.decryptStatus != DecryptStatus.SUCCESS) return null
    val transportCode = entry.transportCode?.takeIf { it.isNotEmpty() } ?: return null
    if (isUnscopedTransportCode(transportCode)) return unscopedLabel
    return rxLogRegionLabel(entry.regionScope, entry.regionScopeMatches, unresolvedLabel)
}
