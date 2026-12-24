package one.meshcore.tools.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.metroViewModel
import one.meshcore.contact.collectContactUiReloads
import one.meshcore.core.resources.R
import one.meshcore.navigation.ToolSelection
import one.meshcore.pathedit.toPathEditDiscoveredNode
import one.meshcore.settings.RadioDeviceSnapshot
import one.meshcore.tools.LineOfSightViewModel
import one.meshcore.tools.NoiseFloorViewModel
import one.meshcore.tools.livemap.ui.LiveMapScreen
import one.meshcore.tools.noiseFloorFetcher
import one.meshcore.trace.InMemorySavedTracePathStore
import one.meshcore.trace.SavedTracePathStore
import one.meshcore.trace.TraceResult
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.LocalShellContentRole
import one.meshcore.ui.PlaceholderPane
import one.meshcore.ui.PreferenceHubList
import one.meshcore.ui.PreferenceHubSegmentedSection
import one.meshcore.ui.ShellContentRole
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubSegmentedColors

typealias TracePathRunner = suspend (pathBytes: ByteArray, hashSize: Int, flags: Int) -> TraceResult

typealias NodeDiscoverRunner = suspend (filter: Int, prefixOnly: Boolean) -> Long

@Composable
fun ToolsHubListScreen(modifier: Modifier = Modifier, viewModel: ToolsHubScreenViewModel = metroViewModel()) {
    val tool by viewModel.selectedTool.collectAsStateWithLifecycle()
    val connection by viewModel.connectionState.collectAsStateWithLifecycle()
    val isRadioReady = connection.isReady
    val contentRole = LocalShellContentRole.current
    val hubListState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    ToolsHubList(
        isRadioReady = isRadioReady,
        selectedTool = if (contentRole == ShellContentRole.WideList) tool else null,
        onSelectTool = viewModel::selectTool,
        listState = hubListState,
        modifier = modifier,
    )
}

