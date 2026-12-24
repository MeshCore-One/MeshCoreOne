package one.meshcore.tools.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import one.meshcore.backup.SavedTracePathDto
import one.meshcore.core.resources.R
import one.meshcore.di.AppClock
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.remotenode.FixedRoundingMode
import one.meshcore.remotenode.formatFixed
import one.meshcore.rf.ProfileSample
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.tools.NodeDiscoveryViewModel
import one.meshcore.tools.NodeDiscoveryWorkspace
import one.meshcore.tools.RxLogPayloadType
import one.meshcore.tools.TracePathWorkspace
import one.meshcore.tools.loadSavedPath
import one.meshcore.tools.publishSavedPaths
import one.meshcore.tools.resolveHashLabel
import one.meshcore.trace.HopSnrStats
import one.meshcore.trace.RttTrend
import one.meshcore.trace.SavedTracePathStore
import one.meshcore.trace.TraceHop
import one.meshcore.ui.PossibleMatchMarker
import one.meshcore.ui.ShellCoverScaffold
import one.meshcore.ui.SignalChromeRole
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.rememberMinuteTickSeconds
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@Composable
fun SavedPathsListOverlayHost(onDismiss: () -> Unit, viewModel: SavedTracePathsOverlayViewModel = metroViewModel()) {
    val scope = rememberCoroutineScope()
    val nowSeconds by rememberMinuteTickSeconds()
    val loadFailedMessage = stringResource(R.string.tools_saved_paths_load_failed)
    val renameFailedMessage = stringResource(R.string.tools_saved_paths_rename_failed)
    val deleteFailedMessage = stringResource(R.string.tools_saved_paths_delete_failed)
    val model = viewModel.tracePathWorkspace.currentModel
    var paths by remember(model) { mutableStateOf(model?.state?.value?.savedPaths.orEmpty()) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var renamePath by remember { mutableStateOf<SavedTracePathDto?>(null) }
    var renameDraft by remember { mutableStateOf<String?>(null) }
    var deleteConfirm by remember { mutableStateOf<SavedTracePathDto?>(null) }

    LaunchedEffect(viewModel) {
        reloadTracePathScreenSaved(
            store = viewModel.savedPathStore,
            radio = viewModel.currentRadioId(),
            onLoaded = { loaded ->
                paths = loaded
                model?.let { it.publishSavedPaths(it.owner(), loaded) }
            },
            onFailed = { errorMessage = loadFailedMessage },
        )
    }

    SavedPathsListOverlayScaffold(
        paths = paths,
        nowSeconds = nowSeconds,
        onDismiss = onDismiss,
        onSelect = { path ->
            model?.loadSavedPath(path.pathBytes, path.hashSize)
            onDismiss()
        },
        onRename = { path ->
            renamePath = path
            renameDraft = path.name
        },
        onDelete = { deleteConfirm = it },
    )
    TracePathRenameCover(
        renameDraft = renameDraft,
        renamePath = renamePath,
        onRenameDraft = { renameDraft = it },
        onRenamePath = { renamePath = it },
        savedPathStore = viewModel.savedPathStore,
        scope = scope,
        detailPath = null,
        onDetailPath = {},
        onSavedPaths = { updated ->
            paths = updated
            model?.let { it.publishSavedPaths(it.owner(), updated) }
        },
        onError = { errorMessage = it },
        loadFailedMessage = loadFailedMessage,
        renameFailedMessage = renameFailedMessage,
        radioId = viewModel::currentRadioId,
        isCurrentOwner = { true },
    )
    TracePathDeleteCover(
        deleteConfirm = deleteConfirm,
        onDismissDelete = { deleteConfirm = null },
        savedPathStore = viewModel.savedPathStore,
        scope = scope,
        radioId = viewModel::currentRadioId,
        isCurrentOwner = { true },
        onSavedPaths = { updated ->
            paths = updated
            model?.let { it.publishSavedPaths(it.owner(), updated) }
        },
        onError = { errorMessage = it },
        onDetailPath = {},
        loadFailedMessage = loadFailedMessage,
        deleteFailedMessage = deleteFailedMessage,
    )
    TracePathErrorCover(
        errorMessage = errorMessage,
        loadFailedMessage = loadFailedMessage,
        renameFailedMessage = renameFailedMessage,
        deleteFailedMessage = deleteFailedMessage,
        onDismiss = { errorMessage = null },
    )
}

@Composable
fun SavedPathDetailOverlayHost(
    pathId: String,
    onDismiss: () -> Unit,
    viewModel: SavedTracePathsOverlayViewModel = metroViewModel(),
) {
    val scope = rememberCoroutineScope()
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val loadFailedMessage = stringResource(R.string.tools_saved_paths_load_failed)
    val renameFailedMessage = stringResource(R.string.tools_saved_paths_rename_failed)
    val deleteFailedMessage = stringResource(R.string.tools_saved_paths_delete_failed)
    val model = viewModel.tracePathWorkspace.currentModel
    var detailPath by remember(pathId, model) {
        mutableStateOf(model?.state?.value?.savedPaths?.firstOrNull { it.id.value == pathId })
    }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var renamePath by remember { mutableStateOf<SavedTracePathDto?>(null) }
    var renameDraft by remember { mutableStateOf<String?>(null) }
    var deleteConfirm by remember { mutableStateOf<SavedTracePathDto?>(null) }

    LaunchedEffect(pathId, viewModel) {
        val targetId = Uuid.normalized(pathId)
        val radio = viewModel.currentRadioId()
        if (radio != null) {
            var found: SavedTracePathDto? = null
            reloadTracePathScreenSaved(
                store = viewModel.savedPathStore,
                radio = radio,
                onLoaded = { loaded ->
                    model?.let { m -> m.publishSavedPaths(m.owner(), loaded) }
                    found = loaded.firstOrNull { path -> path.id == targetId }
                },
                onFailed = { errorMessage = loadFailedMessage },
            )
            detailPath = found
        }
        if (detailPath == null) currentOnDismiss()
    }

    val path = detailPath
    if (path == null) {
        ShellCoverScaffold(onDismiss = onDismiss, title = "") { _ ->
            Box(Modifier.fillMaxSize())
        }
        return
    }
    SavedPathDetailOverlayScaffold(
        path = path,
        onDismiss = onDismiss,
        onLoad = {
            model?.loadSavedPath(path.pathBytes, path.hashSize)
            onDismiss()
        },
        onRename = {
            renamePath = path
            renameDraft = path.name
        },
        onDelete = { deleteConfirm = path },
    )
    TracePathRenameCover(
        renameDraft = renameDraft,
        renamePath = renamePath,
        onRenameDraft = { renameDraft = it },
        onRenamePath = { renamePath = it },
        savedPathStore = viewModel.savedPathStore,
        scope = scope,
        detailPath = path,
        onDetailPath = { updated -> if (updated != null) detailPath = updated },
        onSavedPaths = { updated -> model?.let { it.publishSavedPaths(it.owner(), updated) } },
        onError = { errorMessage = it },
        loadFailedMessage = loadFailedMessage,
        renameFailedMessage = renameFailedMessage,
        radioId = viewModel::currentRadioId,
        isCurrentOwner = { true },
    )
    TracePathDeleteCover(
        deleteConfirm = deleteConfirm,
        onDismissDelete = { deleteConfirm = null },
        savedPathStore = viewModel.savedPathStore,
        scope = scope,
        radioId = viewModel::currentRadioId,
        isCurrentOwner = { true },
        onSavedPaths = { updated -> model?.let { it.publishSavedPaths(it.owner(), updated) } },
        onError = { errorMessage = it },
        onDetailPath = { updated ->
            detailPath = updated
            if (updated == null) onDismiss()
        },
        loadFailedMessage = loadFailedMessage,
        deleteFailedMessage = deleteFailedMessage,
    )
    TracePathErrorCover(
        errorMessage = errorMessage,
        loadFailedMessage = loadFailedMessage,
        renameFailedMessage = renameFailedMessage,
        deleteFailedMessage = deleteFailedMessage,
        onDismiss = { errorMessage = null },
    )
}

@ContributesIntoMap(AppScope::class)
@ViewModelKey
@Inject
class SavedTracePathsOverlayViewModel(
    val savedPathStore: SavedTracePathStore,
    val tracePathWorkspace: TracePathWorkspace,
    private val activePartition: ActivePartitionTracker,
    private val clock: AppClock,
) : ViewModel() {
    fun currentRadioId(): Uuid? = activePartition.currentRadioId()

    fun nowSeconds(): Long = clock.nowEpochSeconds().toLong()
}

internal enum class CliEscapeAction { CLEAR_TAB, CANCEL, DISMISS }

internal fun cliEscapeAction(state: ToolsCliState): CliEscapeAction = when {
    state.tabSuggestions != null -> CliEscapeAction.CLEAR_TAB
    state.isWaitingForResponse || state.hasPendingPrompt -> CliEscapeAction.CANCEL
    else -> CliEscapeAction.DISMISS
}

internal enum class ChartStroke {
    MOVE,
    LINE,
}

internal data class ChartVertex(val x: Float, val y: Float, val stroke: ChartStroke)

internal fun chartStrokeVertices(points: List<Pair<Float, Float>>): List<ChartVertex> =
    points.mapIndexed { index, (x, y) ->
        ChartVertex(
            x = x,
            y = y,
            stroke = if (index == 0) ChartStroke.MOVE else ChartStroke.LINE,
        )
    }

internal fun Path.traceChart(points: List<Pair<Float, Float>>) {
    chartStrokeVertices(points).forEach { vertex ->
        when (vertex.stroke) {
            ChartStroke.MOVE -> moveTo(vertex.x, vertex.y)
            ChartStroke.LINE -> lineTo(vertex.x, vertex.y)
        }
    }
}

internal fun obstructedProfileSamples(samples: List<ProfileSample>): List<ProfileSample> =
    samples.filter { it.isObstructed }

internal data class FresnelRepeaterSlider(val fraction: Double, val onDrag: (Double) -> Unit)

internal fun fresnelRepeaterSlider(onDrag: ((Double) -> Unit)?, fraction: Double?): FresnelRepeaterSlider? =
    if (onDrag != null && fraction != null) FresnelRepeaterSlider(fraction, onDrag) else null

@OptIn(ExperimentalTime::class)
@Composable
internal fun rememberNodeDiscoveryModel(
    dependencies: NodeDiscoveryViewModel.Dependencies,
    workspace: NodeDiscoveryWorkspace?,
    isRadioReady: Boolean,
): NodeDiscoveryViewModel {
    if (workspace != null) {
        return workspace.bind(
            NodeDiscoveryWorkspace.Messages(
                notConnected = dependencies.notConnectedMessage,
                scanFailed = dependencies.scanFailedMessage(),
                unknownNode = dependencies.unknownNodeLabel(),
                contactError = dependencies.errorText,
            ),
        )
    }
    val current by rememberUpdatedState(dependencies)
    val model = remember {
        NodeDiscoveryViewModel(
            dependencies = NodeDiscoveryViewModel.Dependencies(
                sendDiscover = { filter, prefixOnly -> current.sendDiscover(filter, prefixOnly) },
                events = { current.events() },
                contactService = { current.contactService() },
                discoveredNodeStore = { current.discoveredNodeStore() },
                radioId = { current.radioId() },
                isRadioConnected = { current.isRadioConnected() },
                maxContacts = { current.maxContacts() },
                notConnectedMessage = { current.notConnectedMessage(it) },
                scanFailedMessage = { current.scanFailedMessage() },
                unknownNodeLabel = { current.unknownNodeLabel() },
                errorText = { current.errorText(it) },
            ),
            nowEpochSeconds = { Clock.System.now().epochSeconds },
        )
    }
    DisposableEffect(model) { onDispose { model.close() } }
    LaunchedEffect(
        model,
        dependencies.events(),
        dependencies.contactService(),
        dependencies.discoveredNodeStore(),
        dependencies.radioId(),
        isRadioReady,
    ) {
        model.stopScan(clearOwnedState = true)
    }
    return model
}

@Immutable
internal class RxLogHopLabels(
    val localPublicKeyPrefix: ByteArray?,
    val nodeNames: Map<String, String>,
    val youLabel: String,
) {
    fun resolvedLabel(hash: ByteArray): String = resolveHashLabel(hash, localPublicKeyPrefix, nodeNames, youLabel)

    fun hopValue(hash: ByteArray): String {
        val resolved = resolvedLabel(hash)
        val hex = hash.toUppercaseHex()
        return if (resolved == hex || resolved == youLabel) resolved else "$hex · $resolved"
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RxLogHopLabels) return false
        return localPublicKeyPrefix.contentEquals(other.localPublicKeyPrefix) &&
            nodeNames == other.nodeNames &&
            youLabel == other.youLabel
    }

    override fun hashCode(): Int {
        var result = localPublicKeyPrefix?.contentHashCode() ?: 0
        result = 31 * result + nodeNames.hashCode()
        result = 31 * result + youLabel.hashCode()
        return result
    }
}

