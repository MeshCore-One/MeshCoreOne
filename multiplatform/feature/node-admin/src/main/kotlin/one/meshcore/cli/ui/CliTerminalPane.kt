package one.meshcore.cli.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import one.meshcore.chat.ui.navigationInsetOutsideIme
import one.meshcore.chat.ui.platformImeNestedScroll
import one.meshcore.core.resources.R
import one.meshcore.remotenode.CLIOutputLine
import one.meshcore.remotenode.CLIOutputType
import one.meshcore.settings.ui.gatedContentColor
import one.meshcore.ui.ScopedSecureWindowEffect
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.plainText
import one.meshcore.ui.plainTextClipEntry

internal fun cliTerminalLastIndex(outputCount: Int, hasSuggestions: Boolean): Int {
    val promptIndex = outputCount
    return if (hasSuggestions) promptIndex + 1 else promptIndex
}

private fun cliTerminalShouldRequestFocus(
    previousWaiting: Boolean?,
    isWaiting: Boolean,
    autoFocusOnMount: Boolean,
): Boolean = !isWaiting && (previousWaiting == true || (previousWaiting == null && autoFocusOnMount))

data class CliTerminalActions(
    val onSubmit: () -> Unit,
    val onTab: () -> Unit,
    val onHistoryUp: () -> Unit,
    val onHistoryDown: () -> Unit,
    val onAcceptGhost: () -> Unit,
    val onUpdateGhostText: (cursorAtEnd: Boolean) -> Unit,
    val onSetInput: (String) -> Unit,
    val onCancel: () -> Unit,
    val onClear: () -> Unit,
    val onCopyBlock: (CLIOutputLine) -> String,
    val onApplySuggestion: (Int) -> Unit,
    val onSessions: () -> Unit = {},
    val onPreviewKey: (KeyEvent) -> Boolean = { false },
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CliTerminalPane(
    outputLines: List<CLIOutputLine>,
    promptText: String,
    ghostText: String,
    tabSuggestions: List<String>?,
    tabSelectionIndex: Int?,
    isWaitingForResponse: Boolean,
    input: TextFieldValue,
    onInputChange: (TextFieldValue) -> Unit,
    actions: CliTerminalActions,
    modifier: Modifier = Modifier,
    showSessionsButton: Boolean = true,
    autoFocusOnMount: Boolean = true,
) {
    ScopedSecureWindowEffect()
    val clipboard = LocalClipboard.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val latestInput = rememberUpdatedState(input)
    val hasSuggestions = tabSuggestions != null
    val lastIndex = cliTerminalLastIndex(outputLines.size, hasSuggestions)
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = lastIndex)
    val focusRequester = remember { FocusRequester() }
    var captureFocused by remember { mutableStateOf(false) }
    var previousWaiting by remember { mutableStateOf<Boolean?>(null) }
    val atBottom by remember {
        derivedStateOf { listState.cliOutputIsAtBottom() }
    }
    val showJumpToBottom by remember(listState) {
        derivedStateOf { listState.canScrollForward }
    }
    val latestLastIndex by rememberUpdatedState(lastIndex)
    LaunchedEffect(outputLines.size, hasSuggestions, atBottom) {
        if (atBottom) listState.scrollToItem(lastIndex)
    }
    LaunchedEffect(listState) {
        var wasAtBottom = true
        var previousViewportHeight = 0
        snapshotFlow {
            val info = listState.layoutInfo
            info.viewportSize.height to listState.cliOutputIsAtBottom()
        }
            .distinctUntilChanged()
            .collect { (viewportHeight, nowAtBottom) ->
                val shrunk = previousViewportHeight > 0 && viewportHeight < previousViewportHeight
                if (shrunk && wasAtBottom && !nowAtBottom) {
                    listState.scrollToItem(latestLastIndex)
                    wasAtBottom = true
                } else {
                    wasAtBottom = nowAtBottom
                }
                previousViewportHeight = viewportHeight
            }
    }
    LaunchedEffect(isWaitingForResponse) {
        val requestFocus = cliTerminalShouldRequestFocus(previousWaiting, isWaitingForResponse, autoFocusOnMount)
        previousWaiting = isWaitingForResponse
        if (requestFocus) focusRequester.requestFocus()
    }

    val requestCapture: () -> Unit = {
        if (!isWaitingForResponse) focusRequester.requestFocus()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
            .padding(TERMINAL_PADDING)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = requestCapture,
            ),
    ) {
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().platformImeNestedScroll(),
                verticalArrangement = Arrangement.spacedBy(CLI_TERMINAL_LINE_SPACING),
            ) {
                items(outputLines, key = { it.id }, contentType = { CONTENT_TYPE_CLI_OUTPUT }) { line ->
                    CliOutputRow(
                        line = line,
                        onClick = requestCapture,
                        onCopy = {
                            val text = actions.onCopyBlock(line)
                            scope.launch {
                                clipboard.setClipEntry(plainTextClipEntry(text, isSensitive = true))
                            }
                        },
                    )
                }
                item(key = PROMPT_ITEM_KEY, contentType = CONTENT_TYPE_CLI_PROMPT) {
                    CliInlinePrompt(
                        promptText = promptText,
                        input = input,
                        ghostText = ghostText,
                        isWaiting = isWaitingForResponse,
                        showCaret = captureFocused && !isWaitingForResponse,
                    )
                }
                if (tabSuggestions != null) {
                    item(key = SUGGESTIONS_ITEM_KEY, contentType = CONTENT_TYPE_CLI_SUGGESTIONS) {
                        CliTabSuggestionStrip(
                            suggestions = tabSuggestions,
                            selectedIndex = tabSelectionIndex,
                            onSelect = actions.onApplySuggestion,
                        )
                    }
                }
            }
            if (showJumpToBottom) {
                CliJumpToBottomButton(
                    onClick = { scope.launch { listState.scrollToItem(lastIndex) } },
                    modifier = Modifier.align(Alignment.BottomEnd),
                )
            }
            CliCaptureField(
                input = input,
                enabled = !isWaitingForResponse,
                focusRequester = focusRequester,
                onInputChange = onInputChange,
                onFocusChange = { captureFocused = it },
                onSubmit = actions.onSubmit,
                onPreviewKey = { event ->
                    if (actions.onPreviewKey(event)) {
                        true
                    } else {
                        handleCliCaptureKey(
                            event = event,
                            ghostText = ghostText,
                            actions = actions,
                        )
                    }
                },
                modifier = Modifier.align(Alignment.TopStart),
            )
        }
        CliInputAccessory(
            isWaiting = isWaitingForResponse,
            onTab = actions.onTab,
            onHistoryUp = actions.onHistoryUp,
            onHistoryDown = actions.onHistoryDown,
            onMoveLeft = {
                val pos = input.selection.start
                if (pos > 0) {
                    onInputChange(input.copy(selection = TextRange(pos - 1)))
                    actions.onUpdateGhostText(false)
                }
            },
            onMoveRight = {
                val pos = input.selection.start
                if (ghostText.isNotEmpty() && pos >= input.text.length) {
                    actions.onAcceptGhost()
                } else if (pos < input.text.length) {
                    val next = pos + 1
                    onInputChange(input.copy(selection = TextRange(next)))
                    actions.onUpdateGhostText(next == input.text.length)
                }
            },
            onPaste = {
                scope.launch {
                    val pasted = clipboard.getClipEntry()?.plainText()
                    if (pasted.isNullOrEmpty()) return@launch
                    val current = latestInput.value
                    val pos = current.selection.start.coerceIn(0, current.text.length)
                    val merged = current.text.substring(0, pos) + pasted + current.text.substring(pos)
                    val cursor = pos + pasted.length
                    onInputChange(TextFieldValue(merged, TextRange(cursor)))
                    actions.onSetInput(merged)
                    actions.onUpdateGhostText(cursor == merged.length)
                }
            },
            onCancel = actions.onCancel,
            onDismiss = { keyboard?.hide() },
            onClear = actions.onClear,
            showSessionsButton = showSessionsButton,
            onSessions = actions.onSessions,
        )
    }
}

