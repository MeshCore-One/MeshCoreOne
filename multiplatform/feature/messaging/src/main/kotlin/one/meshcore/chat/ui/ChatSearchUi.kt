package one.meshcore.chat.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import one.meshcore.chat.ChatSearchQuery
import one.meshcore.chat.ConversationSearchHit
import one.meshcore.chat.toHexPrefix
import one.meshcore.core.resources.R
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.ExpressiveSheetContent
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.appOutlinedTextFieldColors
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.rememberMinuteTickSeconds
import one.meshcore.ui.rememberReduceMotion

private const val COMPACT_FIND_BAR_BREAKPOINT_DP = 600
private const val FIND_BAR_MIN_HEIGHT_DP = 44
private const val FIND_PROGRESS_SIZE_DP = 18
private const val FIND_PROGRESS_STROKE_DP = 2
private const val FOCUS_RING_IN_MS = 180
private const val FOCUS_RING_OUT_MS = 320
private const val FOCUS_PULSE_PEAK_SCALE = 1.03f
private const val SEARCH_RESULTS_MAX_HEIGHT_DP = 480

@Composable
internal fun ChatSearchFindBar(
    state: ChatSearchUiState,
    onQueryChange: (String) -> Unit,
    onStepOlder: () -> Unit,
    onStepNewer: () -> Unit,
    onOpenResultsSheet: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val openResultsSheetAndClearFocus = remember(keyboardController, focusManager, onOpenResultsSheet) {
        {
            keyboardController?.hide()
            focusManager.clearFocus()
            onOpenResultsSheet()
        }
    }
    val findBackState = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(
        state = findBackState,
        isBackEnabled = !state.isShowingResultsSheet,
        onBackCompleted = onDismiss,
    )
    val statusCaption = state.inlineErrorMessage
        ?: if (state.isDisconnectedRoom) stringResource(R.string.chats_search_saved_messages_notice) else null

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when {
                    event.key == Key.Escape -> {
                        onDismiss()
                        true
                    }
                    (event.key == Key.G && (event.isCtrlPressed || event.isMetaPressed)) ||
                        event.key == Key.F3 -> {
                        if (event.isShiftPressed) onStepOlder() else onStepNewer()
                        true
                    }
                    else -> false
                }
            },
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                )
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (statusCaption != null) {
                Text(
                    text = statusCaption,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (state.inlineErrorMessage != null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                if (maxWidth < COMPACT_FIND_BAR_BREAKPOINT_DP.dp) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FindBarTextField(
                            state = state,
                            onQueryChange = onQueryChange,
                            onStepOlder = onStepOlder,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = FIND_BAR_MIN_HEIGHT_DP.dp)
                                .focusRequester(focusRequester),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Box(Modifier.weight(1f)) {
                                FindBarCounter(state = state)
                            }
                            FindStepButtons(
                                state = state,
                                onStepOlder = onStepOlder,
                                onStepNewer = onStepNewer,
                                onOpenResultsSheet = openResultsSheetAndClearFocus,
                                onDismiss = onDismiss,
                            )
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        FindBarTextField(
                            state = state,
                            onQueryChange = onQueryChange,
                            onStepOlder = onStepOlder,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = FIND_BAR_MIN_HEIGHT_DP.dp)
                                .focusRequester(focusRequester),
                        )
                        FindBarCounter(state = state)
                        FindStepButtons(
                            state = state,
                            onStepOlder = onStepOlder,
                            onStepNewer = onStepNewer,
                            onOpenResultsSheet = openResultsSheetAndClearFocus,
                            onDismiss = onDismiss,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FindBarTextField(
    state: ChatSearchUiState,
    onQueryChange: (String) -> Unit,
    onStepOlder: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AppOutlinedTextField(
        value = state.queryText,
        onValueChange = onQueryChange,
        singleLine = true,
        placeholder = {
            Text(
                text = stringResource(R.string.chats_search_in_conversation, state.scopeTitle),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingIcon = {
            Icon(
                painter = painterResource(AppIcons.Search),
                contentDescription = null,
            )
        },
        trailingIcon = if (state.queryText.isNotEmpty()) {
            {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(
                        painter = painterResource(AppIcons.Clear),
                        contentDescription = stringResource(R.string.chats_search_clear),
                    )
                }
            }
        } else {
            null
        },
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Search,
        ),
        keyboardActions = KeyboardActions(onSearch = { onStepOlder() }),
        colors = appOutlinedTextFieldColors(),
        shape = RoundedCornerShape(22.dp),
        modifier = modifier,
    )
}

@Composable
private fun FindBarCounter(state: ChatSearchUiState) {
    when {
        state.isSearching || state.isJumping -> {
            Box(
                modifier = Modifier.padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(FIND_PROGRESS_SIZE_DP.dp),
                    strokeWidth = FIND_PROGRESS_STROKE_DP.dp,
                )
            }
        }
        state.queryText.trim().isNotEmpty() -> {
            val index = state.currentHitIndex
            val label = when {
                index != null && state.hits.isNotEmpty() ->
                    stringResource(R.string.chats_search_match_position, index + 1, state.hits.size)
                state.hits.isEmpty() ->
                    stringResource(R.string.chats_search_no_matches)
                else -> null
            }
            if (label != null) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun FindStepButtons(
    state: ChatSearchUiState,
    onStepOlder: () -> Unit,
    onStepNewer: () -> Unit,
    onOpenResultsSheet: () -> Unit,
    onDismiss: () -> Unit,
) {
    IconButton(onClick = onStepOlder, enabled = state.canStepOlder) {
        Icon(
            painter = painterResource(AppIcons.KeyboardArrowUp),
            contentDescription = stringResource(R.string.chats_search_previous_match),
        )
    }
    IconButton(onClick = onStepNewer, enabled = state.canStepNewer) {
        Icon(
            painter = painterResource(AppIcons.KeyboardArrowDown),
            contentDescription = stringResource(R.string.chats_search_next_match),
        )
    }
    IconButton(onClick = onOpenResultsSheet, enabled = state.hits.isNotEmpty()) {
        Icon(
            painter = painterResource(AppIcons.ListAlt),
            contentDescription = stringResource(R.string.chats_search_show_results_list),
        )
    }
    IconButton(onClick = onDismiss) {
        Icon(
            painter = painterResource(AppIcons.Close),
            contentDescription = stringResource(R.string.chats_common_done),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatSearchResultsSheet(
    hits: List<ConversationSearchHit>,
    currentHitIndex: Int?,
    tokens: List<String>,
    onSelectHit: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val youLabel = stringResource(R.string.chats_path_receiver_you)
    val unknownLabel = stringResource(R.string.chats_message_sender_unknown)
    val formatter = LocalTimestampFormatter.current
    val nowSeconds by rememberMinuteTickSeconds()
    val yesterdayLabel = stringResource(R.string.android_chats_timestamp_yesterday)
    McModalBottomSheet(onDismiss = onDismiss) { sheetDismiss ->
        ExpressiveSheetContent(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = SEARCH_RESULTS_MAX_HEIGHT_DP.dp)
                .navigationBarsPadding(),
        ) {
            Text(
                text = stringResource(R.string.chats_search_results_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .padding(horizontal = 20.dp, vertical = 8.dp)
                    .semantics { heading() },
            )
            HorizontalDivider()
            LazyColumn(
                contentPadding = PaddingValues(vertical = 8.dp),
            ) {
                itemsIndexed(hits, key = { _, hit -> hit.id.value }) { index, hit ->
                    val hitSender = hit.senderName
                    val hitPrefix = hit.authorKeyPrefix
                    val senderLabel = when {
                        hit.isOutgoing -> youLabel
                        !hitSender.isNullOrBlank() -> hitSender
                        hitPrefix != null && hitPrefix.isNotEmpty() -> hitPrefix.toHexPrefix()
                        else -> unknownLabel
                    }
                    val normalizedBody = remember(hit.text) { ChatSearchQuery.normalizeSearchableText(hit.text) }
                    val timeLabel = when (
                        val formatted = conversationListTime(hit.sortDate, nowSeconds, formatter)
                    ) {
                        is ConversationListTime.Clock -> formatted.text
                        ConversationListTime.Yesterday -> yesterdayLabel
                        is ConversationListTime.MonthDay -> formatted.text
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { sheetDismiss.dismiss { onSelectHit(index) } }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = senderLabel,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = timeLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            SearchHighlightText(
                                text = normalizedBody,
                                tokens = tokens,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (index == currentHitIndex) {
                            Spacer(Modifier.width(12.dp))
                            Icon(
                                painter = painterResource(AppIcons.Check),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SearchHighlightText(
    text: String,
    tokens: List<String>,
    style: TextStyle,
    color: Color = LocalContentColor.current,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    modifier: Modifier = Modifier,
) {
    val highlightBg = MaterialTheme.colorScheme.tertiaryContainer
    val highlightFg = MaterialTheme.colorScheme.onTertiaryContainer
    val annotated = remember(text, tokens, highlightBg, highlightFg) {
        applySearchHighlight(
            annotated = AnnotatedString(text),
            tokens = tokens,
            highlightBg = highlightBg,
            highlightFg = highlightFg,
        )
    }
    Text(
        text = annotated,
        style = style,
        color = color,
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier,
    )
}

internal fun applySearchHighlight(
    annotated: AnnotatedString,
    tokens: List<String>,
    highlightBg: Color,
    highlightFg: Color,
): AnnotatedString {
    if (tokens.isEmpty() || annotated.text.isEmpty()) return annotated
    val ranges = ChatSearchQuery.highlightRanges(tokens, annotated.text)
    if (ranges.isEmpty()) return annotated
    return buildAnnotatedString {
        append(annotated)
        for (range in ranges) {
            addStyle(
                style = SpanStyle(
                    background = highlightBg,
                    color = highlightFg,
                    fontWeight = FontWeight.SemiBold,
                ),
                start = range.first,
                end = range.last + 1,
            )
        }
    }
}

@Composable
internal fun rememberSearchFocusScaleAndBorder(isFocused: Boolean, pulseCount: Int): Pair<Float, BorderStroke?> {
    if (!isFocused) return 1f to null
    val reduceMotion = rememberReduceMotion()
    val scale = remember { Animatable(1f) }
    var initializedPulse by remember { mutableStateOf(pulseCount) }
    LaunchedEffect(isFocused, pulseCount, reduceMotion) {
        if (reduceMotion) {
            scale.snapTo(1f)
            return@LaunchedEffect
        }
        if (pulseCount != initializedPulse || pulseCount > 0) {
            initializedPulse = pulseCount
            scale.animateTo(FOCUS_PULSE_PEAK_SCALE, tween(FOCUS_RING_IN_MS))
            scale.animateTo(1f, tween(FOCUS_RING_OUT_MS))
        }
    }
    val border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
    return scale.value to border
}

internal fun Modifier.searchFocusScale(scale: Float): Modifier =
    if (scale == 1f) this else graphicsLayer(scaleX = scale, scaleY = scale)
