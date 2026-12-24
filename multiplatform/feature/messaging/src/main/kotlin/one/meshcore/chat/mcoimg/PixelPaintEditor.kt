package one.meshcore.chat.mcoimg

import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.core.resources.R
import one.meshcore.mcoimg.MCOImageContent
import one.meshcore.mcoimg.MCOImagePalette
import one.meshcore.theme.DialogSystemBarAppearance
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.AppHaptics
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.ConnectedToggleGroup
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.rememberAppHaptics
import kotlin.math.floor

private val MAXIMUM_CANVAS_DP = 480.dp
private val CONTENT_SPACING_DP = 24.dp
private val OUTER_PADDING_DP = 16.dp
private val SEND_END_PADDING_DP = 8.dp
internal const val PIXEL_PAINT_EDITOR_TAG = "pixelPaintEditor"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PixelPaintEditor(
    draft: PixelPaintDraft,
    transport: PixelPaintTransport,
    senderName: String,
    isReady: Boolean,
    showsGrid: Boolean,
    onShowsGridChange: (Boolean) -> Unit,
    onSend: () -> Unit,
    onDismiss: () -> Unit,
) {
    val state by draft.state.collectAsStateWithLifecycle()
    var confirmingDiscard by remember { mutableStateOf(false) }

    val handleCancel = {
        draft.endStroke()
        if (!state.isAdmitting) {
            if (state.isSubmitting || state.isBlank) {
                draft.remove()
                onDismiss()
            } else {
                confirmingDiscard = true
            }
        }
    }

    Dialog(
        onDismissRequest = handleCancel,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = !state.isAdmitting,
            dismissOnClickOutside = false,
        ),
    ) {
        DialogSystemBarAppearance()
        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .testTag(PIXEL_PAINT_EDITOR_TAG),
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                PixelPaintTopBar(
                    state = state,
                    transport = transport,
                    isReady = isReady,
                    showsGrid = showsGrid,
                    onShowsGridChange = onShowsGridChange,
                    onCancel = handleCancel,
                    onSend = {
                        draft.endStroke()
                        onSend()
                    },
                )
            },
        ) { innerPadding ->
            PixelPaintEditorBody(
                draft = draft,
                state = state,
                transport = transport,
                senderName = senderName,
                isReady = isReady,
                showsGrid = showsGrid,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(OUTER_PADDING_DP),
            )
        }
    }

    if (confirmingDiscard) {
        ConfirmAlertDialog(
            title = stringResource(R.string.chats_mcoimg_discard_title),
            message = null,
            confirmLabel = stringResource(R.string.chats_mcoimg_discard),
            dismissLabel = stringResource(R.string.localizable_common_cancel),
            confirmColor = MaterialTheme.colorScheme.error,
            onConfirm = {
                confirmingDiscard = false
                if (!draft.current().isAdmitting) {
                    draft.remove()
                    onDismiss()
                }
            },
            onDismiss = { confirmingDiscard = false },
        )
    }

    state.errorMessage?.let { message ->
        AcknowledgedAlertDialog(
            title = state.errorTitle.orEmpty().ifEmpty { stringResource(R.string.settings_alert_error_title) },
            message = message,
            confirmLabel = stringResource(R.string.localizable_common_ok),
            onDismiss = draft::clearError,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PixelPaintTopBar(
    state: PixelPaintDraftState,
    transport: PixelPaintTransport,
    isReady: Boolean,
    showsGrid: Boolean,
    onShowsGridChange: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onSend: () -> Unit,
) {
    val canSend = isReady && !state.isSubmitting && !state.isOverBudget(transport)
    val sendHint = sendAccessibilityHint(state = state, transport = transport, isReady = isReady)
    TopAppBar(
        title = { Text(stringResource(R.string.chats_mcoimg_title)) },
        navigationIcon = {
            IconButton(
                onClick = onCancel,
                enabled = !state.isAdmitting,
                modifier = Modifier.testTag("pixelPaintCancel"),
            ) {
                Icon(
                    painter = painterResource(AppIcons.Close),
                    contentDescription = stringResource(R.string.localizable_common_cancel),
                )
            }
        },
        actions = {
            IconToggleButton(
                checked = showsGrid,
                onCheckedChange = onShowsGridChange,
                modifier = Modifier.testTag("pixelPaintGrid"),
            ) {
                Icon(
                    painter = painterResource(if (showsGrid) AppIcons.GridOn else AppIcons.GridOff),
                    contentDescription = stringResource(R.string.chats_mcoimg_show_grid),
                )
            }
            Button(
                onClick = onSend,
                enabled = canSend,
                modifier = Modifier
                    .padding(end = SEND_END_PADDING_DP)
                    .testTag("pixelPaintSend")
                    .semantics {
                        if (sendHint.isNotEmpty()) stateDescription = sendHint
                    },
            ) {
                Text(stringResource(R.string.chats_mcoimg_send))
            }
        },
    )
}

@Composable
private fun PixelPaintEditorBody(
    draft: PixelPaintDraft,
    state: PixelPaintDraftState,
    transport: PixelPaintTransport,
    senderName: String,
    isReady: Boolean,
    showsGrid: Boolean,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        val isWide = maxWidth > maxHeight
        if (isWide) {
            Row(
                modifier = Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CONTENT_SPACING_DP, Alignment.CenterHorizontally),
            ) {
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    PixelPaintCanvas(
                        draft = draft,
                        state = state,
                        showsGrid = showsGrid,
                        modifier = Modifier.sizeIn(maxWidth = MAXIMUM_CANVAS_DP, maxHeight = MAXIMUM_CANVAS_DP),
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .widthIn(max = MAXIMUM_CANVAS_DP)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(CONTENT_SPACING_DP),
                ) {
                    PixelPaintStatusRow(
                        draft = draft,
                        state = state,
                        transport = transport,
                        senderName = senderName,
                        isReady = isReady,
                    )
                    PixelPaintControls(draft = draft, state = state)
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = MAXIMUM_CANVAS_DP)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(CONTENT_SPACING_DP),
            ) {
                PixelPaintCanvas(
                    draft = draft,
                    state = state,
                    showsGrid = showsGrid,
                    modifier = Modifier.sizeIn(maxWidth = MAXIMUM_CANVAS_DP, maxHeight = MAXIMUM_CANVAS_DP),
                )
                PixelPaintStatusRow(
                    draft = draft,
                    state = state,
                    transport = transport,
                    senderName = senderName,
                    isReady = isReady,
                )
                PixelPaintControls(draft = draft, state = state)
            }
        }
    }
}

