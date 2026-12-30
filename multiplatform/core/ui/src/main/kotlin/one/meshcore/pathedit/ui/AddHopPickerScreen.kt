package one.meshcore.pathedit.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import one.meshcore.contact.ui.rememberContactServiceErrorText
import one.meshcore.core.resources.R
import one.meshcore.pathedit.AddHopFilter
import one.meshcore.pathedit.AddHopPickerSections
import one.meshcore.pathedit.HopCodeClassification
import one.meshcore.pathedit.HopCodeStatus
import one.meshcore.pathedit.HopNodeMatching
import one.meshcore.pathedit.HopPickerSource
import one.meshcore.pathedit.PathDiscoveryResult
import one.meshcore.pathedit.PathEditError
import one.meshcore.pathedit.PickerNode
import one.meshcore.pathedit.PickerSections
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.AppSearchField
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.FAVORITE_STAR_ROLE
import one.meshcore.ui.filterBarVisible
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.plainText
import one.meshcore.ui.preferenceHubSegmentedItems
import one.meshcore.ui.rememberAccessibilityAnnouncer
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.tint

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddHopPickerScreen(source: HopPickerSource, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val state by source.state.collectAsStateWithLifecycle()
    var searchText by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(AddHopFilter.ALL) }
    var hashResizeError by remember { mutableStateOf(false) }
    val sessionRecentKeys = remember { state.recentPublicKeys }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val announcer = rememberAccessibilityAnnouncer()
    val positionAppendTemplate = stringResource(R.string.contacts_path_edit_position_append)
    val maxHopsReached = stringResource(R.string.contacts_path_edit_max_hops_reached)
    fun announceBanner() {
        announcer.announce(
            addHopBannerAnnouncement(
                pathSize = source.currentHopCount(),
                hopLimit = source.hopLimit,
                positionAppendTemplate = positionAppendTemplate,
                maxHopsReached = maxHopsReached,
            ),
        )
    }

    val isSearching = searchText.isNotEmpty()
    val isBulkMode = searchText.contains(",")
    val hopLimit = source.hopLimit
    val isPathFull = hopLimit != null && state.editablePath.size >= hopLimit

    Scaffold(
        modifier = modifier,
        topBar = {
            AppNestedTopBar(
                title = stringResource(R.string.contacts_path_edit_add_hop),
                subtitle = if (!isPathFull) {
                    stringResource(
                        R.string.contacts_path_edit_position_append,
                        state.editablePath.size + 1,
                    )
                } else {
                    null
                },
                onBack = onBack,
                actions = {
                    AppIconButton(
                        icon = AppIcons.ContentPaste,
                        contentDescription = stringResource(R.string.contacts_path_edit_paste),
                        onClick = {
                            scope.launch {
                                val pasted = clipboard.getClipEntry()?.plainText()?.trim().orEmpty()
                                if (pasted.isEmpty()) return@launch
                                searchText = pasted
                                hashResizeError = pasted.contains(",") && !source.adoptHashSize(pasted)
                            }
                        },
                    )
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            AppSearchField(
                value = searchText,
                onValueChange = {
                    searchText = it
                    hashResizeError = it.contains(",") && !source.adoptHashSize(it)
                },
                placeholder = stringResource(R.string.contacts_path_edit_search_prompt),
            )
            if (hashResizeError) {
                HashResizeErrorBanner(
                    modifier = Modifier.padding(horizontal = PathEditMetrics.rowInset, vertical = 4.dp),
                )
            }
            AddHopSegmentPicker(
                selection = filter,
                isSearching = isSearching,
                onSelect = { filter = it },
                modifier = Modifier.padding(horizontal = PathEditMetrics.rowInset),
            )
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    isPathFull -> MaxHopsUnavailable(hopLimit)
                    isBulkMode -> BulkAddContent(
                        source = source,
                        input = searchText,
                        onAdded = {
                            searchText = ""
                            hashResizeError = false
                        },
                        onHopsAdded = { announceBanner() },
                    )
                    else -> ResultsContent(
                        sections = AddHopPickerSections.build(
                            state = state,
                            filter = filter,
                            query = searchText,
                            sessionRecentKeys = sessionRecentKeys,
                        ),
                        filter = filter,
                        query = searchText,
                        nextHopNumber = state.editablePath.size + 1,
                        roomsWouldMatch = state.availableRooms.any {
                            HopNodeMatching.matches(PickerNode.Contact(it), searchText)
                        },
                        onTap = { node ->
                            if (!isPathFull) {
                                source.appendHop(node)
                                announceBanner()
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun HashResizeErrorBanner(modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.small,
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = PathEditMetrics.rowInset,
                vertical = PathEditMetrics.rowVerticalPadding,
            ),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(AppIcons.Warning),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(
                text = PathEditError.HopResizeRequired.text(),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
internal fun BulkAddContent(source: HopPickerSource, input: String, onAdded: () -> Unit, onHopsAdded: () -> Unit) {
    val classifications = source.classifyCodes(input)
    val addableCodes = classifications.filter { it.willBeAdded }.map { it.code }
    val haptics = rememberAppHaptics()
    Column(Modifier.fillMaxSize()) {
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
            items(
                items = classifications,
                key = { it.code },
                contentType = { "hop-classification" },
            ) { classification ->
                Text(
                    text = classification.bulkText(),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.fillMaxWidth().padding(
                        horizontal = PathEditMetrics.rowInset,
                        vertical = PathEditMetrics.rowVerticalPadding,
                    ),
                )
            }
        }
        Button(
            onClick = {
                val result = source.addCodes(input)
                if (result.added.isNotEmpty()) {
                    haptics.tap()
                    onHopsAdded()
                }
                onAdded()
            },
            enabled = addableCodes.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().padding(PathEditMetrics.rowInset),
        ) {
            Text(
                if (addableCodes.isEmpty()) {
                    stringResource(R.string.contacts_path_edit_bulk_add_empty)
                } else {
                    stringResource(
                        R.string.contacts_path_edit_bulk_add_action,
                        addableCodes.joinToString(", "),
                    )
                },
            )
        }
    }
}

@Composable
internal fun AddHopSegmentPicker(
    selection: AddHopFilter,
    isSearching: Boolean,
    onSelect: (AddHopFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!filterBarVisible(isSearching)) return
    val pickerLabel = stringResource(R.string.contacts_path_edit_filter_picker_label)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .semantics { contentDescription = pickerLabel },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AddHopFilter.entries.forEach { filter ->
            FilterChip(
                selected = filter == selection,
                onClick = { onSelect(filter) },
                label = { Text(filter.label()) },
            )
        }
    }
}

@Composable
internal fun NodeKindBadge(text: String, color: Color, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium,
        color = color,
        modifier = modifier
            .background(
                color.copy(alpha = PathEditMetrics.BADGE_BACKGROUND_ALPHA),
                MaterialTheme.shapes.extraSmall,
            )
            .padding(
                horizontal = PathEditMetrics.badgeHorizontalPadding,
                vertical = PathEditMetrics.badgeVerticalPadding,
            ),
    )
}

val PATH_EDIT_ADD_HOP_ICON get() = AppIcons.AddCircleFill

val PATH_EDIT_PATH_FULL_ICON get() = AppIcons.CheckCircle

val PATH_EDIT_DIRECT_ICON get() = AppIcons.RecordVoiceOver

val PATH_EDIT_FLOOD_ICON get() = AppIcons.WifiTethering

@Composable
internal fun AddHopFilter.label(): String = stringResource(
    when (this) {
        AddHopFilter.ALL -> R.string.contacts_path_edit_filter_all
        AddHopFilter.FAVORITES -> R.string.contacts_path_edit_filter_favorites
        AddHopFilter.RECENT -> R.string.contacts_path_edit_filter_recent
        AddHopFilter.DISCOVERED -> R.string.contacts_path_edit_filter_discovered
    },
)

@Composable
fun PathDiscoveryResult.text(): String = when (this) {
    is PathDiscoveryResult.Success -> when (hopCount) {
        0 -> stringResource(R.string.contacts_path_discovery_direct)
        else -> pluralStringResource(R.plurals.android_contacts_path_discovery_hops, hopCount, hopCount)
    }
    PathDiscoveryResult.NoPathFound -> stringResource(R.string.contacts_path_discovery_no_response)
    is PathDiscoveryResult.Failed -> stringResource(R.string.contacts_path_discovery_failed, message)
    is PathDiscoveryResult.Failure -> {
        val text = rememberContactServiceErrorText()(cause)
        stringResource(R.string.contacts_path_discovery_failed, text)
    }
}

@Composable
fun PathEditError.text(): String = when (this) {
    PathEditError.HopResizeRequired -> stringResource(R.string.contacts_path_management_error_hop_resize_required)
    is PathEditError.TooManyHops ->
        stringResource(R.string.contacts_path_management_error_too_many_hops, maxHopCount)
    is PathEditError.SaveFailed ->
        stringResource(R.string.contacts_path_management_error_save_failed, message)
    is PathEditError.ResetFailed ->
        stringResource(R.string.contacts_path_management_error_reset_failed, message)
    is PathEditError.SetFailed ->
        stringResource(R.string.contacts_path_management_error_set_failed, message)
    is PathEditError.SaveFailure -> {
        val text = rememberContactServiceErrorText()(cause)
        stringResource(R.string.contacts_path_management_error_save_failed, text)
    }
    is PathEditError.ResetFailure -> {
        val text = rememberContactServiceErrorText()(cause)
        stringResource(R.string.contacts_path_management_error_reset_failed, text)
    }
    is PathEditError.SetFailure -> {
        val text = rememberContactServiceErrorText()(cause)
        stringResource(R.string.contacts_path_management_error_set_failed, text)
    }
}

@Composable
internal fun HopCodeClassification.bulkText(): String = when (status) {
    is HopCodeStatus.WillAdd -> stringResource(R.string.contacts_path_edit_bulk_add_will_add, code)
    HopCodeStatus.AlreadyInPath -> stringResource(R.string.contacts_code_input_error_already_in_path, code)
    HopCodeStatus.NotFound -> stringResource(R.string.contacts_code_input_error_not_found, code)
    HopCodeStatus.InvalidFormat -> stringResource(R.string.contacts_code_input_error_invalid_format, code)
    HopCodeStatus.PathFull -> stringResource(R.string.contacts_path_edit_bulk_add_path_full, code)
}

object PathEditMetrics {
    val tapTarget: Dp = 48.dp
    val rowInset: Dp = 16.dp
    val rowVerticalPadding: Dp = 8.dp
    val rowContentSpacing: Dp = 12.dp
    val badgeSpacing: Dp = 6.dp
    val ctaIconSize: Dp = 22.dp
    val badgeHorizontalPadding: Dp = 6.dp
    val badgeVerticalPadding: Dp = 2.dp
    const val BADGE_BACKGROUND_ALPHA: Float = 0.15f

    const val ADD_HOP_SUCCESS_MS = 1_500L
}

@Composable
internal fun ResultsContent(
    sections: PickerSections,
    filter: AddHopFilter,
    query: String,
    nextHopNumber: Int,
    roomsWouldMatch: Boolean,
    onTap: (PickerNode) -> Unit,
) {
    if (sections.isEmpty) {
        EmptyResults(filter = filter, query = query, roomsWouldMatch = roomsWouldMatch)
        return
    }
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        section(R.string.contacts_path_edit_sections_recent, sections.recent, nextHopNumber, onTap)
        section(R.string.contacts_path_edit_sections_favorites, sections.favorites, nextHopNumber, onTap)
        section(R.string.contacts_path_edit_sections_contacts, sections.contacts, nextHopNumber, onTap)
        section(R.string.contacts_path_edit_sections_discovered, sections.discovered, nextHopNumber, onTap)
        section(R.string.contacts_path_edit_sections_rooms, sections.rooms, nextHopNumber, onTap)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun LazyListScope.section(
    @StringRes title: Int,
    nodes: List<PickerNode>,
    nextHopNumber: Int,
    onTap: (PickerNode) -> Unit,
) {
    preferenceHubSegmentedItems(
        items = nodes,
        key = { _, node -> "$title:${node.id}" },
        contentType = { _, _ -> "picker-node" },
        sectionKey = title,
        title = { stringResource(title) },
    ) { _, node, shapes, colors, itemModifier ->
        PickerRow(
            node = node,
            nextHopNumber = nextHopNumber,
            shapes = shapes,
            colors = colors,
            modifier = itemModifier,
            onTap = { onTap(node) },
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PickerRow(
    node: PickerNode,
    nextHopNumber: Int,
    shapes: ListItemShapes,
    colors: ListItemColors,
    modifier: Modifier = Modifier,
    onTap: () -> Unit,
) {
    val addLabel = stringResource(
        R.string.contacts_path_edit_add_to_path_as_hop,
        node.displayName,
        nextHopNumber,
    )
    var showSuccess by remember(node.id) { mutableStateOf(false) }
    var successJob by remember(node.id) { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    SegmentedListItem(
        onClick = {
            haptics.tap()
            onTap()
            showSuccess = true
            successJob?.cancel()
            successJob = scope.launch {
                delay(PathEditMetrics.ADD_HOP_SUCCESS_MS)
                showSuccess = false
            }
        },
        shapes = shapes,
        colors = colors,
        supportingContent = {
            Text(
                text = node.publicKeyHex,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            Icon(
                painter = painterResource(if (showSuccess) AppIcons.CheckCircle else AppIcons.AddCircle),
                contentDescription = null,
                modifier = Modifier.size(PathEditMetrics.ctaIconSize),
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        modifier = modifier
            .heightIn(min = PathEditMetrics.tapTarget)
            .semantics(mergeDescendants = true) { contentDescription = addLabel },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(PathEditMetrics.badgeSpacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                node.displayName,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (node.isFavorite) {
                Icon(
                    painter = painterResource(AppIcons.Star),
                    contentDescription = null,
                    modifier = Modifier.size(FAVORITE_STAR_DP.dp),
                    tint = FAVORITE_STAR_ROLE.tint(),
                )
            }
            if (node.isDiscovered) {
                NodeKindBadge(
                    stringResource(R.string.contacts_node_kind_discovered),
                    MaterialTheme.colorScheme.primary,
                )
            }
            if (node.isRoom) {
                NodeKindBadge(
                    stringResource(R.string.contacts_node_kind_room),
                    MaterialTheme.colorScheme.tertiary,
                )
            }
        }
    }
}

@Composable
private fun EmptyResults(filter: AddHopFilter, query: String, roomsWouldMatch: Boolean) {
    val title: String
    val description: String
    when {
        query.isNotEmpty() -> {
            title = stringResource(R.string.contacts_path_edit_no_repeaters_title)
            description = stringResource(
                if (filter != AddHopFilter.ALL && roomsWouldMatch) {
                    R.string.contacts_path_edit_search_no_matches_description_with_rooms_hint
                } else {
                    R.string.contacts_path_edit_search_no_matches_description
                },
            )
        }
        filter == AddHopFilter.FAVORITES -> {
            title = stringResource(R.string.contacts_path_edit_no_favorites_title)
            description = stringResource(R.string.contacts_path_edit_no_favorites_description)
        }
        filter == AddHopFilter.RECENT -> {
            title = stringResource(R.string.contacts_path_edit_no_recent_title)
            description = stringResource(R.string.contacts_path_edit_no_recent_description)
        }
        else -> {
            title = stringResource(R.string.contacts_path_edit_no_repeaters_title)
            description = stringResource(R.string.contacts_path_edit_no_repeaters_description)
        }
    }
    CenteredMessage(
        title = title,
        description = description,
        icon = addHopEmptyIcon(query),
    )
}

@Composable
internal fun MaxHopsUnavailable(hopLimit: Int) {
    CenteredMessage(
        title = stringResource(R.string.contacts_path_edit_max_hops_reached),
        description = stringResource(R.string.contacts_path_edit_max_hops_description, hopLimit),
        icon = ADD_HOP_MAX_HOPS_ICON,
    )
}

@Composable
private fun CenteredMessage(title: String, description: String, @DrawableRes icon: Int) {
    Column(
        modifier = Modifier.fillMaxSize().padding(PathEditMetrics.rowInset),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
        )
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(
            description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@DrawableRes
internal fun addHopEmptyIcon(query: String): Int = if (query.isNotEmpty()) AppIcons.Search else PATH_EDIT_EMPTY_ICON

internal val ADD_HOP_MAX_HOPS_ICON get() = PATH_EDIT_PATH_FULL_ICON

internal fun addHopBannerAnnouncement(
    pathSize: Int,
    hopLimit: Int?,
    positionAppendTemplate: String,
    maxHopsReached: String,
): String {
    val isFull = hopLimit != null && pathSize >= hopLimit
    return if (isFull) {
        maxHopsReached
    } else {
        formatTemplate(positionAppendTemplate, listOf(pathSize + 1))
    }
}

private const val FAVORITE_STAR_DP = 12

val PATH_EDIT_EMPTY_ICON get() = AppIcons.CellTowerOff
