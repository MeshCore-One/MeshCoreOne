package one.meshcore.tools.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow
import one.meshcore.avatar.AvatarCategory
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.contact.ContactService
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.contact.ui.DiscoveryAddTrailing
import one.meshcore.contact.ui.NodeAvatar
import one.meshcore.contact.ui.message
import one.meshcore.contact.ui.rememberContactServiceErrorText
import one.meshcore.core.resources.R
import one.meshcore.meshcore.DiscoverResponse
import one.meshcore.model.ContactNodeType
import one.meshcore.model.Uuid
import one.meshcore.tools.NodeDiscoveryFilter
import one.meshcore.tools.NodeDiscoveryResult
import one.meshcore.tools.NodeDiscoverySortOrder
import one.meshcore.tools.NodeDiscoveryState
import one.meshcore.tools.NodeDiscoveryViewModel
import one.meshcore.tools.NodeDiscoveryWorkspace
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.ConnectedToggleGroup
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.IconLeadEmptyColumn
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.rememberAppHaptics

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NodeDiscoveryScreen(
    sendDiscover: suspend (filter: Int, prefixOnly: Boolean) -> Long,
    events: () -> Flow<DiscoverResponse>?,
    contactService: () -> ContactService?,
    discoveredNodeStore: () -> DiscoveredNodeStore?,
    radioId: () -> Uuid?,
    maxContacts: () -> Int? = { null },
    isRadioReady: Boolean,
    isRadioConnected: () -> Boolean = { false },
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    workspace: NodeDiscoveryWorkspace? = null,
) {
    val scanFailedMessage = stringResource(R.string.tools_node_discovery_error_title)
    val unknownNodeLabel = stringResource(R.string.tools_node_discovery_unknown_node)
    val contactErrorText = rememberContactServiceErrorText()
    val notConnectedRepeaters = stringResource(
        R.string.tools_node_discovery_not_connected_description,
        filterTitle(NodeDiscoveryFilter.REPEATERS),
    )
    val notConnectedSensors = stringResource(
        R.string.tools_node_discovery_not_connected_description,
        filterTitle(NodeDiscoveryFilter.SENSORS),
    )
    val notConnectedMessages = mapOf(
        NodeDiscoveryFilter.REPEATERS to notConnectedRepeaters,
        NodeDiscoveryFilter.SENSORS to notConnectedSensors,
    )
    val viewModel = rememberNodeDiscoveryModel(
        dependencies = NodeDiscoveryViewModel.Dependencies(
            sendDiscover = sendDiscover, events = events, contactService = contactService,
            discoveredNodeStore = discoveredNodeStore, radioId = radioId,
            isRadioConnected = isRadioConnected, maxContacts = maxContacts,
            notConnectedMessage = { notConnectedMessages.getValue(it) },
            scanFailedMessage = { scanFailedMessage }, unknownNodeLabel = { unknownNodeLabel },
            errorText = contactErrorText,
        ),
        workspace = workspace,
        isRadioReady = isRadioReady,
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    val actions = nodeDiscoveryActions(scope, viewModel, workspace, haptics::success)
    var sortMenuOpen by remember { mutableStateOf(false) }

    var wasScanning by remember { mutableStateOf(false) }
    LaunchedEffect(state.isScanning) {
        when (
            nodeDiscoveryScanHaptic(
                wasScanning = wasScanning,
                isScanning = state.isScanning,
                hasResults = state.sortedResults.isNotEmpty(),
            )
        ) {
            NodeDiscoveryScanHaptic.TAP -> haptics.tap()
            NodeDiscoveryScanHaptic.SUCCESS -> haptics.success()
            NodeDiscoveryScanHaptic.WARNING -> haptics.warning()
            null -> Unit
        }
        wasScanning = state.isScanning
    }
    var previousAdded by remember { mutableStateOf(state.addedPublicKeyHexes) }
    LaunchedEffect(state.addedPublicKeyHexes) {
        if (workspace != null && (state.addedPublicKeyHexes - previousAdded).isNotEmpty()) haptics.success()
        previousAdded = state.addedPublicKeyHexes
    }
    LaunchedEffect(state.errorMessage, state.addError) {
        if (state.errorMessage != null || state.addError != null) haptics.failure()
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            AppNestedTopBar(
                title = stringResource(R.string.tools_node_discovery),
                onBack = onBack,
                actions = {
                    Box {
                        val sortMenuLabel = stringResource(R.string.tools_node_discovery_sort_menu)
                        val sortMenuHint = stringResource(R.string.tools_node_discovery_sort_menu_hint)
                        AppIconButton(
                            icon = AppIcons.Sort,
                            contentDescription = sortMenuLabel,
                            onClick = { sortMenuOpen = true },
                            modifier = Modifier.semantics {
                                stateDescription = sortMenuHint
                            },
                        )
                        DropdownMenu(
                            expanded = sortMenuOpen,
                            onDismissRequest = { sortMenuOpen = false },
                        ) {
                            McMenuItem(
                                text = stringResource(R.string.tools_node_discovery_sort_signal),
                                leadingIcon = AppIcons.Sensors,
                                selected = state.sortOrder == NodeDiscoverySortOrder.SNR,
                                onClick = {
                                    viewModel.setSortOrder(NodeDiscoverySortOrder.SNR)
                                    sortMenuOpen = false
                                },
                            )
                            McMenuItem(
                                text = stringResource(R.string.tools_node_discovery_sort_name),
                                leadingIcon = AppIcons.Sort,
                                selected = state.sortOrder == NodeDiscoverySortOrder.NAME,
                                onClick = {
                                    viewModel.setSortOrder(NodeDiscoverySortOrder.NAME)
                                    sortMenuOpen = false
                                },
                            )
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (!isRadioReady) {
                EmptyBlock(
                    title = stringResource(R.string.tools_rx_log_not_connected),
                    description = stringResource(
                        R.string.tools_node_discovery_not_connected_description,
                        filterTitle(state.filter),
                    ),
                    icon = AppIcons.CellTowerOff,
                )
                return@Column
            }

            DiscoveryResults(
                state = state,
                onFilterSelect = viewModel::setFilter,
                onAdd = actions.add,
            )

            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            ) {
                if (state.isScanning) {
                    Button(
                        onClick = actions.stop,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        FilledButtonProgress()
                        Text(stringResource(R.string.tools_node_discovery_stop_button))
                    }
                } else {
                    Button(
                        onClick = actions.scan,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            stringResource(
                                R.string.tools_node_discovery_scan_button,
                                filterTitle(state.filter),
                            ),
                        )
                    }
                }
            }
        }
    }
    val addErrorText = state.addError?.message()
    val errorText = addErrorText ?: state.errorMessage
    errorText?.let { message ->
        ThreadErrorDialog(
            message = message,
            onDismiss = viewModel::clearError,
            dialogTitle = stringResource(R.string.tools_node_discovery_error_title),
        )
    }
}

@Composable
internal fun ColumnScope.DiscoveryResults(
    state: NodeDiscoveryState,
    onFilterSelect: (NodeDiscoveryFilter) -> Unit,
    onAdd: (NodeDiscoveryResult) -> Unit,
) {
    when {
        !state.hasScannedOnce && !state.isScanning && state.sortedResults.isEmpty() -> {
            FilterRow(
                selected = state.filter,
                enabled = !state.isScanning,
                onSelect = onFilterSelect,
            )
            EmptyBlock(
                title = stringResource(
                    R.string.tools_node_discovery_scan_prompt,
                    filterTitle(state.filter),
                ),
                description = scanPromptDescription(state.filter),
                icon = AppIcons.Search,
            )
        }
        state.hasScannedOnce && !state.isScanning && state.sortedResults.isEmpty() -> {
            FilterRow(
                selected = state.filter,
                enabled = !state.isScanning,
                onSelect = onFilterSelect,
            )
            EmptyBlock(
                title = stringResource(
                    R.string.tools_node_discovery_no_results,
                    filterTitle(state.filter),
                ),
                description = stringResource(
                    R.string.tools_node_discovery_no_results_description,
                    filterTitle(state.filter),
                ),
                icon = AppIcons.Search,
            )
        }
        else ->
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                item(key = "filter-row", contentType = "filter-row") {
                    FilterRow(
                        selected = state.filter,
                        enabled = !state.isScanning,
                        onSelect = onFilterSelect,
                    )
                }
                items(
                    items = state.sortedResults,
                    key = { it.publicKeyHex + it.scanFilter.name },
                    contentType = { "discovery-hit" },
                ) { row ->
                    DiscoveryHitRow(
                        result = row,
                        isAdded = state.isAdded(row),
                        isAdding = state.addingPublicKeyHex == row.publicKeyHex,
                        onAdd = when (ContactNodeType.fromRaw(row.nodeType)) {
                            ContactNodeType.Chat,
                            ContactNodeType.Repeater,
                            ContactNodeType.Room,
                            ContactNodeType.Sensor,
                            -> {
                                { onAdd(row) }
                            }
                            is ContactNodeType.Unknown -> null
                        },
                    )
                }
            }
    }
}

@Composable
private fun FilterRow(selected: NodeDiscoveryFilter, enabled: Boolean, onSelect: (NodeDiscoveryFilter) -> Unit) {
    ConnectedToggleGroup(
        items = NodeDiscoveryFilter.entries,
        selected = selected,
        onSelect = onSelect,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        label = { filterTitle(it) },
    )
}

@Composable
internal fun filterTitle(filter: NodeDiscoveryFilter): String = when (filter) {
    NodeDiscoveryFilter.REPEATERS -> stringResource(R.string.tools_node_discovery_repeaters)
    NodeDiscoveryFilter.SENSORS -> stringResource(R.string.tools_node_discovery_sensors)
}

@Composable
internal fun DiscoveryHitRow(result: NodeDiscoveryResult, isAdded: Boolean, isAdding: Boolean, onAdd: (() -> Unit)?) {
    val typeLabel = when (result.scanFilter) {
        NodeDiscoveryFilter.REPEATERS -> stringResource(R.string.tools_node_discovery_type_repeater)
        NodeDiscoveryFilter.SENSORS -> stringResource(R.string.tools_node_discovery_type_sensor)
    }
    val downSnr = stringResource(
        R.string.tools_node_discovery_snr_down,
        formatOneDecimal(result.snr),
    )
    val upSnr = stringResource(
        R.string.tools_node_discovery_snr_up,
        formatOneDecimal(result.snrIn),
    )
    val rssi = stringResource(
        R.string.tools_node_discovery_rssi,
        result.rssi.toString(),
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = DISCOVERY_HIT_HORIZONTAL_PADDING, vertical = DISCOVERY_HIT_VERTICAL_PADDING),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DISCOVERY_HIT_SLOT_GAP),
    ) {
        DiscoveryHitAvatar(result.scanFilter)
        Column(Modifier.weight(1f)) {
            Text(
                text = result.name,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(DISCOVERY_HIT_NAME_GAP))
            Text(
                text = result.publicKeyHex,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
            Spacer(Modifier.height(DISCOVERY_HIT_TYPE_GAP))
            Text(
                text = buildAnnotatedString {
                    withStyle(MaterialTheme.typography.bodySmall.toSpanStyle()) {
                        append(typeLabel)
                        append(DISCOVERY_HIT_METRICS_SEPARATOR)
                    }
                    withStyle(MaterialTheme.typography.labelSmall.toSpanStyle()) {
                        append(downSnr)
                        append(DISCOVERY_HIT_SNR_SEPARATOR)
                        append(upSnr)
                        append(DISCOVERY_HIT_METRICS_SEPARATOR)
                        append(rssi)
                    }
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DiscoveryAddTrailing(isAdded = isAdded, isAdding = isAdding, onAdd = onAdd)
    }
}

@Composable
private fun DiscoveryHitAvatar(filter: NodeDiscoveryFilter) {
    when (filter) {
        NodeDiscoveryFilter.REPEATERS -> NodeAvatar(AvatarCategory.REPEATER, DISCOVERY_HIT_AVATAR_SIZE)
        NodeDiscoveryFilter.SENSORS -> Box(
            modifier = Modifier
                .size(DISCOVERY_HIT_AVATAR_SIZE)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(AppIcons.Sensors),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun ColumnScope.EmptyBlock(title: String, description: String, @DrawableRes icon: Int) {
    Box(
        Modifier
            .fillMaxWidth()
            .weight(1f)
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        IconLeadEmptyColumn(
            title = title,
            description = description,
            icon = icon,
            textAlign = TextAlign.Center,
        )
    }
}

private val DISCOVERY_HIT_AVATAR_SIZE = 40.dp
private val DISCOVERY_HIT_HORIZONTAL_PADDING = 16.dp
private val DISCOVERY_HIT_VERTICAL_PADDING = 12.dp
private val DISCOVERY_HIT_SLOT_GAP = 16.dp
private val DISCOVERY_HIT_NAME_GAP = 2.dp
private val DISCOVERY_HIT_TYPE_GAP = 2.dp
private const val DISCOVERY_HIT_METRICS_SEPARATOR = " · "
private const val DISCOVERY_HIT_SNR_SEPARATOR = " "

private const val ONE_DECIMAL_SCALE = 10.0

private fun formatOneDecimal(value: Double): String {
    val scaled = kotlin.math.round(value * ONE_DECIMAL_SCALE) / ONE_DECIMAL_SCALE
    return scaled.toString()
}

@Composable
private fun scanPromptDescription(filter: NodeDiscoveryFilter): String {
    val description =
        stringResource(R.string.tools_node_discovery_scan_prompt_description, filterTitle(filter))
    if (filter != NodeDiscoveryFilter.REPEATERS) return description
    return description + "\n\n" + stringResource(R.string.tools_node_discovery_hidden_repeaters_note)
}