internal fun cliTerminalNavigationInset(imeBottom: Int, navigationBottom: Int): Int =
    navigationInsetOutsideIme(imeBottom, navigationBottom)

private const val PROMPT_ITEM_KEY = "prompt"
private const val SUGGESTIONS_ITEM_KEY = "suggestions"
private const val CONTENT_TYPE_CLI_OUTPUT = "cli-output"
private const val CONTENT_TYPE_CLI_PROMPT = "cli-prompt"
private const val CONTENT_TYPE_CLI_SUGGESTIONS = "cli-suggestions"
private val TERMINAL_PADDING = 12.dp

@Composable
internal fun CliCaptureField(
    input: TextFieldValue,
    enabled: Boolean,
    focusRequester: FocusRequester,
    onInputChange: (TextFieldValue) -> Unit,
    onFocusChange: (Boolean) -> Unit,
    onSubmit: () -> Unit,
    onPreviewKey: (KeyEvent) -> Boolean,
    modifier: Modifier = Modifier,
) {
    val cliInputLabel = stringResource(R.string.remotenodes_remote_nodes_settings_tab_cli)
    val inputStyle = LocalTextStyle.current.copy(
        fontFamily = FontFamily.Monospace,
        color = Color.Transparent,
        fontSize = CAPTURE_FONT_SIZE,
    )
    val textFieldState = rememberTextFieldState(
        initialText = input.text,
        initialSelection = input.selection,
    )
    val latestOnInputChange by rememberUpdatedState(onInputChange)
    var lastSynced by remember { mutableStateOf(input) }
    LaunchedEffect(input) {
        if (input.text != lastSynced.text || input.selection != lastSynced.selection) {
            lastSynced = input
            textFieldState.edit {
                replace(0, length, input.text)
                selection = TextRange(
                    input.selection.start.coerceIn(0, length),
                    input.selection.end.coerceIn(0, length),
                )
            }
        }
    }
    LaunchedEffect(textFieldState) {
        snapshotFlow { textFieldState.text.toString() to textFieldState.selection }
            .distinctUntilChanged()
            .collect { (text, selection) ->
                if (text != lastSynced.text || selection != lastSynced.selection) {
                    val next = TextFieldValue(text, selection)
                    lastSynced = next
                    latestOnInputChange(next)
                }
            }
    }
    BasicTextField(
        state = textFieldState,
        lineLimits = TextFieldLineLimits.SingleLine,
        enabled = enabled,
        textStyle = inputStyle,
        cursorBrush = SolidColor(Color.Transparent),
        onKeyboardAction = { onSubmit() },
        keyboardOptions = CLI_CAPTURE_KEYBOARD,
        modifier = modifier
            .size(CAPTURE_FIELD_SIZE)
            .alpha(CAPTURE_FIELD_ALPHA)
            .focusRequester(focusRequester)
            .onFocusChanged { onFocusChange(it.isFocused) }
            .onPreviewKeyEvent(onPreviewKey)
            .semantics { contentDescription = cliInputLabel },
    )
}