@Composable
private fun sendAccessibilityHint(
    state: PixelPaintDraftState,
    transport: PixelPaintTransport,
    isReady: Boolean,
): String = when {
    state.isSubmitting -> stringResource(
        if (state.isAdmitting) R.string.chats_mcoimg_sending else R.string.chats_mcoimg_encoding,
    )

    !isReady -> stringResource(R.string.chats_input_requires_connection)
    state.isOverBudget(transport) -> stringResource(R.string.chats_mcoimg_too_large_inline)
    else -> ""
}

@Composable
internal fun rememberPixelPaintErrorMessages(): PixelPaintErrorMessages {
    val unableToSendTitle = stringResource(R.string.chats_alert_unable_to_send_title)
    val unableToSendMessage = stringResource(R.string.chats_alert_unable_to_send_message)
    val encodingFailedTitle = stringResource(R.string.chats_mcoimg_encoding_failed_title)
    val encodingFailed = stringResource(R.string.chats_mcoimg_encoding_failed)
    val tooLargeTitle = stringResource(R.string.chats_mcoimg_too_large_title)
    val tooLargeDirectTemplate = stringResource(R.string.chats_mcoimg_too_large)
    val tooLargeChannelTemplate = stringResource(R.string.chats_mcoimg_too_large_channel)
    return remember(
        unableToSendTitle,
        unableToSendMessage,
        encodingFailedTitle,
        encodingFailed,
        tooLargeTitle,
        tooLargeDirectTemplate,
        tooLargeChannelTemplate,
    ) {
        PixelPaintErrorMessages(
            unableToSendTitle = unableToSendTitle,
            unableToSendMessage = unableToSendMessage,
            encodingFailedTitle = encodingFailedTitle,
            encodingFailed = encodingFailed,
            tooLargeTitle = tooLargeTitle,
            tooLargeDirect = { bytes, limit ->
                one.meshcore.ui.formatTemplate(tooLargeDirectTemplate, listOf(bytes, limit))
            },
            tooLargeChannel = { bytes, limit ->
                one.meshcore.ui.formatTemplate(tooLargeChannelTemplate, listOf(bytes, limit))
            },
        )
    }
}

