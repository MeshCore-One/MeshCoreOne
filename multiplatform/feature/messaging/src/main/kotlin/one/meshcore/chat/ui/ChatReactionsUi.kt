package one.meshcore.chat.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import one.meshcore.backup.OutgoingReactionRow
import one.meshcore.backup.ReactionSummary
import one.meshcore.chat.reactions.EmojiCatalog
import one.meshcore.chat.reactions.ReactionAggregation
import one.meshcore.chat.reactions.ReactionDetailGroup
import one.meshcore.chat.reactions.ReactionStore
import one.meshcore.chat.reactions.emojiAccessibilityName
import one.meshcore.chat.reactions.loadReactionDetailGroups
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.ui.AppSearchField
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.PreferenceHubTopPadding
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.namedRelativeLabel
import one.meshcore.ui.pickerSheetSizeModifier
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.rememberMinuteTickSeconds

@Composable
fun EmojiPickerRow(
    emojis: List<String>,
    onSelect: (String) -> Unit,
    onOpenMore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val contentWidth = emojiPickerRowContentWidthDp(emojis.size)
        val fits = contentWidth.dp <= maxWidth
        val rowModifier = if (fits) {
            Modifier.align(Alignment.Center)
        } else {
            Modifier.horizontalScroll(rememberScrollState())
        }
        EmojiButtonRow(
            emojis = emojis,
            onSelect = onSelect,
            onOpenMore = onOpenMore,
            modifier = rowModifier.padding(horizontal = EMOJI_PICKER_HORIZONTAL_PADDING_DP.dp),
        )
    }
}

@Composable
private fun EmojiButtonRow(
    emojis: List<String>,
    onSelect: (String) -> Unit,
    onOpenMore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberAppHaptics()
    val moreLabel = stringResource(R.string.chats_reactions_more_emojis)
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(EMOJI_PICKER_SPACING_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        emojis.forEach { emoji ->
            val spoken = emojiAccessibilityName(emoji)
            FilledTonalIconButton(
                onClick = {
                    haptics.tap()
                    onSelect(emoji)
                },
                modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = spoken },
            ) {
                Text(
                    text = emoji,
                    fontSize = EMOJI_GLYPH_SP.sp,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
        }
        FilledTonalIconButton(
            onClick = onOpenMore,
            modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = moreLabel },
        ) {
            Icon(
                painter = painterResource(AppIcons.Add),
                contentDescription = null,
            )
        }
    }
}

internal const val EMOJI_PICKER_BUTTON_DP = 48

internal const val EMOJI_PICKER_SPACING_DP = 8

internal const val EMOJI_PICKER_HORIZONTAL_PADDING_DP = 16

private const val EMOJI_GLYPH_SP = 18