internal fun handleCliCaptureKey(event: KeyEvent, ghostText: String, actions: CliTerminalActions): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    return when (event.key) {
        Key.Enter, Key.NumPadEnter -> {
            actions.onSubmit()
            true
        }
        Key.Tab -> {
            actions.onTab()
            true
        }
        Key.DirectionUp -> {
            actions.onHistoryUp()
            true
        }
        Key.DirectionDown -> {
            actions.onHistoryDown()
            true
        }
        Key.DirectionRight -> {
            if (ghostText.isNotEmpty()) {
                actions.onAcceptGhost()
                true
            } else {
                false
            }
        }
        else -> false
    }
}

private val CAPTURE_FIELD_SIZE = 1.dp
private const val CAPTURE_FIELD_ALPHA = 0.01f
private val CAPTURE_FONT_SIZE = 1.sp

private val CLI_CAPTURE_KEYBOARD = KeyboardOptions(
    capitalization = KeyboardCapitalization.None,
    autoCorrectEnabled = false,
    keyboardType = KeyboardType.Ascii,
    imeAction = ImeAction.Send,
)

fun rewrittenCliField(currentInput: String, fieldText: String): TextFieldValue? = if (currentInput == fieldText) {
    null
} else {
    TextFieldValue(currentInput, TextRange(currentInput.length))
}

