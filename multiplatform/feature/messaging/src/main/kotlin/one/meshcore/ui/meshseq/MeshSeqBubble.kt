package one.meshcore.ui.meshseq

import android.content.res.Resources
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import one.meshcore.core.resources.R
import one.meshcore.meshseq.MeshSeqContent
import one.meshcore.meshseq.MeshSeqPlaybackTarget
import one.meshcore.meshseq.MeshSeqSummary
import one.meshcore.ui.LocalReduceMotion
import one.meshcore.ui.icons.AppIcons

private val PLAY_BUTTON_SIZE = 44.dp
private val LOOP_BUTTON_SIZE = 36.dp
private val ROW_SPACING = 8.dp
private val VERTICAL_SPACING = 6.dp
private val PILL_CORNER_RADIUS = 10.dp
private val BUBBLE_WIDTH = 248.dp
private val STANDARD_STRIP_WIDTH = BUBBLE_WIDTH - PLAY_BUTTON_SIZE - LOOP_BUTTON_SIZE - ROW_SPACING * 2
private val ACCESSIBILITY_STRIP_WIDTH = BUBBLE_WIDTH - PLAY_BUTTON_SIZE - ROW_SPACING
private val STRIP_HEIGHT = 36.dp
private val HORIZONTAL_INSET = 2.dp
private val VERTICAL_INSET = 3.dp
private val BAR_WIDTH = 1.75.dp
private val MIN_BAR_HEIGHT = 2.5.dp
private val PLAYHEAD_WIDTH = 2.dp
private val PLAYHEAD_VERTICAL_INSET = 2.dp
private val DEGRADED_GAP = 6.dp
private val DEGRADED_ICON_SIZE = 18.dp
private val PLAY_ICON_SIZE = 20.dp
private val LOOP_ICON_SIZE = 18.dp
private const val DEACTIVATED_ALPHA = 0.45f
private const val SECONDARY_OUTGOING_ALPHA = 0.82f
private const val INACTIVE_BAR_ALPHA = 0.38f
private const val CONTROL_BACKDROP_ALPHA = 0.14f
private const val REST_BAR_ALPHA = 0.55f
private const val ACCESSIBILITY_FONT_SCALE_THRESHOLD = 1.35f
private const val REDUCE_MOTION_TICK_MS = 250L
private const val ACCESSIBLE_SEEK_STEPS = 9
private const val TITLE_MAX_LINES = 2
private const val HALF = 0.5f
private const val DOUBLE = 2f

@Composable
fun MeshSeqBubble(
    content: MeshSeqContent,
    target: MeshSeqPlaybackTarget,
    isFromSelf: Boolean,
    modifier: Modifier = Modifier,
) {
    when (content) {
        is MeshSeqContent.Sequence -> MeshSeqSequenceBubble(
            summary = content.summary,
            target = target,
            isFromSelf = isFromSelf,
            modifier = modifier,
        )

        MeshSeqContent.Unsupported -> MeshSeqDegradedRow(
            label = stringResource(R.string.chats_meshseq_unsupported),
            modifier = modifier,
        )

        MeshSeqContent.Damaged -> MeshSeqDegradedRow(
            label = stringResource(R.string.chats_meshseq_damaged),
            modifier = modifier,
        )
    }
}