private const val GRID_OPACITY = 0.25f
private val GRID_STROKE_DP = 0.5.dp
private val CURSOR_STROKE_DP = 2.dp
private val CANVAS_CORNER_RADIUS_DP = 8.dp
private const val CENTER_DIVISOR = 2
internal const val PIXEL_PAINT_CANVAS_TAG = "pixelPaintCanvas"

@Composable
internal fun PixelPaintCanvas(
    draft: PixelPaintDraft,
    state: PixelPaintDraftState,
    showsGrid: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val touchExplorationActive = remember(context) {
        val manager = context.getSystemService(AccessibilityManager::class.java)
        manager?.isTouchExplorationEnabled == true
    }
    var canvasWidthPx by remember { mutableIntStateOf(0) }
    var cursorColumn by remember { mutableIntStateOf(PixelPaintDraft.SIDE / CENTER_DIVISOR) }
    var cursorRow by remember { mutableIntStateOf(PixelPaintDraft.SIDE / CENTER_DIVISOR) }
    val haptics = LocalHapticFeedback.current
    var lastPaintedRevision by remember { mutableIntStateOf(state.paintedCellRevision) }
    LaunchedEffect(state.paintedCellRevision) {
        if (state.paintedCellRevision > lastPaintedRevision) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
        lastPaintedRevision = state.paintedCellRevision
    }

    val canvasDescription = stringResource(R.string.chats_mcoimg_canvas)
    val cursorColorRes = PixelPaintDraft.colorNameRes(
        state.pixels[cursorRow * PixelPaintDraft.SIDE + cursorColumn],
    )
    val cursorColorName = if (cursorColorRes != null) stringResource(cursorColorRes) else ""
    val cursorPosition = stringResource(
        R.string.chats_mcoimg_cursor_position,
        cursorColumn + 1,
        cursorRow + 1,
        cursorColorName,
    )
    val paintActionLabel = stringResource(R.string.chats_mcoimg_canvas_hint)
    val moveUpLabel = stringResource(R.string.chats_mcoimg_move_up)
    val moveDownLabel = stringResource(R.string.chats_mcoimg_move_down)
    val moveLeftLabel = stringResource(R.string.chats_mcoimg_move_left)
    val moveRightLabel = stringResource(R.string.chats_mcoimg_move_right)
    val gridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = GRID_OPACITY)
    val cursorColor = MaterialTheme.colorScheme.primary
    val cachedBitmap = remember(state.image) { buildRasterImageBitmap(state.image) }

    val paintCell = remember(draft) {
        { x: Int, y: Int, filledInGesture: Boolean ->
            val currentTool = draft.current().tool
            if (currentTool == PixelPaintTool.FILL) {
                if (!filledInGesture) draft.fill(x, y)
                true
            } else {
                draft.paint(x, y)
                false
            }
        }
    }

    Canvas(
        modifier = modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(CANVAS_CORNER_RADIUS_DP))
            .testTag(PIXEL_PAINT_CANVAS_TAG)
            .onSizeChanged { canvasWidthPx = it.width }
            .pointerInput(draft, state.isSubmitting) {
                if (state.isSubmitting) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val width = canvasWidthPx
                    if (width <= 0) return@awaitEachGesture
                    var filled = paintCell(
                        cellCoordinate(down.position.x, width),
                        cellCoordinate(down.position.y, width),
                        false,
                    )
                    var pointerId = down.id
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId }
                            ?: event.changes.firstOrNull()
                        if (change == null || !change.pressed) {
                            draft.endStroke()
                            break
                        }
                        pointerId = change.id
                        change.consume()
                        filled = paintCell(
                            cellCoordinate(change.position.x, width),
                            cellCoordinate(change.position.y, width),
                            filled,
                        )
                    }
                }
            }
            .semantics {
                contentDescription = canvasDescription
                stateDescription = cursorPosition
                role = Role.Button
                onClick(label = paintActionLabel) {
                    if (draft.current().isSubmitting) return@onClick false
                    draft.endStroke()
                    paintCell(cursorColumn, cursorRow, false)
                    draft.endStroke()
                    true
                }
                customActions = listOf(
                    CustomAccessibilityAction(moveUpLabel) {
                        cursorRow = (cursorRow - 1).coerceIn(0, PixelPaintDraft.SIDE - 1)
                        true
                    },
                    CustomAccessibilityAction(moveDownLabel) {
                        cursorRow = (cursorRow + 1).coerceIn(0, PixelPaintDraft.SIDE - 1)
                        true
                    },
                    CustomAccessibilityAction(moveLeftLabel) {
                        cursorColumn = (cursorColumn - 1).coerceIn(0, PixelPaintDraft.SIDE - 1)
                        true
                    },
                    CustomAccessibilityAction(moveRightLabel) {
                        cursorColumn = (cursorColumn + 1).coerceIn(0, PixelPaintDraft.SIDE - 1)
                        true
                    },
                )
            },
    ) {
        val cellPx = size.width / PixelPaintDraft.SIDE.toFloat()
        cachedBitmap?.let { bitmap ->
            scale(scaleX = cellPx, scaleY = cellPx, pivot = Offset.Zero) {
                drawRasterBitmap(bitmap, Offset.Zero, PixelPaintDraft.SIDE, PixelPaintDraft.SIDE)
            }
        }
        if (showsGrid) {
            drawCanvasGrid(cellPx = cellPx, color = gridColor)
        }
        if (touchExplorationActive) {
            drawRect(
                color = cursorColor,
                topLeft = Offset(x = cursorColumn * cellPx, y = cursorRow * cellPx),
                size = Size(width = cellPx, height = cellPx),
                style = Stroke(width = CURSOR_STROKE_DP.toPx()),
            )
        }
    }
}

