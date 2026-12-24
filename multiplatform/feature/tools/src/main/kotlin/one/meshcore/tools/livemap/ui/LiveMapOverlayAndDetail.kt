package one.meshcore.tools.livemap.ui

import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.chat.ui.chatClockLabel
import one.meshcore.chat.ui.formatSnrDb
import one.meshcore.core.resources.R
import one.meshcore.map.ui.MapProjectionHandle
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.livemap.LiveMapAnimationScheduler
import one.meshcore.tools.livemap.LiveMapPacketText
import one.meshcore.tools.livemap.LiveMapRoute
import one.meshcore.tools.livemap.LiveMapTimelineModel
import one.meshcore.tools.rxLogReceivedLabel
import one.meshcore.ui.icons.AppIcons
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

private const val TAIL_LAG = 0.14
private const val OUTER_GLOW_ALPHA = 0.18f
private const val INNER_GLOW_ALPHA = 0.32f
private const val CENTER_RISE_MS = 200.0
private const val CENTER_SETTLE_MS = 550.0
private const val CENTER_PEAK_SCALE = 1.45f
private const val CENTER_OVERDAMPED_RATE = 5.0
private const val HALO_DURATION_MS = 800.0
private const val HALO_START_SCALE = 0.6f
private const val HALO_RANGE_SCALE = 1.8f
private const val HALO_PEAK_ALPHA = 0.30f
private const val RING_DURATION_MS = 1100.0
private const val RING_START_SCALE = 0.7f
private const val RING_RANGE_SCALE = 2.9f
private const val SECOND_RING_DELAY_MS = 140.0
private const val SECOND_RING_ALPHA = 0.50f
private const val UNCERTAIN_FILL_ALPHA = 0.50f
private const val UNCERTAIN_RING_ALPHA = 0.45f
private const val REDUCE_MOTION_FADE_IN_MS = 200.0
private val OUTER_GLOW_WIDTH = 12.dp
private val INNER_GLOW_WIDTH = 7.dp
private val CORE_STROKE_WIDTH = 3.5.dp
private val PULSE_RADIUS = 5.5.dp
private val RING_STROKE_WIDTH = 1.2.dp
private val UNCERTAIN_DASH_ON = 4.dp
private val UNCERTAIN_DASH_OFF = 4.dp

@Composable
internal fun LiveMapAnimationOverlay(
    scheduler: LiveMapAnimationScheduler,
    projection: MapProjectionHandle?,
    projectionRevision: Long,
    isDark: Boolean,
    isRunning: Boolean,
    nowMs: () -> Long,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val reduceMotion = remember(context) {
        val scale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        scale == 0f
    }

    var frameNowMs by remember { mutableLongStateOf(nowMs()) }
    LaunchedEffect(isRunning) {
        val anchorWallMs = nowMs()
        frameNowMs = anchorWallMs
        if (!isRunning) return@LaunchedEffect
        val anchorFrameMs = withFrameMillis { it }
        while (true) {
            withFrameMillis { frameMs ->
                frameNowMs = anchorWallMs + (frameMs - anchorFrameMs).coerceAtLeast(0L)
            }
        }
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .clearAndSetSemantics {},
    ) {
        @Suppress("UNUSED_EXPRESSION")
        projectionRevision
        val handle = projection ?: return@Canvas
        val active = scheduler.activeAnimations(frameNowMs)
        for (animation in active) {
            val color = liveMapComposeColor(animation.payloadType, isDark)
            if (!reduceMotion && animation.route.travelSegments.isNotEmpty()) {
                drawStreak(animation, color, frameNowMs, handle)
            }
            for (crossing in animation.crossings) {
                val ageMs = (frameNowMs - crossing.timeMs).toDouble()
                if (ageMs in 0.0..LiveMapAnimationScheduler.PULSE_DURATION_MS.toDouble()) {
                    handle.project(crossing.coordinate)?.let { center ->
                        val uncertain = (crossing.kind as? LiveMapAnimationScheduler.CrossingKind.Hop)
                            ?.confidence
                            ?.isUncertain == true
                        drawPulse(center, ageMs, color, uncertain, reduceMotion)
                    }
                }
            }
        }
    }
}