@DrawableRes
internal fun rxLogPayloadTypeIcon(payloadType: Int): Int = when (payloadType) {
    RxLogPayloadType.REQUEST -> AppIcons.KeyboardArrowUp
    RxLogPayloadType.RESPONSE -> AppIcons.KeyboardArrowDown
    RxLogPayloadType.TEXT_MESSAGE -> AppIcons.Chat
    RxLogPayloadType.ACK -> AppIcons.CheckCircle
    RxLogPayloadType.ADVERT -> AppIcons.WifiTethering
    RxLogPayloadType.GROUP_TEXT -> AppIcons.Forum
    RxLogPayloadType.GROUP_DATA -> AppIcons.Layers
    RxLogPayloadType.ANON_REQUEST -> AppIcons.Person
    RxLogPayloadType.PATH -> AppIcons.Route
    RxLogPayloadType.TRACE -> AppIcons.Timeline
    RxLogPayloadType.MULTIPART -> AppIcons.ListAlt
    RxLogPayloadType.CONTROL -> AppIcons.Memory
    RxLogPayloadType.RAW_CUSTOM -> AppIcons.Code
    else -> AppIcons.Info
}

internal fun formatOneDecimalSigned(value: Double): String =
    formatFixed(value, 1, FixedRoundingMode.TRUNCATE_TOWARD_ZERO)

