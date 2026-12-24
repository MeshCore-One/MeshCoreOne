package one.meshcore.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import one.meshcore.settings.ui.DISABLED_CONTENT_ALPHA
import one.meshcore.settings.ui.gatedContentColor
import one.meshcore.ui.icons.AppIcons

val PreferenceHubHorizontalPadding = 16.dp

val PreferenceHubTopPadding = 8.dp

val PreferenceHubSectionGap = 16.dp

val PreferenceHubCardPadding = 16.dp

val PreferenceHubCardActionTop = 8.dp

val PreferenceHubEdgePadding = 16.dp

val PreferenceHubFooterInset = 16.dp

val PreferenceHubBulletMarkerSize = 6.dp

val PreferenceHubBulletGap = 12.dp

val PreferenceHubBulletRowGap = 4.dp

val PreferenceHubBulletMarkerTop = 7.dp

@Composable
fun PreferenceHubCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    titleEnabled: Boolean = true,
    showDivider: Boolean = false,
    applyHorizontalPadding: Boolean = true,
    contentModifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val headerInset = if (applyHorizontalPadding) PreferenceHubHeaderInset else 0.dp
    Column(modifier = modifier.fillMaxWidth()) {
        if (title != null) {
            PreferenceHubSectionHeader(
                title = title,
                titleEnabled = titleEnabled,
                headerInset = headerInset,
            )
        } else {
            Spacer(modifier = Modifier.height(PreferenceHubHeaderTop))
        }
        Surface(
            modifier = (
                if (applyHorizontalPadding) {
                    Modifier.padding(horizontal = PreferenceHubHorizontalPadding)
                } else {
                    Modifier
                }
                )
                .fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(modifier = contentModifier.fillMaxWidth(), content = content)
        }
        if (showDivider) {
            HorizontalDivider(
                modifier = Modifier.padding(top = PreferenceHubTopPadding),
                color = MaterialTheme.colorScheme.outlineVariant,
            )
        }
    }
}

@DslMarker
annotation class PreferenceHubSegmentedDsl

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@PreferenceHubSegmentedDsl
class PreferenceHubSegmentedScope {
    internal class Entry(val key: Any?, val content: @Composable (ListItemShapes) -> Unit)

    internal val entries = mutableListOf<Entry>()

    fun row(key: Any? = null, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
        entries.add(
            Entry(key) { shapes ->
                Surface(
                    shape = shapes.shape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = modifier.fillMaxWidth(),
                ) {
                    content()
                }
            },
        )
    }