internal fun emojiPickerRowContentWidthDp(emojiCount: Int): Int {
    val buttons = emojiCount + 1
    if (buttons <= 0) return EMOJI_PICKER_HORIZONTAL_PADDING_DP * 2
    return EMOJI_PICKER_HORIZONTAL_PADDING_DP * 2 +
        buttons * EMOJI_PICKER_BUTTON_DP +
        (buttons - 1) * EMOJI_PICKER_SPACING_DP
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EmojiPickerSheet(
    loadCatalog: suspend () -> EmojiCatalog,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    frequent: List<String> = emptyList(),
) {
    var searchQuery by remember { mutableStateOf("") }
    var catalog by remember { mutableStateOf<EmojiCatalog?>(null) }
    LaunchedEffect(loadCatalog) {
        catalog = loadCatalog()
    }
    val sections = remember(catalog, searchQuery, frequent) {
        catalog?.categories(searchQuery, frequent).orEmpty()
    }
    McModalBottomSheet(onDismiss = onDismiss, modifier = modifier) { sheetDismiss ->
        Column(pickerSheetSizeModifier(EMOJI_SHEET_HEIGHT_FRACTION).padding(bottom = 24.dp)) {
            Text(
                text = stringResource(R.string.chats_reactions_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            AppSearchField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = stringResource(R.string.chats_reactions_emoji_search_placeholder),
            )
            when {
                catalog == null -> Box(
                    Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
                sections.isEmpty() -> Box(
                    Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.android_chats_search_no_results_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                else -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(EMOJI_CELL_MIN_DP.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier.fillMaxWidth().weight(1f),
                ) {
                    sections.forEach { category ->
                        item(
                            key = "header-${category.id}",
                            span = { GridItemSpan(maxLineSpan) },
                            contentType = "category-header",
                        ) {
                            CategoryHeader(categoryTitle(category.id))
                        }
                        items(
                            items = category.emojis,
                            key = { emoji -> "${category.id}:${emoji.unicode}" },
                            contentType = { "emoji-cell" },
                        ) { emoji ->
                            val spoken = emoji.label.ifEmpty { emojiAccessibilityName(emoji.unicode) }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minWidth = EMOJI_CELL_MIN_DP.dp, minHeight = EMOJI_CELL_MIN_DP.dp)
                                    .clickable(onClickLabel = spoken) {
                                        onSelect(emoji.unicode)
                                        sheetDismiss.dismiss()
                                    }
                                    .semantics { contentDescription = spoken },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = emoji.unicode,
                                    fontSize = EMOJI_SIZE_SP.sp,
                                    modifier = Modifier.clearAndSetSemantics { },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CategoryHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .semantics { heading() },
    )
}

@Composable
private fun categoryTitle(id: String): String = when (id) {
    "frequent" -> stringResource(R.string.chats_reactions_emoji_category_frequent)
    "people" -> stringResource(R.string.chats_reactions_emoji_category_people)
    "nature" -> stringResource(R.string.chats_reactions_emoji_category_nature)
    "foods" -> stringResource(R.string.chats_reactions_emoji_category_foods)
    "activity" -> stringResource(R.string.chats_reactions_emoji_category_activity)
    "places" -> stringResource(R.string.chats_reactions_emoji_category_places)
    "objects" -> stringResource(R.string.chats_reactions_emoji_category_objects)
    "symbols" -> stringResource(R.string.chats_reactions_emoji_category_symbols)
    "flags" -> stringResource(R.string.chats_reactions_emoji_category_flags)
    else -> id
}

private const val EMOJI_CELL_MIN_DP = 48
private const val EMOJI_SIZE_SP = 28
private const val EMOJI_SHEET_HEIGHT_FRACTION = 0.65f

private const val BADGE_CORNER_DP = 10
private const val BADGE_H_PAD_DP = 8
private const val BADGE_V_PAD_DP = 4
private const val BADGE_GAP_DP = 4
private const val BADGE_COUNT_GAP_DP = 4
private const val BADGE_MIN_TOUCH_DP = 48

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun ReactionBadgesRow(
    entries: List<ReactionSummary>,
    modifier: Modifier = Modifier,
    onTapReaction: (String) -> Unit = {},
    onOpenDetails: () -> Unit = {},
) {
    val badges = remember(entries) { ReactionAggregation.badges(entries) }
    if (badges.visible.isEmpty()) return
    val haptics = rememberAppHaptics()
    val openDetailsFromLongPress: () -> Unit = {
        haptics.longPress()
        onOpenDetails()
    }
    val badgeHint = stringResource(R.string.chats_reactions_badge_hint)
    val moreBadgeHint = stringResource(R.string.chats_reactions_more_badge_hint)
    val viewDetails = stringResource(R.string.android_chats_reactions_view_details)
    val detailsAction = CustomAccessibilityAction(viewDetails) {
        onOpenDetails()
        true
    }
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(BADGE_GAP_DP.dp),
        verticalArrangement = Arrangement.spacedBy(BADGE_GAP_DP.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        for (item in badges.visible) {
            val spoken = stringResource(
                R.string.chats_reactions_badge,
                emojiAccessibilityName(item.emoji),
                item.count,
            ) + ". $badgeHint"
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = BADGE_MIN_TOUCH_DP.dp, minHeight = BADGE_MIN_TOUCH_DP.dp)
                    .combinedClickable(
                        onClick = { onTapReaction(item.emoji) },
                        onLongClick = openDetailsFromLongPress,
                    )
                    .semantics(mergeDescendants = true) {
                        contentDescription = spoken
                        customActions = listOf(detailsAction)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(BADGE_CORNER_DP.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .padding(horizontal = BADGE_H_PAD_DP.dp, vertical = BADGE_V_PAD_DP.dp),
                    horizontalArrangement = Arrangement.spacedBy(BADGE_COUNT_GAP_DP.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = item.emoji,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.clearAndSetSemantics { },
                    )
                    if (item.count > 1) {
                        Text(
                            text = item.count.toString(),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.clearAndSetSemantics { },
                        )
                    }
                }
            }
        }
        if (badges.overflowCount > 0) {
            val overflowSpoken = stringResource(
                R.string.chats_reactions_more_badge,
                badges.overflowCount,
            ) + ". $moreBadgeHint"
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = BADGE_MIN_TOUCH_DP.dp, minHeight = BADGE_MIN_TOUCH_DP.dp)
                    .combinedClickable(onClick = onOpenDetails, onLongClick = openDetailsFromLongPress)
                    .semantics(mergeDescendants = true) {
                        contentDescription = overflowSpoken
                        customActions = listOf(detailsAction)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "+${badges.overflowCount}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .clip(RoundedCornerShape(BADGE_CORNER_DP.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .padding(horizontal = BADGE_H_PAD_DP.dp, vertical = BADGE_V_PAD_DP.dp)
                        .clearAndSetSemantics { },
                )
            }
        }
    }
}

private const val FAILED_REACTION_ICON_DP = 16

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FailedOutgoingReactionsRow(
    reactions: List<OutgoingReactionRow>,
    onRetry: (Uuid) -> Unit,
    onDelete: (Uuid) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (reactions.isEmpty()) return
    val retryLabel = stringResource(R.string.chats_message_status_retry)
    val deleteLabel = stringResource(R.string.chats_message_action_delete)
    val colors = MaterialTheme.colorScheme
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(BADGE_GAP_DP.dp),
        verticalArrangement = Arrangement.spacedBy(BADGE_GAP_DP.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        for (reaction in reactions) {
            val emojiName = emojiAccessibilityName(reaction.emoji)
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(BADGE_CORNER_DP.dp))
                    .background(colors.errorContainer)
                    .padding(start = BADGE_H_PAD_DP.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = reaction.emoji,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onErrorContainer,
                    modifier = Modifier.clearAndSetSemantics { },
                )
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .defaultMinSize(minWidth = BADGE_MIN_TOUCH_DP.dp, minHeight = BADGE_MIN_TOUCH_DP.dp)
                        .clickable(role = Role.Button) { onRetry(reaction.id) }
                        .testTag("failed-reaction-retry-${reaction.id.value}")
                        .semantics { contentDescription = "$retryLabel $emojiName" },
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Refresh),
                        contentDescription = null,
                        tint = colors.onErrorContainer,
                        modifier = Modifier.size(FAILED_REACTION_ICON_DP.dp),
                    )
                }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .defaultMinSize(minWidth = BADGE_MIN_TOUCH_DP.dp, minHeight = BADGE_MIN_TOUCH_DP.dp)
                        .clickable(role = Role.Button) { onDelete(reaction.id) }
                        .testTag("failed-reaction-delete-${reaction.id.value}")
                        .semantics { contentDescription = "$deleteLabel $emojiName" },
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Delete),
                        contentDescription = null,
                        tint = colors.onErrorContainer,
                        modifier = Modifier.size(FAILED_REACTION_ICON_DP.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReactionDetailsSheet(
    messageId: Uuid,
    reactionStore: ReactionStore?,
    onDismiss: () -> Unit,
    initialEmoji: String? = null,
    modifier: Modifier = Modifier,
) {
    var groups by remember { mutableStateOf<List<ReactionDetailGroup>>(emptyList()) }
    var selectedEmoji by remember { mutableStateOf<String?>(null) }
    var isLoading by remember { mutableStateOf(true) }
    val nowSeconds by rememberMinuteTickSeconds()

    LaunchedEffect(messageId, initialEmoji, reactionStore) {
        isLoading = true
        groups = emptyList()
        selectedEmoji = null
        if (reactionStore == null) {
            isLoading = false
            return@LaunchedEffect
        }
        val aggregated = loadReactionDetailGroups { reactionStore.fetchReactions(messageId) }
        groups = aggregated
        selectedEmoji = resolvedReactionSelection(
            preferred = initialEmoji,
            available = aggregated.map { it.emoji },
        )
        isLoading = false
    }

    McModalBottomSheet(onDismiss = onDismiss, modifier = modifier) {
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(REACTION_SHEET_HEIGHT)
                .padding(top = PreferenceHubTopPadding, bottom = 24.dp),
        ) {
            Text(
                text = stringResource(R.string.chats_reactions_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            when {
                isLoading -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                groups.isEmpty() -> {
                    ChatDetailEmptyPane(
                        title = stringResource(R.string.chats_reactions_empty_state_title),
                        description = stringResource(R.string.chats_reactions_empty_state_description),
                        icon = AppIcons.SentimentSatisfied,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                else -> {
                    EmojiTabs(
                        groups = groups,
                        selectedEmoji = selectedEmoji,
                        onSelect = { selectedEmoji = it },
                    )
                    val entries = groups.firstOrNull { it.emoji == selectedEmoji }?.entries.orEmpty()
                    LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                        itemsIndexed(
                            items = entries,
                            key = { index, entry -> "$selectedEmoji-${entry.senderName}-${entry.receivedAt}-$index" },
                            contentType = { _, _ -> "reaction-entry" },
                        ) { _, entry ->
                            ListItem(
                                supportingContent = {
                                    Text(
                                        text = namedRelativeLabel(entry.receivedAt.toLong(), nowSeconds),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(entry.senderName) }
                        }
                    }
                }
            }
        }
    }
}

fun resolvedReactionSelection(preferred: String?, available: List<String>): String? {
    if (preferred != null && preferred in available) return preferred
    return available.firstOrNull()
}

@Composable
private fun EmojiTabs(groups: List<ReactionDetailGroup>, selectedEmoji: String?, onSelect: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        groups.forEach { group ->
            val selected = group.emoji == selectedEmoji
            val spoken = "${emojiAccessibilityName(group.emoji)}, ${group.count}"
            FilterChip(
                selected = selected,
                onClick = { onSelect(group.emoji) },
                label = {
                    Text(
                        text = "${group.emoji} ${group.count}",
                        modifier = Modifier.semantics { hideFromAccessibility() },
                    )
                },
                modifier = Modifier.semantics { contentDescription = spoken },
            )
        }
    }
}

private const val REACTION_SHEET_HEIGHT = 0.85f