private fun DrawScope.drawStreak(
    animation: LiveMapAnimationScheduler.Animation,
    color: Color,
    nowMs: Long,
    projection: MapProjectionHandle,
) {
    val duration = animation.travelDurationMs.toDouble()
    if (duration <= 0.0 || nowMs > animation.travelEndMs) return
    val elapsed = (nowMs - animation.startMs).toDouble().coerceIn(0.0, duration)
    val t = elapsed / duration
    val head = LiveMapAnimationScheduler.EASING.progressAtTime(t)
    val tail = LiveMapAnimationScheduler.EASING.progressAtTime(max(0.0, t - TAIL_LAG))
    if (head <= tail) return

    val totalDistance = animation.route.travelLengthMeters
    val waypoints = animation.route.travelWaypoints
    if (waypoints.size < 2 || totalDistance <= 0.0) return

    val startDist = totalDistance * tail
    val endDist = totalDistance * head
    val points = sampleSlice(waypoints, startDist, endDist, projection)
    if (points.size < 2) return

    val path = Path().apply {
        moveTo(points.first().x, points.first().y)
        for (i in 1 until points.size) {
            lineTo(points[i].x, points[i].y)
        }
    }
    val brush = Brush.linearGradient(
        colors = listOf(color.copy(alpha = 0f), color),
        start = points.first(),
        end = points.last(),
    )
    drawPath(
        path = path,
        brush = brush,
        alpha = OUTER_GLOW_ALPHA,
        style = Stroke(width = OUTER_GLOW_WIDTH.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
    drawPath(
        path = path,
        brush = brush,
        alpha = INNER_GLOW_ALPHA,
        style = Stroke(width = INNER_GLOW_WIDTH.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
    drawPath(
        path = path,
        brush = brush,
        alpha = 1f,
        style = Stroke(width = CORE_STROKE_WIDTH.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
}

private fun sampleSlice(
    waypoints: List<one.meshcore.tools.livemap.LiveMapRoute.Waypoint>,
    startDist: Double,
    endDist: Double,
    projection: MapProjectionHandle,
): List<Offset> {
    val result = mutableListOf<Offset>()
    for (i in 0 until waypoints.lastIndex) {
        val a = waypoints[i]
        val b = waypoints[i + 1]
        val segLen = b.distanceMeters - a.distanceMeters
        val overlapsSlice = b.distanceMeters >= startDist && a.distanceMeters <= endDist && segLen > 0.0
        if (overlapsSlice) {
            val f0 = ((startDist - a.distanceMeters) / segLen).coerceIn(0.0, 1.0)
            val f1 = ((endDist - a.distanceMeters) / segLen).coerceIn(0.0, 1.0)
            if (result.isEmpty()) {
                val p0 = interpolate(a.coordinate, b.coordinate, f0)
                projection.project(p0)?.let { result += it }
            }
            val p1 = interpolate(a.coordinate, b.coordinate, f1)
            projection.project(p1)?.let { result += it }
        }
    }
    return result
}

private fun interpolate(
    a: one.meshcore.map.LatLng,
    b: one.meshcore.map.LatLng,
    fraction: Double,
): one.meshcore.map.LatLng = one.meshcore.map.LatLng(
    latitude = a.latitude + (b.latitude - a.latitude) * fraction,
    longitude = a.longitude + (b.longitude - a.longitude) * fraction,
)

private fun DrawScope.drawPulse(
    center: Offset,
    ageMs: Double,
    color: Color,
    uncertain: Boolean,
    reduceMotion: Boolean,
) {
    val pulseR = PULSE_RADIUS.toPx()
    val totalMs = LiveMapAnimationScheduler.PULSE_DURATION_MS.toDouble()
    val alphaScale = if (uncertain) UNCERTAIN_FILL_ALPHA else 1f
    if (reduceMotion) {
        val fadeIn = (ageMs / REDUCE_MOTION_FADE_IN_MS).coerceIn(0.0, 1.0)
        val fadeOut = (1.0 - ageMs / totalMs).coerceIn(0.0, 1.0)
        drawCircle(
            color = color.copy(alpha = (fadeIn * fadeOut).toFloat() * alphaScale),
            radius = pulseR,
            center = center,
        )
        return
    }

    val centerAlpha = ((1.0 - ageMs / totalMs).coerceIn(0.0, 1.0)).toFloat() * alphaScale
    val centerScale = when {
        ageMs < CENTER_RISE_MS -> {
            val t = (ageMs / CENTER_RISE_MS).toFloat()
            1f + (CENTER_PEAK_SCALE - 1f) * sin(t * (PI.toFloat() / 2f))
        }
        ageMs < CENTER_SETTLE_MS -> {
            val t = ((ageMs - CENTER_RISE_MS) / (CENTER_SETTLE_MS - CENTER_RISE_MS))
            val decayed = exp(-CENTER_OVERDAMPED_RATE * t) * cos(PI * t)
            1f + ((CENTER_PEAK_SCALE - 1f) * decayed.toFloat())
        }
        else -> 1f
    }
    drawCircle(
        color = color.copy(alpha = centerAlpha),
        radius = pulseR * centerScale,
        center = center,
    )

    if (ageMs < HALO_DURATION_MS) {
        val t = (ageMs / HALO_DURATION_MS).toFloat()
        val haloScale = HALO_START_SCALE + HALO_RANGE_SCALE * t
        val haloAlpha = HALO_PEAK_ALPHA * (1f - t) * alphaScale
        drawCircle(
            color = color.copy(alpha = haloAlpha),
            radius = pulseR * haloScale,
            center = center,
        )
    }

    val strokePx = RING_STROKE_WIDTH.toPx()
    val dash = if (uncertain) {
        PathEffect.dashPathEffect(floatArrayOf(UNCERTAIN_DASH_ON.toPx(), UNCERTAIN_DASH_OFF.toPx()))
    } else {
        null
    }
    drawExpandingRing(center, ageMs, color, pulseR, strokePx, if (uncertain) UNCERTAIN_RING_ALPHA else 1f, dash)
    if (!uncertain && ageMs > SECOND_RING_DELAY_MS) {
        drawExpandingRing(
            center = center,
            ageMs = ageMs - SECOND_RING_DELAY_MS,
            color = color,
            pulseR = pulseR,
            strokePx = strokePx,
            alphaScale = SECOND_RING_ALPHA,
            dash = null,
        )
    }
}

private fun DrawScope.drawExpandingRing(
    center: Offset,
    ageMs: Double,
    color: Color,
    pulseR: Float,
    strokePx: Float,
    alphaScale: Float,
    dash: PathEffect?,
) {
    if (ageMs < 0.0 || ageMs > RING_DURATION_MS) return
    val t = (ageMs / RING_DURATION_MS).toFloat()
    val radius = pulseR * (RING_START_SCALE + RING_RANGE_SCALE * t)
    val alpha = (1f - t) * alphaScale
    drawCircle(
        color = color.copy(alpha = alpha),
        radius = radius,
        center = center,
        style = Stroke(width = strokePx, pathEffect = dash),
    )
}

private val DETAIL_TILE_SIZE = 44.dp
private val DETAIL_TILE_RADIUS = 11.dp
private val HOP_MARKER_SIZE = 10.dp
private const val UNCERTAIN_MARKER_ALPHA = 0.45f

@Composable
internal fun LiveMapPacketDetailView(
    packetHash: String,
    representative: RxLogEntry,
    arrivals: List<RxLogEntry>,
    routes: List<LiveMapRoute>,
    uniqueNodeNames: Map<String, String>,
    localPublicKey: ByteArray?,
    isDark: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    bottomInset: Dp = 0.dp,
) {
    val youLabel = stringResource(R.string.chats_path_receiver_you)
    val subtitle = routes.firstOrNull()?.let { firstRoute ->
        LiveMapPacketText.subtitle(representative, firstRoute, uniqueNodeNames, localPublicKey, youLabel)
    }
    val formatter = LocalTimestampFormatter.current
    val receivedText = rxLogReceivedLabel(representative.receivedAtEpochMs, formatter)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 8.dp + bottomInset),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LiveMapTypeTile(
                payloadType = representative.payloadType,
                size = DETAIL_TILE_SIZE,
                cornerRadius = DETAIL_TILE_RADIUS,
                isDark = isDark,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(liveMapTypeTitleRes(representative.payloadType)),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            FilledTonalIconButton(onClick = onClose) {
                Icon(
                    painter = painterResource(AppIcons.Close),
                    contentDescription = stringResource(R.string.tools_live_map_close),
                )
            }
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailFactRow(
                    label = stringResource(R.string.tools_live_map_detail_received),
                    value = receivedText,
                )
                representative.snr?.let { snr ->
                    DetailFactRow(
                        label = stringResource(R.string.tools_live_map_detail_snr),
                        value = "${formatSnrDb(
                            snr,
                        )} ${stringResource(R.string.remotenodes_remote_nodes_status_snr_badge_unit)}",
                    )
                }
                representative.rssi?.let { rssi ->
                    DetailFactRow(
                        label = stringResource(R.string.tools_live_map_detail_rssi),
                        value = stringResource(R.string.tools_live_map_detail_rssi_value, rssi),
                    )
                }
                val hopCount = LiveMapPacketText.hopCount(representative)
                val routeKind = stringResource(
                    if (representative.isFlood) R.string.tools_rx_log_flood else R.string.tools_rx_log_direct,
                )
                val hopText = pluralStringResource(R.plurals.android_tools_rx_log_hops, hopCount, hopCount)
                DetailFactRow(
                    label = stringResource(R.string.tools_live_map_detail_hops),
                    value = "$hopText · $routeKind",
                )
                if (arrivals.size > 1) {
                    DetailFactRow(
                        label = stringResource(R.string.tools_live_map_detail_arrivals),
                        value = "${arrivals.size}",
                    )
                }
                DetailFactRow(
                    label = stringResource(R.string.tools_rx_log_hash_label),
                    value = packetHash,
                    monospaced = true,
                )
            }
        }

        val displayedRoutes = if (routes.isEmpty()) listOf(LiveMapRoute.EMPTY) else routes
        displayedRoutes.forEachIndexed { idx, route ->
            val header = if (displayedRoutes.size > 1) {
                stringResource(R.string.tools_live_map_detail_path_numbered, idx + 1)
            } else {
                stringResource(R.string.tools_live_map_detail_path)
            }
            RouteSectionCard(
                header = header,
                route = route,
                localPublicKey = localPublicKey,
                youLabel = youLabel,
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun DetailFactRow(label: String, value: String, monospaced: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = if (monospaced) FontFamily.Monospace else FontFamily.Default,
            ),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun RouteSectionCard(header: String, route: LiveMapRoute, localPublicKey: ByteArray?, youLabel: String) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = header,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (route.origin == null && route.hops.isEmpty()) {
                Text(
                    text = stringResource(R.string.tools_live_map_detail_no_path),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }
            route.origin?.let { origin ->
                val note = stringResource(
                    if (origin.confidence.isUncertain) {
                        R.string.tools_live_map_detail_sender_uncertain
                    } else {
                        R.string.tools_live_map_detail_sender
                    },
                )
                HopRow(title = origin.name, note = note, hashText = null, uncertain = origin.confidence.isUncertain)
            }
            route.hops.forEach { hop ->
                val title = LiveMapPacketText.hopName(hop, localPublicKey, youLabel)
                val note = liveMapConfidenceLabel(hop.confidence, hop.candidateCount, hop.isAhead)
                HopRow(
                    title = title,
                    note = note,
                    hashText = hop.hashHex,
                    uncertain = hop.confidence.isUncertain || hop.isAhead,
                )
            }
            HorizontalDivider()
            HopRow(title = youLabel, note = null, hashText = null, uncertain = false)
        }
    }
}

@Composable
private fun HopRow(title: String, note: String?, hashText: String?, uncertain: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(HOP_MARKER_SIZE)
                .clip(CircleShape)
                .background(
                    MaterialTheme.colorScheme.primary.copy(
                        alpha = if (uncertain) UNCERTAIN_MARKER_ALPHA else 1f,
                    ),
                ),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (note != null) {
                Text(
                    text = note,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (hashText != null) {
            Text(
                text = hashText,
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val RULER_HEIGHT = 36.dp
private val PLAYHEAD_WIDTH = 2.dp
private val BAR_GAP = 3.dp
private val MIN_BAR_HEIGHT = 4.dp
private val MAX_BAR_HEIGHT = 28.dp
private val BAR_CORNER = 2.dp
private val GAP_DASH_ON = 4.dp
private val GAP_DASH_OFF = 3.dp
private val GAP_LINE_WIDTH = 1.dp
private const val MILLIS_PER_SECOND = 1_000L
private const val BAR_MUTED_ALPHA = 0.35f
private const val GAP_LINE_ALPHA = 0.5f

@Composable
internal fun LiveMapTimelineBar(
    timeline: LiveMapTimelineModel,
    playheadEpochMs: Long?,
    isReplay: Boolean,
    isReplayPlaying: Boolean,
    onBeginScrubFromLive: () -> Unit,
    onSuspendForScrub: () -> Unit,
    onResumeAfterScrub: () -> Unit,
    onScrubTo: (Long) -> Unit,
    onReturnToLive: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val formatter = LocalTimestampFormatter.current
    val scrollState = rememberScrollState()
    val coroutineScope = rememberCoroutineScope()
    var isDragging by remember { mutableStateOf(false) }
    var lastHapticBucket by remember { mutableIntStateOf(-1) }

    val primaryColor = MaterialTheme.colorScheme.primary
    val barColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = BAR_MUTED_ALPHA)
    val gapColor = MaterialTheme.colorScheme.outline.copy(alpha = GAP_LINE_ALPHA)

    val scrubberLabel = stringResource(R.string.tools_live_map_accessibility_scrubber)
    val nowLabel = stringResource(R.string.tools_live_map_now)
    val openReplayLabel = stringResource(R.string.tools_live_map_accessibility_open_replay)
    val playheadCaption = if (!isReplay || playheadEpochMs == null) {
        nowLabel
    } else {
        chatClockLabel(playheadEpochMs / MILLIS_PER_SECOND, formatter)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = scrubberLabel
                stateDescription = playheadCaption
                val actions = mutableListOf(
                    CustomAccessibilityAction(openReplayLabel) {
                        onBeginScrubFromLive()
                        true
                    },
                )
                actions += CustomAccessibilityAction(
                    label = nowLabel,
                    action = {
                        onReturnToLive()
                        true
                    },
                )
                customActions = actions
            },
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(RULER_HEIGHT),
        ) {
            val widthDp = maxWidth
            val totalDp = max(timeline.totalWidthDp, 1f).dp
            val scrollEnabled = !timeline.spans.isEmpty()

            LaunchedEffect(timeline.totalWidthDp, playheadEpochMs, isReplay, isDragging) {
                if (isDragging || timeline.spans.isEmpty()) return@LaunchedEffect
                val targetX = if (isReplay && playheadEpochMs != null) {
                    timeline.xOf(playheadEpochMs)
                } else {
                    timeline.totalWidthDp
                }
                val targetPx = with(density) { targetX.dp.toPx() }.roundToInt()
                scrollState.scrollTo(targetPx)
            }

            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .horizontalScroll(scrollState, enabled = false)
                    .pointerInput(timeline, isReplayPlaying, isReplay) {
                        if (!scrollEnabled) return@pointerInput
                        detectHorizontalDragGestures(
                            onDragStart = {
                                isDragging = true
                                if (!isReplay) {
                                    onBeginScrubFromLive()
                                } else {
                                    onSuspendForScrub()
                                }
                            },
                            onDragEnd = {
                                isDragging = false
                                val currentX = with(density) { scrollState.value.toDp().value }
                                val snappedX = LiveMapTimelineModel.snapTarget(
                                    x = currentX,
                                    packetXs = timeline.packetXs,
                                    nowX = timeline.totalWidthDp,
                                ) ?: currentX
                                if (isReplay && snappedX >= timeline.totalWidthDp - SNAP_NOW_EPSILON_DP) {
                                    onReturnToLive()
                                } else {
                                    timeline.timeMsAtX(snappedX)?.let(onScrubTo)
                                    val snappedPx = with(density) { snappedX.dp.toPx() }.roundToInt()
                                    coroutineScope.launch { scrollState.animateScrollTo(snappedPx) }
                                    onResumeAfterScrub()
                                }
                            },
                            onDragCancel = {
                                isDragging = false
                                onResumeAfterScrub()
                            },
                            onHorizontalDrag = { _, dragAmount ->
                                val nextPx = (scrollState.value - dragAmount)
                                    .roundToInt()
                                    .coerceIn(0, scrollState.maxValue)
                                coroutineScope.launch { scrollState.scrollTo(nextPx) }
                                val xDp = with(density) { nextPx.toDp().value }
                                timeline.timeMsAtX(xDp)?.let(onScrubTo)
                                val bucket = timeline.bucketIndexAtX(xDp) ?: -1
                                if (bucket != -1 && bucket != lastHapticBucket) {
                                    lastHapticBucket = bucket
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            },
                        )
                    },
            ) {
                Spacer(Modifier.width(widthDp / 2))
                RulerHistogramCanvas(
                    timeline = timeline,
                    barColor = barColor,
                    gapColor = gapColor,
                    modifier = Modifier
                        .width(totalDp)
                        .height(RULER_HEIGHT),
                )
                Spacer(Modifier.width(widthDp / 2))
            }

            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .width(PLAYHEAD_WIDTH)
                    .height(RULER_HEIGHT),
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    drawRoundRect(
                        color = primaryColor,
                        cornerRadius = CornerRadius(PLAYHEAD_WIDTH.toPx() / 2f),
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
        ) {
            Text(
                text = playheadCaption,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RulerHistogramCanvas(
    timeline: LiveMapTimelineModel,
    barColor: Color,
    gapColor: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        if (timeline.spans.isEmpty()) return@Canvas
        val maxCount = max(timeline.maximumCount, 1)
        val gapPx = BAR_GAP.toPx()
        val minBarPx = MIN_BAR_HEIGHT.toPx()
        val maxBarPx = MAX_BAR_HEIGHT.toPx().coerceAtMost(size.height)
        val cornerPx = BAR_CORNER.toPx()

        for (bucket in timeline.buckets) {
            val leftPx = bucket.x.dp.toPx()
            val widthPx = (bucket.width.dp.toPx() - gapPx).coerceAtLeast(MIN_BAR_WIDTH_PX)
            val ratio = bucket.count.toFloat() / maxCount.toFloat()
            val barH = max(minBarPx, ratio * maxBarPx)
            drawRoundRect(
                color = barColor,
                topLeft = Offset(leftPx, size.height - barH),
                size = Size(widthPx, barH),
                cornerRadius = CornerRadius(cornerPx, cornerPx),
            )
        }

        val dash = PathEffect.dashPathEffect(floatArrayOf(GAP_DASH_ON.toPx(), GAP_DASH_OFF.toPx()))
        for (gap in timeline.gaps) {
            val centerX = (gap.x + LiveMapTimelineModel.GAP_WIDTH_DP / 2f).dp.toPx()
            val y = size.height / 2f
            drawLine(
                color = gapColor,
                start = Offset(centerX - (LiveMapTimelineModel.GAP_WIDTH_DP / 4f).dp.toPx(), y),
                end = Offset(centerX + (LiveMapTimelineModel.GAP_WIDTH_DP / 4f).dp.toPx(), y),
                strokeWidth = GAP_LINE_WIDTH.toPx(),
                pathEffect = dash,
            )
        }
    }
}

private const val MIN_BAR_WIDTH_PX = 2f
private const val SNAP_NOW_EPSILON_DP = 1f
