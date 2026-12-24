package one.meshcore.settings.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.launch
import one.meshcore.channel.RegionDiscoverUiResult
import one.meshcore.core.resources.R
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import one.meshcore.remotenode.MAX_REGION_NAME_BYTES
import one.meshcore.remotenode.RegionNameValidator
import one.meshcore.remotenode.isPrivateRegion
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.AppSearchField
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.OptionalNestedScaffold
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubTopPadding
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.expressiveListItem
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubSegmentedItems

@Composable
fun RegionManagementScreen(
    knownRegions: List<String>,
    onBack: () -> Unit,
    onRemoveRegion: suspend (String) -> Unit,
    onAddRegion: suspend (String) -> Unit,
    onDiscover: suspend () -> RegionDiscoverUiResult,
    discoverMessage: suspend (RegionDiscoverUiResult) -> String?,
    modifier: Modifier = Modifier,
    showAppBar: Boolean = true,
) {
    val scope = rememberCoroutineScope()
    val commitScope = rememberCoroutineScope()
    var isDiscovering by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var discoveredForSelection by remember { mutableStateOf<List<String>?>(null) }
    val invalidNameMessage = stringResource(R.string.chats_channel_info_region_invalid_name)
    val tooLongMessage = stringResource(
        R.string.chats_channel_info_region_name_too_long,
        MAX_REGION_NAME_BYTES,
    )
    val duplicateMessage = stringResource(R.string.chats_channel_info_region_duplicate)
    var showAddDialog by remember { mutableStateOf(false) }
    var newRegionName by remember { mutableStateOf("") }
    var validationMessage by remember { mutableStateOf<String?>(null) }
    var displayedRegions by remember(knownRegions) { mutableStateOf(knownRegions) }
    val sortedRegions = remember(displayedRegions) { displayedRegions.sorted() }
    var searchText by remember { mutableStateOf("") }
    val visibleRegions = remember(sortedRegions, searchText) {
        filteredKnownRegions(sortedRegions, searchText)
    }
    val showSearch = regionManagementSearchEnabled(sortedRegions.size)

    suspend fun persistAndDisplayRegion(region: String) {
        onAddRegion(region)
        displayedRegions = regionManagementRegionsAfterAdd(displayedRegions, region)
    }

    suspend fun removeAndHideRegion(region: String) {
        onRemoveRegion(region)
        displayedRegions = regionManagementRegionsAfterRemove(displayedRegions, region)
    }

    fun submitNewRegion() {
        val error = RegionNameValidator.validate(newRegionName, existingRegions = sortedRegions)
        if (error != null) {
            validationMessage = regionValidationMessage(
                error = error,
                invalidNameMessage = invalidNameMessage,
                tooLongMessage = tooLongMessage,
                duplicateMessage = duplicateMessage,
            )
            return
        }
        val trimmed = newRegionName.trim()
        showAddDialog = false
        commitScope.launch { persistAndDisplayRegion(trimmed) }
    }

    discoveredForSelection?.let { discovered ->
        val dismissDiscovery = { discoveredForSelection = null }
        val nestedBackState = rememberNavigationEventState(NavigationEventInfo.None)
        NavigationBackHandler(
            state = nestedBackState,
            isBackEnabled = true,
            onBackCompleted = dismissDiscovery,
        )
        RegionDiscoveryHost(
            discovered = discovered,
            showAppBar = showAppBar,
            modifier = modifier,
            onAdd = { selectedRegions ->
                commitScope.launch { selectedRegions.forEach { persistAndDisplayRegion(it) } }
            },
            onDismiss = dismissDiscovery,
        )
        return
    }

    val actions: @Composable () -> Unit = {
        Column {
            PreferenceHubSegmentedGroup(
                modifier = Modifier.padding(top = PreferenceHubSectionGap),
            ) {
                if (isDiscovering || statusMessage != null) {
                    row {
                        RegionDiscoverStatusRow(
                            isDiscovering = isDiscovering,
                            statusMessage = statusMessage,
                        )
                    }
                }
                val discoverEnabled = !isDiscovering
                row {
                    ListItem(
                        leadingContent = {
                            Icon(
                                painter = painterResource(AppIcons.Sensors),
                                contentDescription = null,
                                tint = gatedContentColor(discoverEnabled, LocalContentColor.current),
                            )
                        },
                        colors = regionManagementRowColors(),
                        modifier = Modifier.fillMaxWidth().clickable(enabled = discoverEnabled) {
                            isDiscovering = true
                            statusMessage = null
                            scope.launch {
                                try {
                                    val result = onDiscover()
                                    val newRegions =
                                        (result as? RegionDiscoverUiResult.Completed)?.newRegions.orEmpty()
                                    val outcome = regionDiscoverOutcome(newRegions) { discoverMessage(result) }
                                    discoveredForSelection = outcome.regionsToSelect
                                    statusMessage = outcome.statusMessage
                                } finally {
                                    isDiscovering = false
                                }
                            }
                        },
                    ) {
                        enabledContentHeadline(
                            text = stringResource(R.string.chats_channel_info_region_discover),
                            enabled = discoverEnabled,
                        )
                    }
                }
                row {
                    ListItem(
                        leadingContent = { Icon(painter = painterResource(AppIcons.Add), contentDescription = null) },
                        colors = regionManagementRowColors(),
                        modifier = Modifier.fillMaxWidth().clickable {
                            newRegionName = ""
                            validationMessage = null
                            showAddDialog = true
                        },
                    ) {
                        Text(stringResource(R.string.chats_channel_info_region_add_manually))
                    }
                }
            }
            PreferenceHubFooter(invalidNameMessage)
        }
    }
    val body: @Composable (PaddingValues) -> Unit = { innerPadding ->
        RegionManagementBody(
            sortedRegions = sortedRegions,
            visibleRegions = visibleRegions,
            showSearch = showSearch,
            searchText = searchText,
            onSearchTextChange = { searchText = it },
            onRemoveRegion = { region -> commitScope.launch { removeAndHideRegion(region) } },
            actions = actions,
            innerPadding = innerPadding,
        )
    }
    OptionalNestedScaffold(
        showAppBar = showAppBar,
        title = stringResource(R.string.chats_channel_info_region_manage),
        onBack = onBack,
        modifier = modifier,
        content = body,
    )

    if (showAddDialog) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = {
                showAddDialog = false
                validationMessage = null
            },
            title = { Text(stringResource(R.string.chats_channel_info_region_add_region_title)) },
            text = {
                AppOutlinedTextField(
                    value = newRegionName,
                    onValueChange = {
                        newRegionName = it
                        validationMessage = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = {
                        Text(stringResource(R.string.chats_channel_info_region_add_region_placeholder))
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submitNewRegion() }),
                    isError = validationMessage != null,
                    supportingText = validationMessage?.let { message ->
                        {
                            Text(message)
                        }
                    },
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = ::submitNewRegion) {
                    Text(stringResource(R.string.chats_channel_info_region_add_selected))
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        showAddDialog = false
                        validationMessage = null
                    },
                ) {
                    Text(stringResource(R.string.localizable_common_cancel))
                }
            },
        )
    }
}