private fun cellCoordinate(positionPx: Float, canvasWidthPx: Int): Int =
    floor(positionPx / canvasWidthPx.toDouble() * PixelPaintDraft.SIDE.toDouble()).toInt()

private fun DrawScope.drawCanvasGrid(cellPx: Float, color: androidx.compose.ui.graphics.Color) {
    val strokePx = GRID_STROKE_DP.toPx()
    for (line in 0..PixelPaintDraft.SIDE) {
        val offset = line * cellPx
        drawLine(
            color = color,
            start = Offset(x = offset, y = 0f),
            end = Offset(x = offset, y = size.height),
            strokeWidth = strokePx,
        )
        drawLine(
            color = color,
            start = Offset(x = 0f, y = offset),
            end = Offset(x = size.width, y = offset),
            strokeWidth = strokePx,
        )
    }
}

private val SECTION_SPACING_DP = 16.dp
private val HISTORY_GAP_DP = 8.dp
private val SWATCH_GRID_GAP_DP = 12.dp
private val SWATCH_RING_PADDING_DP = 3.dp
private val SWATCH_FILL_INSET_DP = 6.dp
private val SWATCH_BORDER_WIDTH_DP = 1.dp
private val SWATCH_TOUCH_TARGET_DP = 48.dp
private val TOOL_ICON_SIZE_DP = 18.dp
private val CLEAR_ICON_SIZE_DP = 18.dp
private val CLEAR_LABEL_GAP_DP = 6.dp
private const val PALETTE_COLUMNS = 4

@Composable
internal fun PixelPaintControls(draft: PixelPaintDraft, state: PixelPaintDraftState, modifier: Modifier = Modifier) {
    val haptics = rememberAppHaptics()
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(SECTION_SPACING_DP),
    ) {
        ToolSegmentedBar(
            selected = state.tool,
            enabled = !state.isSubmitting,
            onSelect = { tool ->
                if (tool != state.tool) haptics.selection()
                draft.selectTool(tool)
            },
        )
        HistoryRow(
            draft = draft,
            state = state,
        )
        ColorPaletteGrid(
            selectedColor = state.selectedColor,
            enabled = !state.isSubmitting,
            haptics = haptics,
            onSelectColor = draft::selectColor,
        )
    }
}