@Composable
fun ToolsHubDetailScreen(
    tool: ToolSelection,
    modifier: Modifier = Modifier,
    viewModel: ToolsHubScreenViewModel = metroViewModel(),
) {
    val connection by viewModel.connectionState.collectAsStateWithLifecycle()
    val isRadioReady = connection.isReady
    val memoryFallback = remember { InMemorySavedTracePathStore() }
    val savedTraceStore = viewModel.savedTracePathStore ?: memoryFallback
    ToolDetailPane(
        tool = tool,
        viewModel = viewModel,
        isRadioReady = isRadioReady,
        savedTraceStore = savedTraceStore,
        onBack = { viewModel.selectTool(null) },
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ToolDetailPane(
    tool: ToolSelection,
    viewModel: ToolsHubScreenViewModel,
    isRadioReady: Boolean,
    savedTraceStore: SavedTracePathStore,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isOffline by viewModel.isOffline.collectAsStateWithLifecycle()
    val hideBack = LocalShellContentRole.current == ShellContentRole.WideDetail &&
        !tool.prefersCollapsedSidebar
    val detailOnBack: (() -> Unit)? = if (hideBack) null else onBack
    val discover = viewModel.sendNodeDiscover
    val traceWorkspace = viewModel.tracePathWorkspace
    val platformUiBridge = LocalActivityUiHost.current
    when {
        tool == ToolSelection.LINE_OF_SIGHT -> LineOfSightScreen(
            workspace = metroViewModel<LineOfSightViewModel>(),
            elevationService = viewModel.elevationService(),
            contactService = viewModel.contactService,
            radioId = viewModel.radioId,
            shareText = platformUiBridge::shareText,
            deviceFrequencyKHz = losSeedFrequencyKHz(viewModel.radioSnapshot()),
            preferences = viewModel.preferences,
            mapDisplayPreferences = viewModel.mapDisplayPreferences,
            isOffline = isOffline,
            locationService = viewModel.locationService,
            onBack = detailOnBack,
            modifier = modifier,
        )
        tool == ToolSelection.LIVE_MAP -> LiveMapScreen(
            onBack = detailOnBack,
            modifier = modifier,
        )
        tool == ToolSelection.RX_LOG -> {
            val service = viewModel.contactService()
            val store = viewModel.contactStore()
            val radio = viewModel.radioId()
            val nodeNames by produceState(
                emptyMap<String, String>(),
                service,
                store,
                radio,
                viewModel.contactListInvalidations,
            ) {
                suspend fun reload() {
                    value = one.meshcore.tools.buildRxLogNodeNames(
                        one.meshcore.chat.pathdetail.loadContacts(store, radio),
                    )
                }
                reload()
                collectContactUiReloads(service, viewModel.contactListInvalidations) { reload() }
            }
            RxLogScreen(
                store = viewModel.rxLogStore,
                radioId = viewModel.radioId,
                onBack = detailOnBack,
                localPublicKeyPrefix = viewModel.selfPublicKey(),
                nodeNames = nodeNames,
                isRadioReady = isRadioReady,
                preferences = viewModel.preferences,
                contactService = viewModel.contactService,
                fetchDiscoveredRepeaters = { targetRadio ->
                    viewModel.discoveredNodeStore()?.list(targetRadio).orEmpty()
                },
                localNodeName = viewModel.toolsCliDeviceName,
                nodeCoordinate = viewModel.deviceLocation,
                locationService = viewModel.locationService,
                mapDisplayPreferences = viewModel.mapDisplayPreferences,
                isOffline = isOffline,
                modifier = modifier,
            )
        }
        tool == ToolSelection.NODE_DISCOVERY && discover != null -> {
            NodeDiscoveryScreen(
                sendDiscover = discover,
                workspace = viewModel.nodeDiscoveryWorkspace,
                events = viewModel.meshEvents,
                contactService = viewModel.contactService,
                discoveredNodeStore = viewModel.discoveredNodeStore,
                radioId = viewModel.radioId,
                maxContacts = { viewModel.radioSnapshot()?.maxContacts },
                isRadioReady = isRadioReady,
                isRadioConnected = viewModel::isRadioConnected,
                onBack = detailOnBack,
                modifier = modifier,
            )
        }
        tool == ToolSelection.TRACE_PATH && traceWorkspace != null -> {
            TracePathScreen(
                runTrace = viewModel.runTracePath,
                isRadioReady = isRadioReady,
                workspace = traceWorkspace,
                deviceLocation = viewModel.deviceLocation,
                savedPathStore = savedTraceStore,
                radioId = viewModel.radioId,
                contactService = viewModel.contactService,
                radioSnapshot = viewModel.radioSnapshot,
                devicePathHashMode = { viewModel.toolsCliLocal?.invoke()?.deviceCapabilities()?.pathHashMode },
                discoveredNodes = { radio ->
                    viewModel.discoveredNodeStore()?.list(radio)?.map { it.toPathEditDiscoveredNode() } ?: emptyList()
                },
                recentHopsStore = viewModel.recentHopsStore,
                preferences = viewModel.preferences,
                mapDisplayPreferences = viewModel.mapDisplayPreferences,
                isOffline = isOffline,
                locationService = viewModel.locationService,
                onBack = onBack,
                modifier = modifier,
            )
        }
        else -> Scaffold(
            modifier = modifier,
            topBar = {
                AppNestedTopBar(
                    title = toolTitle(tool),
                    onBack = detailOnBack,
                )
            },
        ) { innerPadding ->
            ToolPaneContent(
                tool = tool,
                viewModel = viewModel,
                isRadioReady = isRadioReady,
                modifier = Modifier.padding(innerPadding),
            )
        }
    }
}

@Composable
private fun ToolPaneContent(
    tool: ToolSelection,
    viewModel: ToolsHubScreenViewModel,
    isRadioReady: Boolean,
    modifier: Modifier = Modifier,
) {
    when {
        toolPaneShowsDisconnectedPlaceholder(tool, isRadioReady) -> PlaceholderPane(
            title = stringResource(R.string.tools_cli_not_connected),
            subtitle = stringResource(R.string.tools_cli_not_connected_description),
            icon = toolsDisconnectedIcon(tool),
            modifier = modifier,
        )
        tool == ToolSelection.CLI -> ToolsCliScreen(
            deviceName = viewModel.toolsCliDeviceName(),
            fetchContacts = viewModel.toolsCliFetchContacts ?: { null },
            fetchChannels = viewModel.toolsCliFetchChannels ?: { null },
            remote = viewModel.toolsCliRemote?.invoke(),
            local = viewModel.toolsCliLocal?.invoke(),
            claimInitialKeyboardFocus = viewModel.claimCliInitialKeyboardFocus,
            terminalHost = viewModel.toolsCliTerminalHost,
            modifier = modifier,
        )
        tool == ToolSelection.NOISE_FLOOR -> NoiseFloorScreen(
            fetchReading = noiseFloorFetcher(isRadioReady, viewModel.fetchNoiseFloorReading),
            sessionOwner = viewModel.meshEvents(),
            radioId = viewModel.radioId(),
            workspace = metroViewModel<NoiseFloorViewModel>(),
            modifier = modifier,
        )
        else -> PlaceholderPane(
            title = toolTitle(tool),
            subtitle = stringResource(R.string.tools_select_tool),
            modifier = modifier,
        )
    }
}

internal fun losSeedFrequencyKHz(snapshot: RadioDeviceSnapshot?): Long? = snapshot?.frequencyKHz?.takeIf { it > 0 }

internal fun toolPaneShowsDisconnectedPlaceholder(tool: ToolSelection, isRadioReady: Boolean): Boolean =
    !isRadioReady && tool == ToolSelection.CLI

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ToolsHubList(
    isRadioReady: Boolean,
    selectedTool: ToolSelection?,
    onSelectTool: (ToolSelection?) -> Unit,
    listState: LazyListState,
    modifier: Modifier = Modifier,
) {
    PreferenceHubList(
        title = stringResource(R.string.tools_title),
        listState = listState,
        modifier = modifier,
    ) {
        item(key = "tools-section", contentType = "tools-section") {
            val tools = ToolSelection.entries
            val segmentedColors = preferenceHubSegmentedColors()
            PreferenceHubSegmentedSection {
                tools.forEachIndexed { index, entry ->
                    val needsRadioHint = entry.requiresRadio && !isRadioReady
                    SegmentedListItem(
                        selected = selectedTool == entry,
                        onClick = { onSelectTool(entry) },
                        shapes = ListItemDefaults.segmentedShapes(index = index, count = tools.size),
                        colors = segmentedColors,
                        supportingContent = {
                            Text(
                                text = if (needsRadioHint) {
                                    stringResource(R.string.android_tools_hub_requires_radio)
                                } else {
                                    toolSupporting(entry)
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        },
                        leadingContent = {
                            Icon(
                                painter = painterResource(toolIcon(entry)),
                                contentDescription = null,
                            )
                        },
                    ) {
                        Text(toolTitle(entry))
                    }
                }
            }
        }
    }
}

@Composable
internal fun toolTitle(tool: ToolSelection): String = when (tool) {
    ToolSelection.TRACE_PATH -> stringResource(R.string.tools_trace_path)
    ToolSelection.LINE_OF_SIGHT -> stringResource(R.string.tools_line_of_sight)
    ToolSelection.RX_LOG -> stringResource(R.string.tools_rx_log)
    ToolSelection.LIVE_MAP -> stringResource(R.string.tools_live_map_title)
    ToolSelection.NOISE_FLOOR -> stringResource(R.string.tools_noise_floor)
    ToolSelection.NODE_DISCOVERY -> stringResource(R.string.tools_node_discovery)
    ToolSelection.CLI -> stringResource(R.string.tools_cli)
}

@Composable
private fun toolSupporting(tool: ToolSelection): String = when (tool) {
    ToolSelection.TRACE_PATH -> stringResource(R.string.android_tools_hub_trace_path_subtitle)
    ToolSelection.LINE_OF_SIGHT -> stringResource(R.string.android_tools_hub_line_of_sight_subtitle)
    ToolSelection.RX_LOG -> stringResource(R.string.android_tools_hub_rx_log_subtitle)
    ToolSelection.LIVE_MAP -> stringResource(R.string.android_tools_hub_live_map_subtitle)
    ToolSelection.NOISE_FLOOR -> stringResource(R.string.android_tools_hub_noise_floor_subtitle)
    ToolSelection.NODE_DISCOVERY -> stringResource(R.string.android_tools_hub_node_discovery_subtitle)
    ToolSelection.CLI -> stringResource(R.string.android_tools_hub_cli_subtitle)
}

@DrawableRes
internal fun toolIcon(tool: ToolSelection): Int = when (tool) {
    ToolSelection.TRACE_PATH -> AppIcons.Timeline
    ToolSelection.LINE_OF_SIGHT -> AppIcons.Visibility
    ToolSelection.RX_LOG -> AppIcons.GraphicEq
    ToolSelection.LIVE_MAP -> AppIcons.Map
    ToolSelection.NOISE_FLOOR -> AppIcons.Sensors
    ToolSelection.NODE_DISCOVERY -> AppIcons.CellTower
    ToolSelection.CLI -> AppIcons.Terminal
}

@DrawableRes
internal fun toolsDisconnectedIcon(tool: ToolSelection): Int =
    if (tool == ToolSelection.CLI) AppIcons.Terminal else AppIcons.CellTowerOff
