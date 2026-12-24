package one.meshcore.chat.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.chat.NodeNameResolution
import one.meshcore.chat.pathdetail.MessagePathDisplay
import one.meshcore.chat.pathdetail.MessagePathMapBuilder
import one.meshcore.chat.pathdetail.PathHopRow
import one.meshcore.chat.pathdetail.PathHopType
import one.meshcore.core.resources.R
import one.meshcore.map.CENTER_ON_USER_SPAN_DEG
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.snrQuality
import one.meshcore.map.ui.LocalMapOffline
import one.meshcore.map.ui.MapLibreHost
import one.meshcore.map.ui.MapLocateButton
import one.meshcore.map.ui.MapOptionsMenu
import one.meshcore.map.ui.PathDistanceBanner
import one.meshcore.map.ui.rememberMapDisplayChrome
import one.meshcore.map.ui.rememberNetworkOnlyStyleGate
import one.meshcore.map.ui.rememberSnrBadgeFormatter
import one.meshcore.model.toUppercaseHex
import one.meshcore.ui.PathHopChipRow
import one.meshcore.ui.PossibleMatchMarker
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.SignalBarMeter
import one.meshcore.ui.barTint
import one.meshcore.ui.filledBarCount
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.pathHopChipLabels
import one.meshcore.ui.plainTextClipEntry
import one.meshcore.ui.rememberAppHaptics