fun cliCursorAtEnd(collapsed: Boolean, cursor: Int, length: Int): Boolean = collapsed && cursor == length

internal fun LazyListState.cliOutputIsAtBottom(): Boolean {
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull()
    return last == null || last.index >= info.totalItemsCount - 1
}

@Composable
internal fun CliJumpToBottomButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    AppIconButton(
        icon = AppIcons.KeyboardArrowDown,
        contentDescription = stringResource(R.string.tools_cli_jump_to_bottom),
        onClick = onClick,
        modifier = modifier,
        tint = MaterialTheme.colorScheme.primary,
    )
}

internal fun CLIOutputType.cliTint(command: Color, response: Color, success: Color, error: Color): Color = when (this) {
    CLIOutputType.COMMAND -> command
    CLIOutputType.RESPONSE -> response
    CLIOutputType.ERROR -> error
    CLIOutputType.SUCCESS -> success
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CliTabSuggestionChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(
                text = text,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
            )
        },
        modifier = modifier.semantics { this.selected = selected },
    )
}

internal fun cliTabSuggestionIsSelected(index: Int, selectedIndex: Int?): Boolean =
    selectedIndex != null && index == selectedIndex

internal const val CLI_CANCEL_REVEAL_MS = 150L

internal fun cliCancelArmed(isWaiting: Boolean, elapsedMs: Long, revealDelayMs: Long = CLI_CANCEL_REVEAL_MS): Boolean =
    isWaiting && elapsedMs >= revealDelayMs

internal const val CLI_SESSIONS_DIVIDER_HEIGHT_DP = 20

@Composable
fun CliInputAccessory(
    isWaiting: Boolean,
    onTab: () -> Unit,
    onHistoryUp: () -> Unit,
    onHistoryDown: () -> Unit,
    onMoveLeft: () -> Unit,
    onMoveRight: () -> Unit,
    onPaste: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    showSessionsButton: Boolean = true,
    onSessions: () -> Unit = {},
) {
    var cancelElapsedMs by remember { mutableStateOf(0L) }
    LaunchedEffect(isWaiting) {
        if (!isWaiting) {
            cancelElapsedMs = 0L
            return@LaunchedEffect
        }
        cancelElapsedMs = 0L
        delay(CLI_CANCEL_REVEAL_MS)
        cancelElapsedMs = CLI_CANCEL_REVEAL_MS
    }
    val cancelArmed = cliCancelArmed(isWaiting = isWaiting, elapsedMs = cancelElapsedMs)
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AccessoryButton(
                AppIcons.KeyboardTab,
                stringResource(R.string.tools_cli_tab_complete),
                onClick = onTab,
            )
            AccessoryButton(
                AppIcons.KeyboardArrowUp,
                stringResource(R.string.tools_cli_history_up),
                onClick = onHistoryUp,
            )
            AccessoryButton(
                AppIcons.KeyboardArrowDown,
                stringResource(R.string.tools_cli_history_down),
                onClick = onHistoryDown,
            )
            AccessoryButton(
                AppIcons.KeyboardArrowLeft,
                stringResource(R.string.tools_cli_cursor_left),
                onClick = onMoveLeft,
            )
            AccessoryButton(
                AppIcons.KeyboardArrowRight,
                stringResource(R.string.tools_cli_cursor_right),
                onClick = onMoveRight,
            )
            AccessoryButton(AppIcons.ContentPaste, stringResource(R.string.tools_cli_paste), onClick = onPaste)
            if (showSessionsButton) {
                VerticalDivider(modifier = Modifier.height(CLI_SESSIONS_DIVIDER_HEIGHT_DP.dp))
                AccessoryButton(AppIcons.Layers, stringResource(R.string.tools_cli_sessions), onClick = onSessions)
            }
            val cancelTint = if (cancelArmed) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
            AccessoryButton(
                icon = AppIcons.StopCircle,
                contentDescription = stringResource(R.string.tools_cli_cancel_operation),
                enabled = cancelArmed,
                tint = gatedContentColor(cancelArmed, cancelTint),
                onClick = onCancel,
            )
        }
        AccessoryButton(AppIcons.Clear, stringResource(R.string.android_tools_cli_clear), onClick = onClear)
        AccessoryButton(AppIcons.KeyboardHide, stringResource(R.string.tools_cli_dismiss), onClick = onDismiss)
    }
}