private fun regionValidationMessage(
    error: RegionNameValidator.ValidationError,
    invalidNameMessage: String,
    tooLongMessage: String,
    duplicateMessage: String,
): String? = when (error) {
    RegionNameValidator.ValidationError.Empty -> null
    RegionNameValidator.ValidationError.InvalidCharacters -> invalidNameMessage
    is RegionNameValidator.ValidationError.TooLong -> tooLongMessage
    RegionNameValidator.ValidationError.Duplicate -> duplicateMessage
}

@Composable
internal fun RegionManagementEmptyState(modifier: Modifier = Modifier) {
    Column(
        modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        Icon(
            painter = painterResource(REGION_MANAGEMENT_EMPTY_ICON),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
        )
        Text(
            text = stringResource(R.string.chats_channel_info_region_no_regions),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = stringResource(R.string.chats_channel_info_region_no_regions_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun KnownRegionRow(
    name: String,
    shapes: ListItemShapes,
    colors: ListItemColors,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val privateCaption = if (name.isPrivateRegion()) {
        stringResource(R.string.chats_channel_info_region_private)
    } else {
        null
    }
    Surface(
        modifier = modifier,
        shape = shapes.shape,
        color = colors.containerColor,
    ) {
        ListItem(
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (privateCaption != null) {
                        Text(
                            text = privateCaption,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    AppIconButton(
                        icon = AppIcons.Delete,
                        contentDescription = stringResource(R.string.chats_action_delete),
                        onClick = onRemove,
                    )
                }
            },
            colors = regionManagementRowColors(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(name) }
    }
}

@Composable
internal fun regionManagementRowColors() = ListItemDefaults.colors(containerColor = Color.Transparent)

internal val REGION_MANAGEMENT_EMPTY_ICON get() = AppIcons.Map

fun regionDiscoveryCoversHubChrome(parentShowsAppBar: Boolean): Boolean = !parentShowsAppBar

internal val REGION_DISCOVERING_PROGRESS_SIZE = 20.dp

internal const val REGION_MANAGEMENT_SEARCH_THRESHOLD = 15

internal fun regionManagementSearchEnabled(regionCount: Int): Boolean =
    regionCount >= REGION_MANAGEMENT_SEARCH_THRESHOLD

fun filteredKnownRegions(regions: List<String>, searchText: String): List<String> {
    val query = searchText.trim()
    if (query.isEmpty()) return regions
    return regions.filter { it.containsIgnoringCaseAndDiacritics(query) }
}

fun regionManagementRegionsAfterAdd(regions: List<String>, added: String): List<String> =
    (regions + added).distinct().sorted()

fun regionManagementRegionsAfterRemove(regions: List<String>, removed: String): List<String> =
    regions.filterNot { it == removed }.sorted()

@Composable
fun RegionDiscoverStatusRow(isDiscovering: Boolean, statusMessage: String?, contentEnabled: Boolean = true) {
    if (isDiscovering) {
        ListItem(
            trailingContent = {
                CircularProgressIndicator(
                    modifier = Modifier.size(REGION_DISCOVERING_PROGRESS_SIZE),
                    color = gatedContentColor(contentEnabled, ProgressIndicatorDefaults.circularColor),
                    strokeWidth = 2.dp,
                )
            },
            colors = regionManagementRowColors(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.chats_channel_info_region_discovering),
                color = gatedContentColor(contentEnabled, MaterialTheme.colorScheme.onSurfaceVariant),
            )
        }
    } else {
        statusMessage?.let { message ->
            ListItem(
                colors = regionManagementRowColors(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = gatedContentColor(contentEnabled, MaterialTheme.colorScheme.onSurfaceVariant),
                )
            }
        }
    }
}

@Composable
internal fun RegionDiscoveryHost(
    discovered: List<String>,
    showAppBar: Boolean,
    modifier: Modifier,
    onAdd: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val results: @Composable () -> Unit = {
        RegionDiscoveryResultsScreen(
            discoveredRegions = discovered,
            onAdd = onAdd,
            onBack = onDismiss,
            modifier = if (showAppBar) modifier else Modifier.fillMaxSize(),
        )
    }
    if (regionDiscoveryCoversHubChrome(showAppBar)) {
        ShellCoverDialog(onDismiss = onDismiss) { _ ->
            results()
        }
    } else {
        results()
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RegionManagementBody(
    sortedRegions: List<String>,
    visibleRegions: List<String>,
    showSearch: Boolean,
    searchText: String,
    onSearchTextChange: (String) -> Unit,
    onRemoveRegion: (String) -> Unit,
    actions: @Composable () -> Unit,
    innerPadding: PaddingValues,
) {
    if (sortedRegions.isEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(top = PreferenceHubTopPadding, bottom = 24.dp),
        ) {
            RegionManagementEmptyState(Modifier.weight(1f).fillMaxWidth())
            actions()
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(top = PreferenceHubTopPadding, bottom = 24.dp),
        ) {
            if (showSearch) {
                AppSearchField(
                    value = searchText,
                    onValueChange = onSearchTextChange,
                    placeholder = stringResource(R.string.android_localizable_common_search),
                )
            }
            if (visibleRegions.isEmpty()) {
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Search),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
                    )
                    Text(
                        text = stringResource(R.string.contacts_list_empty_search_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            } else {
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    preferenceHubSegmentedItems(
                        items = visibleRegions,
                        key = { _, region -> region },
                        contentType = { _, _ -> "known-region" },
                        sectionKey = "known-regions",
                    ) { _, region, shapes, colors, itemModifier ->
                        KnownRegionRow(
                            name = region,
                            shapes = shapes,
                            colors = colors,
                            modifier = itemModifier,
                            onRemove = { onRemoveRegion(region) },
                        )
                    }
                }
            }
            actions()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RegionDiscoveryResultsScreen(
    discoveredRegions: List<String>,
    onAdd: (List<String>) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sortedRegions = remember(discoveredRegions) { discoveredRegions.sorted() }
    var selected by remember(discoveredRegions) { mutableStateOf(discoveredRegions.toSet()) }

    Scaffold(
        modifier = modifier,
        topBar = {
            AppNestedTopBar(
                title = stringResource(R.string.chats_channel_info_region_discover),
                onBack = onBack,
            )
        },
    ) { innerPadding ->
        Column(Modifier.fillMaxSize().padding(innerPadding)) {
            LazyColumn(Modifier.weight(1f)) {
                items(sortedRegions, key = { it }, contentType = { "discovered-region" }) { region ->
                    ListItem(
                        trailingContent = if (region.isPrivateRegion()) {
                            {
                                Text(
                                    text = stringResource(R.string.chats_channel_info_region_private),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        } else {
                            null
                        },
                        leadingContent = {
                            Checkbox(
                                checked = region in selected,
                                onCheckedChange = null,
                            )
                        },
                        modifier = expressiveListItem(
                            Modifier
                                .fillMaxWidth()
                                .toggleable(
                                    value = region in selected,
                                    role = Role.Checkbox,
                                    onValueChange = {
                                        selected = if (region in selected) selected - region else selected + region
                                    },
                                ),
                        ),
                    ) { Text(region) }
                }
            }
            Button(
                onClick = {
                    onAdd(selected.toList())
                    onBack()
                },
                enabled = selected.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(16.dp),
            ) {
                Text(stringResource(R.string.chats_channel_info_region_add_selected))
            }
        }
    }
}