@Composable
fun MessagePathSheet(
    presentation: MessagePathPresentation,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    isOffline: Boolean = LocalMapOffline.current,
    locationService: LocationService? = null,
    mapDisplayPreferences: one.meshcore.map.MapDisplayPreferencesStore? = null,
    knownLocation: () -> LatLng? = { null },
) {
    var selectedArrivalID by remember(presentation) {
        mutableStateOf(
            presentation.arrivals.firstOrNull { it.arrival.id == presentation.initialSelectionID }?.arrival?.id
                ?: presentation.arrivals.firstOrNull()?.arrival?.id,
        )
    }
    val display = presentation.displayFor(selectedArrivalID)
    val mapChrome = rememberMapDisplayChrome(mapDisplayPreferences)
    val (styleDisabled, styleDisabledReason) = rememberNetworkOnlyStyleGate(isNetworkAvailable = !isOffline)
    ShellCoverDialog(
        onDismiss = onDismiss,
        modifier = modifier,
        title = stringResource(R.string.chats_path_map),
    ) { innerPadding ->
        val snrFormatter = rememberSnrBadgeFormatter()
        val plot = remember(display, snrFormatter) {
            MessagePathMapBuilder.build(display, formatter = snrFormatter)
        }
        Column(Modifier.fillMaxSize().padding(innerPadding)) {
            MessagePathArrivalCapsules(
                arrivals = presentation.arrivals,
                selectedID = selectedArrivalID,
                onSelect = { selectedArrivalID = it },
            )
            val routeHops = display.mapHopCount
            if (display.available && MessagePathMapBuilder.showsPathMap(plot, routeHops)) {
                var cameraTarget by remember(plot) { mutableStateOf(plot.region) }
                var cameraTargetVersion by remember { mutableIntStateOf(0) }
                fun moveCamera(region: MapCameraRegion) {
                    cameraTarget = region
                    cameraTargetVersion += 1
                }
                MessagePathMapOverlay(
                    plot = plot,
                    hopCount = routeHops ?: 0,
                    cameraTarget = cameraTarget,
                    cameraTargetVersion = cameraTargetVersion,
                    isOffline = isOffline,
                    locationService = locationService,
                    knownLocation = knownLocation,
                    mapChrome = mapChrome,
                    styleDisabled = styleDisabled,
                    styleDisabledReason = styleDisabledReason,
                    onCamera = ::moveCamera,
                    onCenterOnPath = plot.region?.let { region -> { moveCamera(region) } },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            } else {
                val unplaceable = (routeHops ?: 0) > 0
                ChatDetailEmptyPane(
                    title = stringResource(
                        if (unplaceable) {
                            R.string.chats_path_unplaceable_title
                        } else {
                            R.string.chats_path_unavailable_title
                        },
                    ),
                    description = stringResource(
                        if (unplaceable) {
                            R.string.chats_path_unplaceable_description
                        } else {
                            R.string.chats_path_unavailable_description
                        },
                    ),
                    icon = AppIcons.Map,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
fun MessagePathHopList(display: MessagePathDisplay, modifier: Modifier = Modifier, showsCopyBar: Boolean = true) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    Column(modifier.fillMaxWidth()) {
        PreferenceHubSegmentedGroup {
            display.rows.forEachIndexed { index, hop ->
                row(key = index) {
                    PathHopRowContent(hop = hop)
                }
            }
        }
        if (showsCopyBar && display.hasIntermediateHops) {
            val copyLabel = stringResource(R.string.chats_path_copy_accessibility)
            val copyHint = stringResource(R.string.chats_path_copy_hint)
            ListItem(
                trailingContent = {
                    IconButton(onClick = {
                        scope.launch {
                            clipboard.setClipEntry(plainTextClipEntry(display.pathStringForClipboard))
                            haptics.success()
                        }
                    }) {
                        Icon(
                            painter = painterResource(PATH_COPY_ICON),
                            contentDescription = "$copyLabel. $copyHint",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                PathHopChipRow(hops = pathHopChipLabels(display.pathString))
            }
        }
    }
}

@Composable
fun PathRepeaterHopRows(hashes: List<ByteArray>, resolveRepeater: (ByteArray) -> NodeNameResolution) {
    hashes.forEachIndexed { index, hash ->
        val resolution = resolveRepeater(hash)
        PathHopRowContent(
            hop = PathHopRow(
                type = PathHopType.Intermediate(index + 1),
                nodeName = resolution.displayName,
                nodeID = hash.toUppercaseHex(),
                snr = null,
                matchKind = resolution.matchKind,
            ),
        )
    }
}

@Composable
fun PathHopRowContent(hop: PathHopRow) {
    val unknown = stringResource(R.string.chats_path_hop_unknown)
    val role = when (val type = hop.type) {
        PathHopType.Sender -> stringResource(R.string.chats_path_hop_sender)
        is PathHopType.Intermediate -> stringResource(R.string.chats_path_hop_number, type.number)
        PathHopType.Receiver -> stringResource(R.string.chats_path_receiver_label)
    }
    val name = hop.nodeName?.takeIf { it.isNotEmpty() } ?: hop.nodeID ?: unknown
    val signalLines = pathHopSignalLines(
        isReceiver = hop.type == PathHopType.Receiver,
        hasSnr = hop.snr != null,
        hasRssi = hop.rssi != null,
    )
    val snrSpoken = hop.snr?.takeIf { PathHopSignalLine.SNR in signalLines }?.let { snr ->
        stringResource(
            R.string.chats_path_hop_signal_quality,
            snrQualityLabel(snrQuality(snr)),
            formatSnrDb(snr),
        )
    }
    val rssiSpoken = hop.rssi?.takeIf { PathHopSignalLine.RSSI in signalLines }?.let { rssi ->
        stringResource(R.string.chats_path_hop_rssi, rssi)
    }
    val idSpoken = hop.nodeID?.let { stringResource(R.string.chats_path_hop_node_id, it) }
    val spokenLabel = "$role: $name"
    val spokenValue = listOfNotNull(snrSpoken, rssiSpoken, idSpoken).joinToString(", ")
    val trailingSnr = hop.snr?.takeIf { PathHopSignalLine.SNR in signalLines }
    val trailingRssi = hop.rssi?.takeIf { PathHopSignalLine.RSSI in signalLines }
    ListItem(
        supportingContent = { Text(role) },
        trailingContent = if (signalLines.isEmpty()) {
            null
        } else {
            {
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(PATH_HOP_SNR_GAP),
                ) {
                    trailingSnr?.let { snr ->
                        val quality = snrQuality(snr)
                        SignalBarMeter(
                            filledBars = quality.filledBarCount,
                            tint = quality.barTint(),
                            modifier = Modifier.testTag(PATH_HOP_SIGNAL_BARS_TAG),
                        )
                        Text(
                            text = pathHopCompactSnrVisibleText(
                                snrFormatted = formatSnrDb(snr),
                                snrWord = stringResource(R.string.remotenodes_remote_nodes_history_snr),
                                unit = stringResource(R.string.remotenodes_remote_nodes_status_snr_badge_unit),
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    trailingRssi?.let { rssi ->
                        Text(
                            text = stringResource(R.string.chats_path_hop_rssi, rssi),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                contentDescription = spokenLabel
                if (spokenValue.isNotEmpty()) {
                    stateDescription = spokenValue
                }
            },
    ) {
        Column {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                hop.nodeID?.takeIf { it != name }?.let { id ->
                    Text(
                        text = id,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(name)
                if (hop.matchKind == NodeNameMatchKind.FALLBACK) {
                    PossibleMatchMarker()
                }
            }
            Spacer(Modifier.height(PATH_HOP_NAME_GAP))
        }
    }
}

@Composable
private fun MessagePathMapOverlay(
    plot: MessagePathMapBuilder.Plot,
    hopCount: Int,
    cameraTarget: MapCameraRegion?,
    cameraTargetVersion: Int,
    isOffline: Boolean,
    locationService: LocationService?,
    knownLocation: () -> LatLng?,
    mapChrome: one.meshcore.map.ui.MapDisplayChrome,
    styleDisabled: (one.meshcore.map.MapStyleSelection) -> Boolean,
    styleDisabledReason: (one.meshcore.map.MapStyleSelection) -> String?,
    onCamera: (MapCameraRegion) -> Unit,
    modifier: Modifier = Modifier,
    onOpenFullMap: (() -> Unit)? = null,
    onCenterOnPath: (() -> Unit)? = null,
) {
    Box(
        modifier.then(
            if (onOpenFullMap != null) Modifier.clickable(onClick = onOpenFullMap) else Modifier,
        ),
    ) {
        MapLibreHost(
            points = plot.points,
            lines = plot.lines,
            initialCamera = plot.region,
            cameraTarget = cameraTarget,
            cameraTargetVersion = cameraTargetVersion,
            isOffline = isOffline,
            style = mapChrome.style,
            colorSchemePreference = mapChrome.colorScheme,
            showLabels = mapChrome.showLabels,
            showsGrid = mapChrome.showGrid,
            clusteringEnabled = mapChrome.clusteringEnabled,
            northLocked = mapChrome.northLocked,
            showsScale = true,
            modifier = Modifier.fillMaxSize(),
        )
        PathDistanceBanner(
            hopCount = hopCount,
            totalPathDistanceMeters = plot.totalPathDistanceMeters,
            isDistanceIncomplete = plot.isDistanceIncomplete,
            modifier = Modifier.align(Alignment.TopCenter),
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.End,
        ) {
            if (onCenterOnPath != null) {
                SmallFloatingActionButton(
                    onClick = onCenterOnPath,
                    containerColor = FloatingActionButtonDefaults.containerColor,
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Timeline),
                        contentDescription = stringResource(R.string.chats_path_center_on_path),
                    )
                }
            }
            MapLocateButton(
                locationService = locationService,
                knownLocation = knownLocation,
                onFrame = onCamera,
                spanDeg = CENTER_ON_USER_SPAN_DEG,
            )
            MapOptionsMenu(
                chrome = mapChrome,
                styleDisabled = styleDisabled,
                styleDisabledReason = styleDisabledReason,
            )
        }
    }
}

fun formatSnrDb(snr: Double): String {
    val rounded = ((snr * SNR_DECIMAL_FACTOR).toInt()) / SNR_DECIMAL_FACTOR
    return "$rounded"
}

enum class PathHopSignalLine { BARS, SNR, RSSI }

fun pathHopSignalLines(isReceiver: Boolean, hasSnr: Boolean, hasRssi: Boolean): List<PathHopSignalLine> {
    if (!isReceiver) return emptyList()
    return buildList {
        if (hasSnr) {
            add(PathHopSignalLine.BARS)
            add(PathHopSignalLine.SNR)
        }
        if (hasRssi) add(PathHopSignalLine.RSSI)
    }
}

fun pathHopShowsTrailingSignal(isReceiver: Boolean, hasSnr: Boolean, hasRssi: Boolean = false): Boolean =
    pathHopSignalLines(isReceiver, hasSnr, hasRssi).isNotEmpty()

fun pathHopCompactSnrVisibleText(snrFormatted: String, snrWord: String, unit: String): String =
    "$snrWord $snrFormatted $unit"

private val PATH_HOP_NAME_GAP = 2.dp
private val PATH_HOP_SNR_GAP = 2.dp

const val PATH_HOP_SIGNAL_BARS_TAG = "pathHopSignalBars"

private const val SNR_DECIMAL_FACTOR = 10.0