@Composable
private fun MeshSeqDegradedRow(label: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DEGRADED_GAP),
    ) {
        Icon(
            painter = painterResource(AppIcons.GraphicEq),
            contentDescription = null,
            modifier = Modifier.size(DEGRADED_ICON_SIZE),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MeshSeqSequenceBubble(
    summary: MeshSeqSummary,
    target: MeshSeqPlaybackTarget,
    isFromSelf: Boolean,
    modifier: Modifier = Modifier,
) {
    val controller = LocalMeshSeqPlayback.current
    val playbackState = controller?.state?.collectAsStateWithLifecycle()?.value ?: MeshSeqPlaybackState()
    val isPlaying = playbackState.isPlaying(target)
    val isLooping = playbackState.isLooping(target, summary.loopByDefault)
    val playbackFailedCopy = stringResource(R.string.chats_meshseq_playback_failed)

    val contentColor = LocalContentColor.current
    val primaryForeground = if (isFromSelf) contentColor else MaterialTheme.colorScheme.onSurface
    val secondaryForeground = if (isFromSelf) {
        contentColor.copy(alpha = SECONDARY_OUTGOING_ALPHA)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val accentForeground = if (isFromSelf) contentColor else MaterialTheme.colorScheme.primary
    val controlBackdrop = accentForeground.copy(alpha = CONTROL_BACKDROP_ALPHA)

    val largeText = LocalDensity.current.fontScale >= ACCESSIBILITY_FONT_SCALE_THRESHOLD

    Column(
        modifier = modifier.width(BUBBLE_WIDTH),
        verticalArrangement = Arrangement.spacedBy(VERTICAL_SPACING),
    ) {
        if (largeText) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ROW_SPACING),
            ) {
                MeshSeqPlayButton(
                    isPlaying = isPlaying,
                    isPlayable = summary.isPlayable,
                    accentForeground = accentForeground,
                    backdrop = controlBackdrop,
                    onClick = {
                        controller?.togglePlay(
                            target = target,
                            canonicalText = summary.canonicalText,
                            defaultLoop = summary.loopByDefault,
                            errorMessage = playbackFailedCopy,
                        )
                    },
                )
                MeshSeqTimelineStrip(
                    waveformBars = summary.waveformBars,
                    stripWidth = ACCESSIBILITY_STRIP_WIDTH,
                    accessibilityValue = stringResource(
                        R.string.chats_meshseq_timeline_value,
                        summary.formattedDuration,
                        summary.bpm,
                    ),
                    isPlayable = summary.isPlayable,
                    isPlaying = isPlaying,
                    target = target,
                    controller = controller,
                    primaryForeground = accentForeground,
                    inactiveForeground = accentForeground.copy(alpha = INACTIVE_BAR_ALPHA),
                    onSeek = { fraction ->
                        handleSeek(
                            controller = controller,
                            isActivePlaying = isPlaying,
                            fraction = fraction,
                            target = target,
                            summary = summary,
                            playbackFailedCopy = playbackFailedCopy,
                        )
                    },
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ROW_SPACING),
            ) {
                MeshSeqLoopButton(
                    isLooping = isLooping,
                    isPlayable = summary.isPlayable,
                    accentForeground = accentForeground,
                    inactiveForeground = secondaryForeground,
                    backdrop = controlBackdrop,
                    onClick = {
                        controller?.toggleLoop(
                            target = target,
                            canonicalText = summary.canonicalText,
                            defaultLoop = summary.loopByDefault,
                        )
                    },
                )
                MeshSeqMetadataLine(summary = summary, color = secondaryForeground)
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ROW_SPACING),
            ) {
                MeshSeqPlayButton(
                    isPlaying = isPlaying,
                    isPlayable = summary.isPlayable,
                    accentForeground = accentForeground,
                    backdrop = controlBackdrop,
                    onClick = {
                        controller?.togglePlay(
                            target = target,
                            canonicalText = summary.canonicalText,
                            defaultLoop = summary.loopByDefault,
                            errorMessage = playbackFailedCopy,
                        )
                    },
                )
                MeshSeqTimelineStrip(
                    waveformBars = summary.waveformBars,
                    stripWidth = STANDARD_STRIP_WIDTH,
                    accessibilityValue = stringResource(
                        R.string.chats_meshseq_timeline_value,
                        summary.formattedDuration,
                        summary.bpm,
                    ),
                    isPlayable = summary.isPlayable,
                    isPlaying = isPlaying,
                    target = target,
                    controller = controller,
                    primaryForeground = accentForeground,
                    inactiveForeground = accentForeground.copy(alpha = INACTIVE_BAR_ALPHA),
                    onSeek = { fraction ->
                        handleSeek(
                            controller = controller,
                            isActivePlaying = isPlaying,
                            fraction = fraction,
                            target = target,
                            summary = summary,
                            playbackFailedCopy = playbackFailedCopy,
                        )
                    },
                )
                MeshSeqLoopButton(
                    isLooping = isLooping,
                    isPlayable = summary.isPlayable,
                    accentForeground = accentForeground,
                    inactiveForeground = secondaryForeground,
                    backdrop = controlBackdrop,
                    onClick = {
                        controller?.toggleLoop(
                            target = target,
                            canonicalText = summary.canonicalText,
                            defaultLoop = summary.loopByDefault,
                        )
                    },
                )
            }
            MeshSeqMetadataLine(summary = summary, color = secondaryForeground)
        }

        val titleMessage = summary.message?.takeIf { it.isNotEmpty() }
        if (titleMessage != null) {
            Text(
                text = titleMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = primaryForeground,
                maxLines = TITLE_MAX_LINES,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun handleSeek(
    controller: MeshSeqPlaybackController?,
    isActivePlaying: Boolean,
    fraction: Double,
    target: MeshSeqPlaybackTarget,
    summary: MeshSeqSummary,
    playbackFailedCopy: String,
) {
    if (!summary.isPlayable || controller == null) return
    if (isActivePlaying) {
        controller.seek(
            fraction = fraction,
            target = target,
            canonicalText = summary.canonicalText,
            defaultLoop = summary.loopByDefault,
            errorMessage = playbackFailedCopy,
        )
    } else {
        val state = controller.state.value
        controller.play(
            target = target,
            canonicalText = summary.canonicalText,
            loop = state.isLooping(target, summary.loopByDefault),
            initialFraction = fraction,
            errorMessage = playbackFailedCopy,
        )
    }
}

@Composable
private fun MeshSeqMetadataLine(summary: MeshSeqSummary, color: Color) {
    Text(
        text = stringResource(R.string.chats_meshseq_bubble_metadata, summary.formattedDuration, summary.bpm),
        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun MeshSeqPlayButton(
    isPlaying: Boolean,
    isPlayable: Boolean,
    accentForeground: Color,
    backdrop: Color,
    onClick: () -> Unit,
) {
    val label = stringResource(if (isPlaying) R.string.chats_meshseq_stop else R.string.chats_meshseq_play)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(PLAY_BUTTON_SIZE)
            .alpha(if (isPlayable) 1f else DEACTIVATED_ALPHA)
            .clip(CircleShape)
            .background(backdrop)
            .clickable(enabled = isPlayable, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = label
            },
    ) {
        Icon(
            painter = painterResource(if (isPlaying) AppIcons.StopCircle else AppIcons.PlayArrow),
            contentDescription = null,
            tint = accentForeground,
            modifier = Modifier.size(PLAY_ICON_SIZE),
        )
    }
}

@Composable
private fun MeshSeqLoopButton(
    isLooping: Boolean,
    isPlayable: Boolean,
    accentForeground: Color,
    inactiveForeground: Color,
    backdrop: Color,
    onClick: () -> Unit,
) {
    val label = stringResource(R.string.chats_meshseq_toggle_loop)
    val stateText = stringResource(if (isLooping) R.string.chats_meshseq_loop_on else R.string.chats_meshseq_loop_off)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(LOOP_BUTTON_SIZE)
            .alpha(if (isPlayable) 1f else DEACTIVATED_ALPHA)
            .clip(RoundedCornerShape(PILL_CORNER_RADIUS))
            .background(if (isLooping) backdrop else Color.Transparent)
            .clickable(enabled = isPlayable, role = Role.Switch, onClick = onClick)
            .semantics {
                contentDescription = label
                stateDescription = stateText
            },
    ) {
        Icon(
            painter = painterResource(AppIcons.Repeat),
            contentDescription = null,
            tint = if (isLooping) accentForeground else inactiveForeground,
            modifier = Modifier.size(LOOP_ICON_SIZE),
        )
    }
}

@Composable
fun MeshSeqTimelineStrip(
    waveformBars: List<Float>,
    stripWidth: Dp,
    accessibilityValue: String,
    isPlayable: Boolean,
    isPlaying: Boolean,
    target: MeshSeqPlaybackTarget,
    controller: MeshSeqPlaybackController?,
    primaryForeground: Color,
    inactiveForeground: Color,
    onSeek: (Double) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = LocalReduceMotion.current
    var liveFraction by remember(target) { mutableFloatStateOf(0f) }
    var dragFraction by remember(target) { mutableStateOf<Float?>(null) }

    LaunchedEffect(isPlaying, target, controller, reduceMotion) {
        if (!isPlaying || controller == null) {
            liveFraction = controller?.progressFraction(target) ?: 0f
            return@LaunchedEffect
        }
        while (true) {
            liveFraction = controller.progressFraction(target)
            if (reduceMotion) {
                delay(REDUCE_MOTION_TICK_MS)
            } else {
                withFrameNanos { }
            }
        }
    }

    val effectiveFraction = dragFraction ?: liveFraction
    val timelineLabel = stringResource(R.string.chats_meshseq_timeline_label)
    val currentOnSeek by rememberUpdatedState(onSeek)
    val density = LocalDensity.current
    val stripWidthPx = with(density) { maxOf(1f, stripWidth.toPx()) }

    Canvas(
        modifier = modifier
            .width(stripWidth)
            .height(STRIP_HEIGHT)
            .pointerInput(isPlayable, stripWidthPx) {
                if (!isPlayable) return@pointerInput
                detectTapGestures { offset ->
                    val fraction = (offset.x / stripWidthPx).toDouble().coerceIn(0.0, 1.0)
                    currentOnSeek(fraction)
                }
            }
            .pointerInput(isPlayable, stripWidthPx) {
                if (!isPlayable) return@pointerInput
                var latestX = 0f
                detectHorizontalDragGestures(
                    onDragStart = { start ->
                        latestX = start.x
                        dragFraction = (latestX / stripWidthPx).coerceIn(0f, 1f)
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        change.consume()
                        latestX = change.position.x
                        dragFraction = (latestX / stripWidthPx).coerceIn(0f, 1f)
                    },
                    onDragEnd = {
                        val finalFraction = (dragFraction ?: (latestX / stripWidthPx)).toDouble().coerceIn(0.0, 1.0)
                        dragFraction = null
                        currentOnSeek(finalFraction)
                    },
                    onDragCancel = {
                        dragFraction = null
                    },
                )
            }
            .semantics {
                contentDescription = timelineLabel
                stateDescription = accessibilityValue
                if (isPlayable) {
                    progressBarRangeInfo = ProgressBarRangeInfo(
                        current = effectiveFraction,
                        range = 0f..1f,
                        steps = ACCESSIBLE_SEEK_STEPS,
                    )
                    setProgress { targetValue ->
                        currentOnSeek(targetValue.coerceIn(0f, 1f).toDouble())
                        true
                    }
                }
            },
    ) {
        val horizontalInsetPx = HORIZONTAL_INSET.toPx()
        val verticalInsetPx = VERTICAL_INSET.toPx()
        val drawWidth = maxOf(1f, size.width - horizontalInsetPx * 2f)
        val drawHeight = maxOf(1f, size.height - verticalInsetPx * 2f)
        val isScrubbing = isPlayable && dragFraction != null
        val barWidthPx = minOf(BAR_WIDTH.toPx(), drawWidth)
        val minBarHeightPx = MIN_BAR_HEIGHT.toPx()

        if (waveformBars.isNotEmpty()) {
            drawTimelineBars(
                waveformBars = waveformBars,
                horizontalInsetPx = horizontalInsetPx,
                drawWidth = drawWidth,
                drawHeight = drawHeight,
                canvasHeight = size.height,
                barWidthPx = barWidthPx,
                minBarHeightPx = minBarHeightPx,
                showProgress = isPlayable && (isPlaying || isScrubbing) && effectiveFraction > 0f,
                effectiveFraction = effectiveFraction,
                primaryForeground = primaryForeground,
                inactiveForeground = inactiveForeground,
            )
        }

        if (isScrubbing) {
            drawTimelinePlayhead(
                horizontalInsetPx = horizontalInsetPx,
                drawWidth = drawWidth,
                canvasHeight = size.height,
                effectiveFraction = effectiveFraction,
                playheadWidthPx = PLAYHEAD_WIDTH.toPx(),
                playheadVerticalInsetPx = PLAYHEAD_VERTICAL_INSET.toPx(),
                color = primaryForeground,
            )
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawTimelineBars(
    waveformBars: List<Float>,
    horizontalInsetPx: Float,
    drawWidth: Float,
    drawHeight: Float,
    canvasHeight: Float,
    barWidthPx: Float,
    minBarHeightPx: Float,
    showProgress: Boolean,
    effectiveFraction: Float,
    primaryForeground: Color,
    inactiveForeground: Color,
) {
    val centerY = canvasHeight * HALF
    val step = if (waveformBars.size > 1) {
        maxOf(0f, drawWidth - barWidthPx) / (waveformBars.size - 1).toFloat()
    } else {
        0f
    }
    val activeThreshold = effectiveFraction * waveformBars.size.toFloat()

    waveformBars.forEachIndexed { index, amplitude ->
        val clamped = amplitude.coerceIn(0f, 1f)
        val barHeight = minBarHeightPx + clamped * maxOf(0f, drawHeight - minBarHeightPx)
        val x = if (waveformBars.size == 1) {
            horizontalInsetPx + maxOf(0f, drawWidth - barWidthPx) * HALF
        } else {
            horizontalInsetPx + index.toFloat() * step
        }
        val baseColor = if (showProgress && index.toFloat() < activeThreshold) {
            primaryForeground
        } else {
            inactiveForeground
        }
        val barColor = if (clamped > 0f) baseColor else baseColor.copy(alpha = baseColor.alpha * REST_BAR_ALPHA)
        drawRoundRect(
            color = barColor,
            topLeft = Offset(x, centerY - barHeight * HALF),
            size = Size(barWidthPx, barHeight),
            cornerRadius = CornerRadius(barWidthPx * HALF, barWidthPx * HALF),
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawTimelinePlayhead(
    horizontalInsetPx: Float,
    drawWidth: Float,
    canvasHeight: Float,
    effectiveFraction: Float,
    playheadWidthPx: Float,
    playheadVerticalInsetPx: Float,
    color: Color,
) {
    val playheadX = horizontalInsetPx + drawWidth * effectiveFraction
    val maxCursorX = maxOf(horizontalInsetPx, size.width - horizontalInsetPx - playheadWidthPx)
    val clampedX = minOf(maxOf(horizontalInsetPx, playheadX - playheadWidthPx * HALF), maxCursorX)
    drawRoundRect(
        color = color,
        topLeft = Offset(clampedX, playheadVerticalInsetPx),
        size = Size(playheadWidthPx, maxOf(1f, canvasHeight - playheadVerticalInsetPx * DOUBLE)),
        cornerRadius = CornerRadius(1f, 1f),
    )
}

fun MeshSeqContent.accessibilitySummary(resources: Resources): String = when (this) {
    is MeshSeqContent.Sequence -> summary.accessibilitySummary(resources)
    MeshSeqContent.Unsupported -> resources.getString(R.string.chats_meshseq_unsupported)
    MeshSeqContent.Damaged -> resources.getString(R.string.chats_meshseq_damaged)
}

fun MeshSeqSummary.accessibilitySummary(resources: Resources): String {
    val trimmedTitle = message?.trim()?.ifEmpty { null }
    return if (trimmedTitle != null) {
        resources.getString(R.string.chats_meshseq_voice_over_summary_titled, trimmedTitle, formattedDuration, bpm)
    } else {
        resources.getString(R.string.chats_meshseq_voice_over_summary, formattedDuration, bpm)
    }
}