internal fun hopSnrCaption(
    isStartNode: Boolean,
    hopSnr: Double,
    stats: HopSnrStats?,
    snrTemplate: String,
    avgTemplate: String,
): String? {
    if (isStartNode) return null
    return if (stats != null) {
        formatTemplate(
            avgTemplate,
            listOf(
                formatOneDecimalSigned(stats.avg),
                formatOneDecimalSigned(stats.min),
                formatOneDecimalSigned(stats.max),
            ),
        )
    } else {
        formatTemplate(snrTemplate, listOf(formatOneDecimalSigned(hopSnr)))
    }
}

internal enum class TraceComparisonChangeTint { RED, GREEN }

internal fun TraceComparisonChangeTint.chromeRole(): SignalChromeRole = when (this) {
    TraceComparisonChangeTint.RED -> SignalChromeRole.ERROR
    TraceComparisonChangeTint.GREEN -> SignalChromeRole.PRIMARY
}

internal fun traceComparisonChangeTint(trend: RttTrend): TraceComparisonChangeTint? = when (trend) {
    RttTrend.INCREASED -> TraceComparisonChangeTint.RED
    RttTrend.DECREASED -> TraceComparisonChangeTint.GREEN
    RttTrend.UNCHANGED -> null
}

internal enum class TraceHopPlace {
    Started,
    Received,
    Repeated,
}