@Composable
private fun AccessoryButton(
    @DrawableRes icon: Int,
    contentDescription: String,
    enabled: Boolean = true,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClick: () -> Unit,
) {
    AppIconButton(
        icon = icon,
        contentDescription = contentDescription,
        onClick = onClick,
        enabled = enabled,
        tint = tint,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CliOutputRow(line: CLIOutputLine, onClick: () -> Unit, onCopy: () -> Unit) {
    Text(
        text = line.text,
        color = line.type.cliTint(
            command = MaterialTheme.colorScheme.onSurfaceVariant,
            response = MaterialTheme.colorScheme.onSurface,
            success = MaterialTheme.colorScheme.primary,
            error = MaterialTheme.colorScheme.error,
        ),
        style = MaterialTheme.typography.bodySmall,
        fontFamily = FontFamily.Monospace,
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
                onLongClick = onCopy,
            ),
    )
}

@Composable
internal fun CliInlinePrompt(
    promptText: String,
    input: TextFieldValue,
    ghostText: String,
    isWaiting: Boolean,
    showCaret: Boolean,
) {
    val promptLabel = stringResource(R.string.tools_cli_command_prompt)
    val inputLabel = stringResource(R.string.tools_cli_command_input)
    val cursor = input.selection.start.coerceIn(0, input.text.length)
    val before = input.text.substring(0, cursor)
    val after = input.text.substring(cursor)
    val cursorAtEnd = cliCursorAtEnd(input.selection.collapsed, cursor, input.text.length)
    val ghost = if (cursorAtEnd) ghostText else ""
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isWaiting) {
            Box(
                modifier = Modifier
                    .padding(end = BUTTON_SPACING)
                    .width(WAITING_BLOCK_WIDTH)
                    .height(CARET_HEIGHT)
                    .background(MaterialTheme.colorScheme.onSurface),
            )
        } else {
            Text(
                text = promptText,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.semantics {
                    contentDescription = promptLabel
                    stateDescription = promptText
                },
            )
            Text(
                text = before,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                modifier = Modifier.semantics { contentDescription = inputLabel },
            )
            if (showCaret) {
                Box(
                    modifier = Modifier
                        .width(CARET_WIDTH)
                        .height(CARET_HEIGHT)
                        .background(MaterialTheme.colorScheme.onSurface),
                )
            }
            if (after.isNotEmpty()) {
                Text(
                    text = after,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
            }
            if (ghost.isNotEmpty()) {
                Text(
                    text = ghost,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
internal fun CliTabSuggestionStrip(suggestions: List<String>, selectedIndex: Int?, onSelect: (Int) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(vertical = CLI_TERMINAL_LINE_SPACING),
        horizontalArrangement = Arrangement.spacedBy(BUTTON_SPACING),
    ) {
        suggestions.forEachIndexed { index, suggestion ->
            CliTabSuggestionChip(
                text = suggestion,
                selected = cliTabSuggestionIsSelected(index, selectedIndex),
                onClick = { onSelect(index) },
            )
        }
    }
}

internal val CLI_TERMINAL_LINE_SPACING = 2.dp
private val BUTTON_SPACING = 8.dp
private val CARET_WIDTH = 2.dp
private val CARET_HEIGHT = 14.dp
private val WAITING_BLOCK_WIDTH = 8.dp