@Composable
private fun ToolSegmentedBar(selected: PixelPaintTool, enabled: Boolean, onSelect: (PixelPaintTool) -> Unit) {
    ConnectedToggleGroup(
        items = PixelPaintTool.entries,
        selected = selected,
        onSelect = onSelect,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        label = { stringResource(it.labelRes) },
        icon = { tool ->
            Icon(
                painter = painterResource(tool.icon),
                contentDescription = null,
                modifier = Modifier.size(TOOL_ICON_SIZE_DP),
            )
        },
    )
}

@Composable
private fun HistoryRow(draft: PixelPaintDraft, state: PixelPaintDraftState) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(HISTORY_GAP_DP),
    ) {
        FilledTonalIconButton(
            onClick = { draft.undo() },
            enabled = !state.isSubmitting && state.canUndo,
            modifier = Modifier.testTag("pixelPaintUndo"),
        ) {
            Icon(
                painter = painterResource(AppIcons.Undo),
                contentDescription = stringResource(R.string.chats_mcoimg_undo),
            )
        }
        FilledTonalIconButton(
            onClick = { draft.redo() },
            enabled = !state.isSubmitting && state.canRedo,
            modifier = Modifier.testTag("pixelPaintRedo"),
        ) {
            Icon(
                painter = painterResource(AppIcons.Redo),
                contentDescription = stringResource(R.string.chats_mcoimg_redo),
            )
        }
        Spacer(Modifier.weight(1f))
        OutlinedButton(
            onClick = { draft.clear() },
            enabled = !state.isSubmitting && !state.isBlank,
            modifier = Modifier.testTag("pixelPaintClear"),
        ) {
            Icon(
                painter = painterResource(AppIcons.Delete),
                contentDescription = null,
                modifier = Modifier.size(CLEAR_ICON_SIZE_DP),
            )
            Text(
                text = stringResource(R.string.chats_mcoimg_clear),
                modifier = Modifier.padding(start = CLEAR_LABEL_GAP_DP),
            )
        }
    }
}