internal fun traceHopPlace(isStartNode: Boolean, isEndNode: Boolean): TraceHopPlace = when {
    isStartNode -> TraceHopPlace.Started
    isEndNode -> TraceHopPlace.Received
    else -> TraceHopPlace.Repeated
}

@Composable
internal fun traceHopRoleLabel(hop: TraceHop): String = when (traceHopPlace(hop.isStartNode, hop.isEndNode)) {
    TraceHopPlace.Started -> stringResource(R.string.contacts_results_hop_started)
    TraceHopPlace.Received -> stringResource(R.string.contacts_results_hop_received)
    TraceHopPlace.Repeated -> stringResource(R.string.contacts_results_hop_repeated)
}

@Composable
internal fun TraceResultHopHeadline(hop: TraceHop, name: String) {
    when (traceHopPlace(hop.isStartNode, hop.isEndNode)) {
        TraceHopPlace.Started -> Text(name)
        TraceHopPlace.Received -> Text(name, color = MaterialTheme.colorScheme.primary)
        TraceHopPlace.Repeated -> {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TRACE_HOP_HASH_NAME_GAP),
            ) {
                hop.hashDisplayString?.let { hash ->
                    Text(
                        text = hash,
                        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                hop.resolvedName?.let {
                    Text(
                        text = it,
                        modifier = Modifier.weight(1f, fill = false),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (hop.isAmbiguous) {
                    PossibleMatchMarker()
                }
            }
        }
    }
}

private val TRACE_HOP_HASH_NAME_GAP = 8.dp