    fun item(key: Any? = null, content: @Composable (shapes: ListItemShapes) -> Unit) {
        entries.add(Entry(key, content))
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PreferenceHubSegmentedGroup(
    modifier: Modifier = Modifier,
    title: String? = null,
    titleEnabled: Boolean = true,
    applyHorizontalPadding: Boolean = true,
    contentModifier: Modifier = Modifier,
    content: PreferenceHubSegmentedScope.() -> Unit,
) {
    val scope = PreferenceHubSegmentedScope().apply(content)
    if (scope.entries.isEmpty()) return
    PreferenceHubSegmentedSection(
        modifier = modifier,
        title = title,
        titleEnabled = titleEnabled,
        applyHorizontalPadding = applyHorizontalPadding,
        contentModifier = contentModifier,
    ) {
        val count = scope.entries.size
        scope.entries.forEachIndexed { index, entry ->
            val shapes = ListItemDefaults.segmentedShapes(index = index, count = count)
            if (entry.key != null) {
                androidx.compose.runtime.key(entry.key) {
                    entry.content(shapes)
                }
            } else {
                entry.content(shapes)
            }
        }
    }
}

@Composable
private fun PreferenceHubSectionHeader(
    title: String,
    titleEnabled: Boolean = true,
    headerInset: Dp = PreferenceHubHeaderInset,
) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = gatedContentColor(titleEnabled, MaterialTheme.colorScheme.primary),
        modifier = Modifier
            .padding(
                start = headerInset,
                end = headerInset,
                top = PreferenceHubHeaderTop,
                bottom = PreferenceHubHeaderBottom,
            )
            .semantics { heading() },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun preferenceHubSegmentedColors(): ListItemColors = ListItemDefaults.segmentedColors(
    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
    selectedContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    selectedLeadingContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    selectedTrailingContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    selectedSupportingContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PreferenceHubSegmentedSection(
    modifier: Modifier = Modifier,
    title: String? = null,
    titleEnabled: Boolean = true,
    applyHorizontalPadding: Boolean = true,
    contentModifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val headerInset = if (applyHorizontalPadding) PreferenceHubHeaderInset else 0.dp
    Column(modifier = modifier.fillMaxWidth()) {
        if (title != null) {
            PreferenceHubSectionHeader(
                title = title,
                titleEnabled = titleEnabled,
                headerInset = headerInset,
            )
        } else {
            Spacer(modifier = Modifier.height(PreferenceHubHeaderTop))
        }
        Column(
            modifier = (
                if (applyHorizontalPadding) {
                    Modifier.padding(horizontal = PreferenceHubHorizontalPadding)
                } else {
                    Modifier
                }
                )
                .fillMaxWidth()
                .then(contentModifier),
            verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            content = content,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
fun <T> LazyListScope.preferenceHubSegmentedItems(
    items: List<T>,
    key: ((index: Int, item: T) -> Any)? = null,
    contentType: (index: Int, item: T) -> Any? = { _, _ -> "segmented-item" },
    sectionKey: Any? = null,
    title: (@Composable () -> String)? = null,
    titleEnabled: Boolean = true,
    applyHorizontalPadding: Boolean = true,
    itemContent: @Composable LazyItemScope.(
        index: Int,
        item: T,
        shapes: ListItemShapes,
        colors: ListItemColors,
        modifier: Modifier,
    ) -> Unit,
) {
    if (items.isEmpty()) return
    val headerInset = if (applyHorizontalPadding) PreferenceHubHeaderInset else 0.dp
    val horizontalInset = if (applyHorizontalPadding) PreferenceHubHorizontalPadding else 0.dp
    item(key = sectionKey?.let { "$it-header" }, contentType = "segmented-header") {
        if (title != null) {
            PreferenceHubSectionHeader(
                title = title(),
                titleEnabled = titleEnabled,
                headerInset = headerInset,
            )
        } else {
            Spacer(modifier = Modifier.height(PreferenceHubHeaderTop))
        }
    }
    itemsIndexed(items = items, key = key, contentType = contentType) { index, item ->
        val shapes = ListItemDefaults.segmentedShapes(index = index, count = items.size)
        val colors = preferenceHubSegmentedColors()
        val rowModifier = Modifier
            .fillMaxWidth()
            .padding(
                start = horizontalInset,
                end = horizontalInset,
                bottom = if (index < items.lastIndex) ListItemDefaults.SegmentedGap else 0.dp,
            )
        itemContent(index, item, shapes, colors, rowModifier)
    }
}

@Composable
fun PreferenceHubFooter(
    text: String,
    modifier: Modifier = Modifier,
    applyHorizontalPadding: Boolean = true,
    enabled: Boolean = true,
) {
    val inset = if (applyHorizontalPadding) PreferenceHubFooterInset else 0.dp
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = gatedContentColor(enabled, MaterialTheme.colorScheme.onSurfaceVariant),
        modifier = modifier
            .fillMaxWidth()
            .padding(
                start = inset,
                end = inset,
                top = 8.dp,
            ),
    )
}

@Composable
fun PreferenceHubValueRow(
    label: String,
    value: String,
    monospace: Boolean = false,
    @DrawableRes icon: Int? = null,
    besideLabel: Boolean = false,
) {
    val figure: @Composable () -> Unit = {
        if (monospace) {
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (besideLabel) {
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    ListItem(
        supportingContent = if (besideLabel) null else figure,
        trailingContent = if (besideLabel) figure else null,
        leadingContent = icon?.let { image ->
            { Icon(painter = painterResource(image), contentDescription = null) }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) { Text(label) }
}

@Composable
fun PreferenceHubSelectableValueRow(label: String, value: String, headlineColor: Color? = null) {
    ListItem(
        supportingContent = {
            SelectionContainer {
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = label, color = headlineColor ?: Color.Unspecified)
    }
}

@Composable
fun PreferenceHubRadioRow(label: String, selected: Boolean, enabled: Boolean = true, onSelect: () -> Unit) {
    ListItem(
        leadingContent = {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
                modifier = Modifier.clearAndSetSemantics { },
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect),
    ) {
        if (enabled) {
            Text(label)
        } else {
            Text(
                text = label,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PreferenceHubSegmentedRadioRow(
    label: String,
    selected: Boolean,
    shapes: ListItemShapes,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ListItemColors = preferenceHubSegmentedColors(),
    accessibilityLabel: String? = null,
) {
    SegmentedListItem(
        selected = selected,
        onClick = onSelect,
        shapes = shapes,
        colors = colors,
        enabled = enabled,
        leadingContent = {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
                modifier = Modifier.clearAndSetSemantics { },
            )
        },
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (accessibilityLabel != null) {
                    Modifier.semantics(mergeDescendants = true) {
                        contentDescription = accessibilityLabel
                        role = Role.RadioButton
                    }
                } else {
                    Modifier.semantics { role = Role.RadioButton }
                },
            ),
    ) {
        Text(
            text = label,
            modifier = if (accessibilityLabel != null) Modifier.clearAndSetSemantics { } else Modifier,
        )
    }
}

@Composable
fun PreferenceHubLinkRow(label: String, @DrawableRes icon: Int, onClick: () -> Unit) {
    ListItem(
        leadingContent = {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = {
            Icon(
                painter = painterResource(AppIcons.Link),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) { Text(label) }
}

@Composable
fun PreferenceHubStatusRow(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = color,
        )
    }
}

@Composable
fun PreferenceHubBulletRow(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(PreferenceHubBulletGap),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = PreferenceHubBulletMarkerTop)
                .size(PreferenceHubBulletMarkerSize)
                .background(MaterialTheme.colorScheme.onSurfaceVariant, CircleShape),
        )
        Text(text = text, style = MaterialTheme.typography.bodyMedium)
    }
}

private val PreferenceHubHeaderInset = 16.dp
private val PreferenceHubHeaderTop = 12.dp
private val PreferenceHubHeaderBottom = 8.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PreferenceHubList(
    title: String,
    listState: LazyListState,
    modifier: Modifier = Modifier,
    content: LazyListScope.() -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val layoutDirection = LocalLayoutDirection.current
    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = { AppRootTopBar(title = title, scrollBehavior = scrollBehavior) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(
                start = innerPadding.calculateStartPadding(layoutDirection),
                top = innerPadding.calculateTopPadding() + PreferenceHubTopPadding,
                end = innerPadding.calculateEndPadding(layoutDirection),
                bottom = innerPadding.calculateBottomPadding() + PreferenceHubSectionGap,
            ),
            content = content,
        )
    }
}

val LocalPreferenceHubContentPadding = compositionLocalOf { PaddingValues() }

@Composable
fun Modifier.preferenceHubScroll(contentPadding: PaddingValues = LocalPreferenceHubContentPadding.current): Modifier {
    val layoutDirection = LocalLayoutDirection.current
    return fillMaxWidth()
        .padding(
            start = contentPadding.calculateStartPadding(layoutDirection),
            top = contentPadding.calculateTopPadding(),
            end = contentPadding.calculateEndPadding(layoutDirection),
        )
        .verticalScroll(rememberScrollState())
        .padding(
            top = PreferenceHubTopPadding,
            bottom = PreferenceHubSectionGap + contentPadding.calculateBottomPadding(),
        )
}

fun Modifier.preferenceHubInset(contentPadding: PaddingValues): Modifier = fillMaxSize()
    .padding(contentPadding)
    .padding(top = PreferenceHubTopPadding, bottom = PreferenceHubSectionGap)

@Composable
fun Modifier.preferenceHubInsetScroll(contentPadding: PaddingValues): Modifier = fillMaxWidth()
    .verticalScroll(rememberScrollState())
    .padding(contentPadding)
    .padding(top = PreferenceHubTopPadding, bottom = PreferenceHubSectionGap)

fun Modifier.preferenceHubFrame(): Modifier = padding(
    start = PreferenceHubHorizontalPadding,
    end = PreferenceHubHorizontalPadding,
    top = PreferenceHubTopPadding,
    bottom = PreferenceHubSectionGap,
)

fun Modifier.preferenceHubOverlayFill(contentPadding: PaddingValues): Modifier = fillMaxSize()
    .padding(contentPadding)
    .preferenceHubFrame()

fun Modifier.preferenceHubFill(): Modifier = fillMaxSize()
    .padding(top = PreferenceHubTopPadding, bottom = PreferenceHubSectionGap)

@Composable
fun ColumnScope.preferenceHubFormScroll(): Modifier = Modifier
    .weight(1f)
    .fillMaxWidth()
    .verticalScroll(rememberScrollState())

@Composable
fun Modifier.preferenceHubEdgeFill(
    contentPadding: PaddingValues = LocalPreferenceHubContentPadding.current,
): Modifier = fillMaxSize().padding(contentPadding).padding(PreferenceHubEdgePadding)

fun Modifier.preferenceHubEdgeFillScroll(scrollState: ScrollState): Modifier = fillMaxSize()
    .verticalScroll(scrollState)
    .padding(PreferenceHubEdgePadding)

@Composable
fun Modifier.preferenceHubEdgeScroll(): Modifier = fillMaxWidth()
    .verticalScroll(rememberScrollState())
    .padding(PreferenceHubEdgePadding)

fun Modifier.preferenceHubCardAction(): Modifier = fillMaxWidth().padding(
    start = PreferenceHubCardPadding,
    end = PreferenceHubCardPadding,
    top = PreferenceHubCardActionTop,
    bottom = PreferenceHubCardPadding,
)