@Composable
private fun ColorPaletteGrid(selectedColor: Int, enabled: Boolean, haptics: AppHaptics, onSelectColor: (Int) -> Unit) {
    val count = MCOImagePalette.count(profile = PixelPaintDraft.PROFILE)
    val rows = (0 until count).chunked(PALETTE_COLUMNS)
    Column(verticalArrangement = Arrangement.spacedBy(SWATCH_GRID_GAP_DP)) {
        for (rowIndexes in rows) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                for (index in rowIndexes) {
                    val isSelected = index == selectedColor
                    val colorNameRes = PixelPaintDraft.colorNameRes(index)
                    val colorName = if (colorNameRes != null) stringResource(colorNameRes) else ""
                    PaletteSwatch(
                        colorIndex = index,
                        isSelected = isSelected,
                        enabled = enabled,
                        label = colorName,
                        onClick = {
                            if (index != selectedColor) haptics.selection()
                            onSelectColor(index)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun PaletteSwatch(colorIndex: Int, isSelected: Boolean, enabled: Boolean, label: String, onClick: () -> Unit) {
    val ringColor = MaterialTheme.colorScheme.onSurface
    val separatorColor = MaterialTheme.colorScheme.surface
    val borderColor = MaterialTheme.colorScheme.outline
    val fill = mcoPaletteColor(colorIndex, profile = PixelPaintDraft.PROFILE)
    Box(
        modifier = Modifier
            .size(SWATCH_TOUCH_TARGET_DP)
            .clip(CircleShape)
            .testTag("pixelColor$colorIndex")
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .semantics {
                contentDescription = label
                role = Role.RadioButton
                selected = isSelected
            },
        contentAlignment = Alignment.Center,
    ) {
        if (isSelected) {
            Box(
                modifier = Modifier
                    .size(SWATCH_TOUCH_TARGET_DP)
                    .clip(CircleShape)
                    .background(ringColor),
            )
            Box(
                modifier = Modifier
                    .size(SWATCH_TOUCH_TARGET_DP)
                    .padding(SWATCH_RING_PADDING_DP)
                    .clip(CircleShape)
                    .background(separatorColor),
            )
        }
        Box(
            modifier = Modifier
                .size(SWATCH_TOUCH_TARGET_DP)
                .padding(SWATCH_FILL_INSET_DP)
                .clip(CircleShape)
                .background(fill)
                .border(SWATCH_BORDER_WIDTH_DP, borderColor, CircleShape),
        )
    }
}

private val PREVIEW_SIZE_DP = 44.dp
private val PREVIEW_BORDER_DP = 1.dp
private val ROW_SPACING_DP = 12.dp
private val STATUS_BAR_SPACING_DP = 4.dp
private val CAPTION_SPACING_DP = 8.dp
private const val PROGRESS_STROKE_ALPHA = 0.2f

@Composable
internal fun PixelPaintStatusRow(
    draft: PixelPaintDraft,
    state: PixelPaintDraftState,
    transport: PixelPaintTransport,
    senderName: String,
    isReady: Boolean,
    modifier: Modifier = Modifier,
) {
    val overBudget = state.isOverBudget(transport)
    var wasOverBudget by remember { mutableStateOf(false) }
    val haptics: AppHaptics = rememberAppHaptics()
    LaunchedEffect(overBudget) {
        if (overBudget && !wasOverBudget) {
            haptics.warning()
        }
        wasOverBudget = overBudget
    }
    LaunchedEffect(state.pixels, transport, senderName) {
        draft.measure(transport = transport, senderName = senderName)
    }

    val previewLabel = stringResource(R.string.chats_mcoimg_image)
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ROW_SPACING_DP),
    ) {
        MCOImageRenderer(
            content = MCOImageContent.Raster(state.image),
            modifier = Modifier
                .size(PREVIEW_SIZE_DP)
                .border(PREVIEW_BORDER_DP, MaterialTheme.colorScheme.outlineVariant)
                .semantics { contentDescription = previewLabel },
        )
        PixelPaintStatusDetail(
            state = state,
            limit = transport.byteLimit,
            isReady = isReady,
            overBudget = overBudget,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun PixelPaintStatusDetail(
    state: PixelPaintDraftState,
    limit: Int,
    isReady: Boolean,
    overBudget: Boolean,
    modifier: Modifier = Modifier,
) {
    when {
        state.isAdmitting -> {
            Column(
                modifier = modifier,
                verticalArrangement = Arrangement.spacedBy(STATUS_BAR_SPACING_DP),
            ) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    text = stringResource(R.string.chats_mcoimg_sending),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        !isReady -> {
            Text(
                text = stringResource(R.string.chats_input_requires_connection),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = modifier,
            )
        }

        state.encodedByteCount != null -> {
            PixelPaintBudgetBar(
                bytes = state.encodedByteCount,
                limit = limit,
                overBudget = overBudget,
                modifier = modifier,
            )
        }

        else -> {
            Spacer(modifier = modifier)
        }
    }
}

@Composable
private fun PixelPaintBudgetBar(bytes: Int, limit: Int, overBudget: Boolean, modifier: Modifier = Modifier) {
    val budgetLabel = stringResource(R.string.chats_mcoimg_budget, bytes, limit)
    val overLimitLabel = if (overBudget) stringResource(R.string.chats_mcoimg_too_large_inline) else ""
    val progress = if (limit > 0) (bytes.coerceIn(0, limit).toFloat() / limit.toFloat()) else 0f
    val accent = if (overBudget) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val textColor = if (overBudget) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = modifier.semantics(mergeDescendants = true) {
            contentDescription = budgetLabel
            if (overLimitLabel.isNotEmpty()) {
                stateDescription = overLimitLabel
            }
        },
        verticalArrangement = Arrangement.spacedBy(STATUS_BAR_SPACING_DP),
    ) {
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth(),
            color = accent,
            trackColor = accent.copy(alpha = PROGRESS_STROKE_ALPHA),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(CAPTION_SPACING_DP)) {
            Text(
                text = "$bytes/$limit",
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = textColor,
            )
            if (overBudget) {
                Text(
                    text = overLimitLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}
